package com.rex.proxy.socks.v5;

import com.rex.proxy.WslLocal;
import com.rex.proxy.common.BridgeChannelInitializer;
import com.rex.proxy.socks.SocksBindInitializer;
import com.rex.proxy.websocket.PooledWebSocketConnector;
import io.netty.bootstrap.Bootstrap;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.*;
import io.netty.channel.socket.nio.NioDatagramChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.channel.socket.nio.NioSocketChannel;
import io.netty.handler.codec.socksx.v5.*;
import io.netty.util.ReferenceCountUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.Inet6Address;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.function.Supplier;

public final class Socks5CommandRequestHandler extends SimpleChannelInboundHandler<Socks5CommandRequest> {

    private static final Logger sLogger = LoggerFactory.getLogger(Socks5CommandRequestHandler.class);

    private final WslLocal.Configuration mConfig;
    private EventLoop mEventLoop;

    // Bytes that arrived together with the CONNECT command, held until the tunnel is ready.
    // Only touched on the local channel event loop, and only while mConnecting is true.
    private final List<ByteBuf> mPending = new ArrayList<>();
    private boolean mConnecting;

    public Socks5CommandRequestHandler(WslLocal.Configuration config) {
        sLogger.trace("<init>");
        mConfig = config;
    }

    // Test will use EmbeddedChannel to simulate I/O
    // but we can not get EventLoop from EmbeddedChannel to setup Bootstrap
    // so provide a optional function to set eventLoop
    public Socks5CommandRequestHandler eventLoop(EventLoop loop) {
        sLogger.trace("loop={}", loop);
        mEventLoop = loop;
        return this;
    }

