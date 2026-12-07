package com.rex.proxy.http;

import com.rex.proxy.WslLocal;
import com.rex.proxy.common.BridgeChannelInitializer;
import com.rex.proxy.websocket.PooledWebSocketConnector;
import io.netty.bootstrap.Bootstrap;
import io.netty.channel.*;
import io.netty.channel.socket.nio.NioSocketChannel;
import io.netty.handler.codec.http.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.InetSocketAddress;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Handle received http requests
 * Connect target host with websocket protocol
 */
@ChannelHandler.Sharable
public class HttpServerPathInterceptor extends SimpleChannelInboundHandler<FullHttpRequest> {

    private static final Logger sLogger = LoggerFactory.getLogger(HttpServerPathInterceptor.class);

    public static final String REGEX_CONNECT = "(.+):([0-9]+)"; // server.example.com:443 or 127.0.0.1:443

    private final WslLocal.Configuration mConfig;
    private CredentialFactory mCredentialFactory = new CredentialFactoryBasic();
    private EventLoopGroup mGroup;

    public HttpServerPathInterceptor(WslLocal.Configuration config) {
        sLogger.trace("<init>");
        mConfig = config;
    }

    // Test will use EmbeddedChannel to simulate I/O, which may not provide
    // but we can not get EventLoop from EmbeddedChannel to setup Bootstrap
    // so provide a optional function to set eventLoop
    public HttpServerPathInterceptor group(EventLoopGroup group) {
        mGroup = group;
        return this;
    }