    @Override
    public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
        // The decoder emits the bytes that follow the command as a separate ByteBuf right after
        // the command, before the tunnel exists. Hold them here instead of dropping them at tail.
        if (mConnecting && msg instanceof ByteBuf) {
            mPending.add((ByteBuf) msg);
            return;
        }
        super.channelRead(ctx, msg);
    }

    @Override
    public void channelRead0(final ChannelHandlerContext ctx, final Socks5CommandRequest request) throws Exception {
        sLogger.info("CommandRequest {} dstAddr={}:{}", request.type(), request.dstAddr(), request.dstPort());

        final boolean tunnelConnect = mConfig.proxyUri != null
                && Socks5CommandType.CONNECT.equals(request.type());

        // In tunnel mode the decoder stays attached and local reads pause: the bytes that follow
        // the command are buffered by this handler until the tunnel is ready, then flushed.
        if (!tunnelConnect) {
            removeIfPresent(ctx, Socks5CommandRequestDecoder.class);
            sLogger.trace("Remove command request decoder");
        }

        final EventLoop loop = (mEventLoop != null)
                ? mEventLoop
                : ctx.channel().eventLoop();

        // Tunnel mode only supports CONNECT, BIND/UDP would otherwise bind a local port
        // and silently bypass the tunnel routing policy
        if (mConfig.proxyUri != null && !Socks5CommandType.CONNECT.equals(request.type())) {
            sLogger.warn("Command {} is not supported in tunnel mode", request.type());
            ctx.writeAndFlush(new DefaultSocks5CommandResponse(Socks5CommandStatus.COMMAND_UNSUPPORTED, Socks5AddressType.IPv4))
                    .addListener(ChannelFutureListener.CLOSE);
            ctx.pipeline().remove(this);
            return;
        }

        if (Socks5CommandType.CONNECT.equals(request.type())) {
            Bootstrap bootstrap = new Bootstrap()
                    .group(loop)
                    .channel(NioSocketChannel.class)
                    .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, 15000)
                    .option(ChannelOption.SO_KEEPALIVE, true);

            if (mConfig.proxyUri != null) {
                String dstAddr = mConfig.proxyUri.getHost();
                int dstPort = mConfig.proxyUri.getPort();
                if (dstPort == -1) {
                    if ("wss".equalsIgnoreCase(mConfig.proxyUri.getScheme())) {
                        dstPort = 443;
                    } else {
                        dstPort = 80;
                    }
                }
                sLogger.debug("Proxy tunnel to {}:{}", dstAddr, dstPort);

                // Pause local reads and keep this handler to absorb the bytes that the decoder
                // already emitted after the command
                mConnecting = true;
                ctx.channel().config().setAutoRead(false);
                ctx.channel().closeFuture().addListener(future -> releasePending());

                Supplier<SimpleUserEventChannelHandler<WslLocal.RemoteStateEvent>> handlerFactory = () -> new SimpleUserEventChannelHandler<WslLocal.RemoteStateEvent>() {
                    @Override
                    protected void eventReceived(ChannelHandlerContext remoteCtx, WslLocal.RemoteStateEvent evt) throws Exception {
                        sLogger.trace("evt:{} remoteCtx:{}", evt, remoteCtx);
                        switch (evt) {
                        case REMOTE_READY:
                            remoteCtx.pipeline().remove(this);
                            runOnLocal(ctx, () -> completeTunnel(ctx));
                            break;
                        case REMOTE_FAILED:
                            runOnLocal(ctx, () -> failTunnel(ctx));
                            break;
                        default:
                            break;
                        }
                    }
                };

                // Use connection pool for WebSocket connections
                PooledWebSocketConnector.connect(request.dstAddr(), request.dstPort(), ctx, handlerFactory);
            } else {
                sLogger.debug("Proxy direct to {}:{}", request.dstAddr(), request.dstPort());
                bootstrap.handler(new BridgeChannelInitializer(mConfig, ctx))
                        .connect(request.dstAddr(), request.dstPort())
                        .addListener(new ChannelFutureListener() {
                            @Override
                            public void operationComplete(ChannelFuture future) throws Exception {
                                if (future.isSuccess()) {
                                    sLogger.info("Tunnel established {}:{}", request.dstAddr(), request.dstPort());
                                    ctx.writeAndFlush(new DefaultSocks5CommandResponse(Socks5CommandStatus.SUCCESS, Socks5AddressType.IPv4));

                                    sLogger.trace("Remove socks5 server encoder");
                                    ctx.pipeline().remove(Socks5ServerEncoder.class);

                                    sLogger.trace("FINAL pipeline:{}", ctx.pipeline());
                                } else {
                                    sLogger.debug("Connect failed {} reason:\n", future.channel(), future.cause());
                                    ctx.writeAndFlush(new DefaultSocks5CommandResponse(Socks5CommandStatus.FAILURE, Socks5AddressType.IPv4))
                                            .addListener(ChannelFutureListener.CLOSE);
                                }
                            }
                        });
            }
        } else if (Socks5CommandType.BIND.equals(request.type())) {
            //sLogger.debug("Socks5 command BIND");
            // 1st, Setup server socket on addr_a port_a
            // 2nd, Send CommandResponse with addr_a port_a when bind success
            // 3rd, Send CommandResponse with addr_b port_b when accept connection from addr_b port_b
            // 4th, Relay traffics
            final ServerBootstrap bootstrap = new ServerBootstrap()
                    .group(loop)
                    .channel(NioServerSocketChannel.class)
                    .option(ChannelOption.SO_REUSEADDR, true)
                    .childHandler(new SocksBindInitializer(mConfig, ctx))
                    .childOption(ChannelOption.SO_KEEPALIVE, true);

            final InetSocketAddress addr = new InetSocketAddress(0);
            final ChannelFuture future = bootstrap.bind(addr);
            future.addListener(new ChannelFutureListener() {
                @Override
                public void operationComplete(ChannelFuture future) throws Exception {
                    if (future.isSuccess()) {
                        InetSocketAddress sockAddr = (InetSocketAddress) future.channel().localAddress();
                        Socks5AddressType type = Socks5AddressType.IPv4;
                        if (sockAddr.getAddress() instanceof Inet6Address) {
                            type = Socks5AddressType.IPv6;
                        }
                        sLogger.debug("Bind succeed address={}", sockAddr);
                        ctx.writeAndFlush(new DefaultSocks5CommandResponse(Socks5CommandStatus.SUCCESS, type, sockAddr.getAddress().getHostAddress(), sockAddr.getPort()));
                    } else {
                        sLogger.debug("Bind failed");
                        ctx.writeAndFlush(new DefaultSocks5CommandResponse(Socks5CommandStatus.FAILURE, Socks5AddressType.IPv4))
                                .addListener(ChannelFutureListener.CLOSE);
                    }
                }
            });

            // Client socket closed will auto stop the server socket
            ctx.channel().closeFuture().addListener(new ChannelFutureListener() {
                @Override
                public void operationComplete(ChannelFuture f) throws Exception {
                    sLogger.debug("BIND channel closed");
                    future.channel().close();
                }
            });
        } else if (Socks5CommandType.UDP_ASSOCIATE.equals(request.type())) {
            //sLogger.debug("Socks5 command UDP_ASSOCIATE");
            // 1st, Client register addr_a and port_a, server will receive from addr_a:port_a only
            //      If client register with 0.0.0.0:0, server will skip the client address limit, for support client behind NAT
            // 2nd, Server bind UDP on random port and send CommandResponse for client with binded addr_b and port_b
            // 3rd, Client send UDP to addr_b:port_b
            // If TCP connection closed, will stop the UDP relay
            // If bind failed, server should close the TCP connection shortly after send FAILURE
            // Currently force ignore the addr_a and port_a for supporting NAT
            // Udp relay forwarding datagrams silently, drop packets can not forward without notify client from TCP connection
            // Currently do not support FRAG mode
            final Bootstrap bootstrap = new Bootstrap()
                    .group(loop)
                    .channel(NioDatagramChannel.class)
                    .handler(new ChannelInitializer<NioDatagramChannel>() {
                        @Override
                        protected void initChannel(NioDatagramChannel ch) throws Exception {
                            sLogger.trace("+");
                            ch.pipeline()
                                    .addLast(new Socks5UdpRelayMessageEncoder())
                                    .addLast(new Socks5UdpRelayMessageDecoder())
                                    .addLast(new Socks5UdpRelayHandler(loop));
                            sLogger.trace("-");
                        }
                    });
            final ChannelFuture future = bootstrap.bind(new InetSocketAddress(0)) // Sync the future will deadlock with bootstrap within Socks5UdpRelayHandler
                    .addListener(new ChannelFutureListener() {
                        @Override
                        public void operationComplete(ChannelFuture f) throws Exception {
                            sLogger.trace("+");
                            if (f.isSuccess()) {
                                InetSocketAddress sockAddr = (InetSocketAddress) f.channel().localAddress();
                                Socks5AddressType type = Socks5AddressType.IPv4;
                                if (sockAddr.getAddress() instanceof Inet6Address) {
                                    type = Socks5AddressType.IPv6;
                                }
                                sLogger.debug("Associate UDP succeed address={}", sockAddr);
                                ctx.writeAndFlush(new DefaultSocks5CommandResponse(Socks5CommandStatus.SUCCESS, type, sockAddr.getAddress().getHostAddress(), sockAddr.getPort()));
                            } else {
                                sLogger.debug("Associate UDP failed");
                                ctx.writeAndFlush(new DefaultSocks5CommandResponse(Socks5CommandStatus.FAILURE, Socks5AddressType.IPv4))
                                        .addListener(ChannelFutureListener.CLOSE);
                            }
                            sLogger.trace("-");
                        }
                    });

            ctx.channel().closeFuture().addListener(new ChannelFutureListener() {
                @Override
                public void operationComplete(ChannelFuture f) throws Exception {
                    sLogger.debug("UDP_ASSOCIATE channel closed");
                    future.channel().close();
                }
            });
        } else {
            sLogger.warn("Unsupported command type:{}", request.type());
            ctx.writeAndFlush(new DefaultSocks5CommandResponse(Socks5CommandStatus.COMMAND_UNSUPPORTED, Socks5AddressType.IPv4))
                    .addListener(ChannelFutureListener.CLOSE);
        }

        // In tunnel mode the handler stays until the tunnel is ready, it owns the buffered bytes
        if (!tunnelConnect) {
            sLogger.trace("Remove command request handler");
            ctx.pipeline().remove(this);
        }
    }

    /**
     * Finish a tunnel CONNECT on the local event loop: the forwarding handler is already
     * attached, so the bytes held since the command can be flushed before replying SUCCESS.
     */
    private void completeTunnel(ChannelHandlerContext ctx) {
        mConnecting = false;
        if (!ctx.channel().isActive()) {
            releasePending();
            return;
        }
        sLogger.info("Tunnel established");

        removeIfPresent(ctx, Socks5CommandRequestDecoder.class);
        ctx.writeAndFlush(new DefaultSocks5CommandResponse(Socks5CommandStatus.SUCCESS, Socks5AddressType.IPv4));
        removeIfPresent(ctx, Socks5ServerEncoder.class);

        flushPending(ctx);
        ctx.channel().config().setAutoRead(true);

        sLogger.trace("FINAL Local channel:{} pipeline:{}", ctx, ctx.pipeline());
        ctx.pipeline().remove(this);
    }

    /**
     * Finish a failed tunnel CONNECT, the connection closes and nothing resumes reading.
     */
    private void failTunnel(ChannelHandlerContext ctx) {
        mConnecting = false;
        releasePending();
        ctx.writeAndFlush(new DefaultSocks5CommandResponse(Socks5CommandStatus.FAILURE, Socks5AddressType.IPv4))
                .addListener(ChannelFutureListener.CLOSE);
    }

    private void flushPending(ChannelHandlerContext ctx) {
        for (ByteBuf buf : mPending) {
            ctx.fireChannelRead(buf);
        }
        mPending.clear();
    }

    private void releasePending() {
        for (ByteBuf buf : mPending) {
            ReferenceCountUtil.release(buf);
        }
        mPending.clear();
        mConnecting = false;
    }

    /**
     * Events are fired on the WebSocket event loop, the local pipeline must be touched on its own.
     */
    private static void runOnLocal(ChannelHandlerContext ctx, Runnable task) {
        if (ctx.channel().eventLoop().inEventLoop()) {
            task.run();
        } else {
            ctx.channel().eventLoop().execute(task);
        }
    }

    private static void removeIfPresent(ChannelHandlerContext ctx, Class<? extends ChannelHandler> type) {
        try {
            ctx.pipeline().remove(type);
        } catch (NoSuchElementException ex) {
            // test case will assemble without decoder
        }
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) throws Exception {
        //sLogger.warn("{}\n", ctx.channel(), cause); // For debugging
        sLogger.debug("{} - {}", ctx.channel(), cause.getMessage());
        if (ctx.channel().isActive()) {
            ctx.writeAndFlush(Unpooled.EMPTY_BUFFER)
                    .addListener(ChannelFutureListener.CLOSE);
        }
    }
}