    @Override // SimpleChannelInboundHandler
    protected void channelRead0(ChannelHandlerContext ctx, FullHttpRequest request) throws Exception {
        sLogger.trace("method:<{}> uri:<{}>", request.method(), request.uri());

        if (request.method() != HttpMethod.CONNECT) {
            sLogger.warn("Method-not-allowed <{}> from {}", request.method(),  ctx.channel().remoteAddress());
            ctx.writeAndFlush(new DefaultFullHttpResponse(request.protocolVersion(), HttpResponseStatus.METHOD_NOT_ALLOWED))
                    .addListener(ChannelFutureListener.CLOSE);
            return;
        }

        String  addr = null;
        int     port = -1;
        Pattern pattern = Pattern.compile(REGEX_CONNECT);
        Matcher matcher = pattern.matcher(request.uri());
        if (matcher.find()) {
            addr = matcher.group(1);
            port = Integer.parseInt(matcher.group(2));
            sLogger.info("CONNECT {}:{} from {}", addr, port, ctx.channel().remoteAddress());
        }
        if (addr == null || port < 0 || port > 65535) {
            sLogger.warn("Bad-request <{}:{}> from {}", addr, port, ctx.channel().remoteAddress());
            ctx.writeAndFlush(new DefaultFullHttpResponse(request.protocolVersion(), HttpResponseStatus.BAD_REQUEST))
                    .addListener(ChannelFutureListener.CLOSE);
            return;
        }

        if (mConfig.authUser != null || mConfig.authPassword != null) {
            String auth = request.headers().get(HttpHeaderNames.PROXY_AUTHORIZATION);
            if (auth != null && !auth.isEmpty()) {
                String credential = mCredentialFactory.create(mConfig.authUser, mConfig.authPassword);
                if (!credential.equalsIgnoreCase(auth)) {
                    sLogger.warn("Proxy Authentication Failed <{}:{}> from {}", addr, port, ctx.channel().remoteAddress());
                    ctx.writeAndFlush(new DefaultFullHttpResponse(request.protocolVersion(), new HttpResponseStatus(407, "Proxy Authentication Failed")))
                            .addListener(ChannelFutureListener.CLOSE);
                    return;
                }
            } else {
                sLogger.warn("Proxy Authentication Required <{}:{}> from {}", addr, port, ctx.channel().remoteAddress());
                ctx.writeAndFlush(new DefaultFullHttpResponse(request.protocolVersion(), HttpResponseStatus.PROXY_AUTHENTICATION_REQUIRED))
                        .addListener(ChannelFutureListener.CLOSE);
                return;
            }
        }

        // Capture immutable values before the async connect. The request itself is
        // released by SimpleChannelInboundHandler as soon as this method returns.
        final HttpVersion protocolVersion = request.protocolVersion();
        final String uri = request.uri();

        try {
            InetSocketAddress address;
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
                address = InetSocketAddress.createUnresolved(dstAddr, dstPort);
            } else {
                address = InetSocketAddress.createUnresolved(addr, port);
            }
            sLogger.debug("Connect <{}>", address);

            Supplier<SimpleUserEventChannelHandler<WslLocal.RemoteStateEvent>> handlerFactory = () -> new SimpleUserEventChannelHandler<WslLocal.RemoteStateEvent>() {
                @Override
                protected void eventReceived(ChannelHandlerContext remoteCtx, WslLocal.RemoteStateEvent evt) throws Exception {
                    sLogger.trace("evt:{} remoteCtx:{}", evt, remoteCtx);
                    switch (evt) {
                    case REMOTE_READY:
                        sLogger.info("Tunnel established {}", uri);
                        ctx.writeAndFlush(new DefaultFullHttpResponse(protocolVersion, HttpResponseStatus.OK));
                        if (ctx.pipeline().get(HttpServerCodec.class) != null) {
                            ctx.pipeline().remove(HttpServerCodec.class);
                        }
                        if (ctx.pipeline().get(HttpObjectAggregator.class) != null) {
                            ctx.pipeline().remove(HttpObjectAggregator.class);
                        }
                        ctx.pipeline().remove(HttpServerPathInterceptor.this);
                        remoteCtx.pipeline().remove(this);
                        //sLogger.trace("FINAL Local ch:{} pipeline:{}", ctx.channel(), ctx.pipeline());
                        //sLogger.trace("FINAL Remote ch:{} pipeline:{}", remoteCtx.channel(), remoteCtx.pipeline());
                        break;
                    case REMOTE_FAILED:
                        ctx.writeAndFlush(new DefaultFullHttpResponse(protocolVersion, HttpResponseStatus.NOT_ACCEPTABLE))
                                .addListener(ChannelFutureListener.CLOSE);
                        break;
                    default:
                        break;
                    }
                }
            };

            if (mConfig.proxyUri != null) {
                // Use connection pool for WebSocket connections
                PooledWebSocketConnector.connect(addr, port, ctx, handlerFactory);
            } else {
                // Direct connection without proxy
                EventLoop eventLoop = (mGroup != null) ? mGroup.next() : ctx.channel().eventLoop();
                if (eventLoop == null) {
                    sLogger.error("No event loop available");
                }
                new Bootstrap()
                        .group(eventLoop)
                        .channel(NioSocketChannel.class)
                        .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, 15000)
                        .option(ChannelOption.SO_KEEPALIVE, true)
                        .handler(new BridgeChannelInitializer(mConfig, ctx))
                        .connect(address)
                        .addListener(new ChannelFutureListener() {
                            @Override
                            public void operationComplete(ChannelFuture future) throws Exception {
                                sLogger.trace("future:{}", future);
                                if (future.isSuccess()) {
                                    sLogger.info("Tunnel established {}", address);
                                    future.channel()
                                            .pipeline()
                                            .addLast(handlerFactory.get());
                                } else {
                                    sLogger.warn("Connect failed {} - {}", address, future.cause() == null ? "null" : future.cause().getClass().getSimpleName());
                                    sLogger.debug("Connect failed {}", address, future.cause());
                                    ctx.writeAndFlush(new DefaultFullHttpResponse(protocolVersion, HttpResponseStatus.NOT_ACCEPTABLE))
                                            .addListener(ChannelFutureListener.CLOSE);
                                }
                            }
                        });
            }
        } catch (Exception ex) {
            sLogger.warn("Not-acceptable <{}:{}> from {} - {}", addr, port, ctx.channel().remoteAddress(), ex.getMessage());
            ctx.writeAndFlush(new DefaultFullHttpResponse(request.protocolVersion(), HttpResponseStatus.NOT_ACCEPTABLE))
                    .addListener(ChannelFutureListener.CLOSE);
        }
    }

    @Override // SimpleChannelInboundHandler
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) throws Exception {
        //sLogger.warn("HttpServerPathInterceptor caught exception\n", cause);
        sLogger.debug("{}", cause.toString());
        ctx.close();
    }

    public void setCredentialFactory(CredentialFactory factory) {
        mCredentialFactory = factory;
    }
}
