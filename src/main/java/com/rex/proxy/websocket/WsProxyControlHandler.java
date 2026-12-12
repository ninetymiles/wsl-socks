package com.rex.proxy.websocket;

import com.rex.proxy.WslServer;
import com.rex.proxy.websocket.control.ControlAuthBuilder;
import com.rex.proxy.websocket.control.ControlMessage;
import io.netty.bootstrap.Bootstrap;
import io.netty.buffer.Unpooled;
import io.netty.channel.*;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioSocketChannel;
import io.netty.handler.timeout.IdleStateEvent;
import io.netty.handler.timeout.IdleStateHandler;
import io.netty.util.AttributeKey;
import io.netty.util.concurrent.Future;
import io.netty.util.concurrent.Promise;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.security.SecureRandom;
import java.util.Base64;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A websocket proxy connection handler.
 * Supports both new authorization protocol (authenticate once per connection)
 * and legacy per-request authentication for backward compatibility.
 */
public class WsProxyControlHandler extends SimpleChannelInboundHandler<ControlMessage> {

    private static final Logger sLogger = LoggerFactory.getLogger(WsProxyControlHandler.class);

    // Channel attribute to track authorization state
    private static final AttributeKey<Boolean> ATTR_AUTHORIZED = AttributeKey.valueOf("ws.authorized");
    private static final AttributeKey<byte[]> ATTR_NONCE = AttributeKey.valueOf("ws.nonce");

    // Current target connection of this WebSocket tunnel, null when no target is active
    private static final AttributeKey<Channel> ATTR_TARGET = AttributeKey.valueOf("ws.target");

    // Pending cleanup of the previous target, the next connect waits for it before attaching
    private static final AttributeKey<Future<Void>> ATTR_TARGET_CLEANUP = AttributeKey.valueOf("ws.target.cleanup");

    // Monotonic per-WebSocket generation, used to invalidate late connect responses
    private static final AttributeKey<AtomicInteger> ATTR_GENERATION = AttributeKey.valueOf("ws.generation");

    // Close an orphan target connection that received no traffic for a long time
    private static final int TARGET_IDLE_SECONDS = WsProxyProtocol.TARGET_IDLE_SECONDS;

    private static final int MIN_PORT = 1;
    private static final int MAX_PORT = 65535;

    // Shared strong nonce generator, one instance is enough for every connection
    private static final SecureRandom sSecureRandom = new SecureRandom();

    private final EventLoopGroup mWorkerGroup;
    private final WslServer.Configuration mConfig;
    private final int mTargetIdleSeconds;

    public WsProxyControlHandler(EventLoopGroup group, WslServer.Configuration config) {
        this(group, config, TARGET_IDLE_SECONDS);
    }

    WsProxyControlHandler(EventLoopGroup group, WslServer.Configuration config, int targetIdleSeconds) {
        sLogger.trace("group={} targetIdleSeconds={}", group, targetIdleSeconds);
        mWorkerGroup = group;
        mConfig = config;
        mTargetIdleSeconds = targetIdleSeconds;
    }

    @Override // SimpleChannelInboundHandler
    protected void channelRead0(ChannelHandlerContext ctx, ControlMessage msg) throws Exception {
        // sLogger.trace("ctx={} msg={}", ctx, new Gson().toJson(msg));

        // Handle authorization message (new protocol for connection pooling)
        if ("authorization".equalsIgnoreCase(msg.type)) {
            handleAuthorization(ctx, msg);
            return;
        }

        if ("request".equalsIgnoreCase(msg.type) && "connect".equalsIgnoreCase(msg.action)) {
            handleConnect(ctx, msg);
        } else if ("request".equalsIgnoreCase(msg.type) && "disconnect".equalsIgnoreCase(msg.action)) {
            sLogger.debug("disconnect target of {}", ctx.channel().remoteAddress());
            closeTarget(ctx);
        } else {
            sLogger.warn("Not supported message:{}", msg);
        }
    }

    private void handleConnect(ChannelHandlerContext ctx, ControlMessage msg) {
        // Validate before use, a missing field must not become an exception that kills
        // the pooled connection and every other tunnel on it
        if (msg.address == null || msg.address.trim().isEmpty() || msg.port == null
                || msg.port < MIN_PORT || msg.port > MAX_PORT) {
            sLogger.warn("Invalid connect {}:{} from {}", msg.address, msg.port, ctx.channel().remoteAddress());
            ControlMessage resp = new ControlMessage();
            resp.type = "response";
            resp.action = "failure";
            ctx.writeAndFlush(resp);
            return;
        }

        // Check if authentication is required
        if (mConfig.proxyUid != null) {
            Boolean authorized = ctx.channel().attr(ATTR_AUTHORIZED).get();

            // If connection is already authorized (new protocol), skip token validation
            if (Boolean.TRUE.equals(authorized)) {
                sLogger.debug("Connection already authorized, skipping token validation");
            } else {
                // Legacy mode or first request: validate token in request
                byte[] nonce = ctx.channel().attr(ATTR_NONCE).get();
                String credential = new ControlAuthBuilder()
                        .setSecret(mConfig.proxyUid)
                        .setNonce(nonce)
                        .setAddress(msg.address)
                        .setPort(msg.port)
                        .build();
                if (!ControlAuthBuilder.matches(credential, msg.token)) {
                    sLogger.debug("reject proxy {} to address={} port={}", ctx.channel().remoteAddress(), msg.address, msg.port);

                    ControlMessage resp = new ControlMessage();
                    resp.type = "response";
                    resp.action = "reject";
                    ctx.writeAndFlush(resp).addListener(ChannelFutureListener.CLOSE);
                    return;
                }
            }
        }

        sLogger.info("proxy to {}:{}", msg.address, msg.port);

        // A WebSocket may be reused for another target. Close the previous target and
        // invalidate any in-flight connect before starting a new one.
        final Future<Void> cleanup = closeTarget(ctx);
        final int gen = generation(ctx).incrementAndGet();

        new Bootstrap()
                .group(mWorkerGroup)
                .channel(NioSocketChannel.class)
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, 15000) // Add connection timeout
                .option(ChannelOption.SO_KEEPALIVE, true) // Enable TCP keepalive
                .handler(new ChannelInitializer<SocketChannel>() {
                    @Override
                    protected void initChannel(SocketChannel ch) throws Exception {
                        // XXX: ch.remoteAddress always null here
                        // connect future will get valid remote address
                        sLogger.trace("proxy {} - {}", ctx.channel().remoteAddress(), ch.remoteAddress());
                        ch.pipeline().addLast(new IdleStateHandler(0, 0, mTargetIdleSeconds) {
                            @Override
                            protected void channelIdle(ChannelHandlerContext targetCtx, IdleStateEvent evt) throws Exception {
                                sLogger.debug("target idle timeout {}, closing", targetCtx.channel().remoteAddress());
                                targetCtx.close();
                            }
                        });
                        // Tunnel handlers are attached only after the success response is
                        // written, the target must never send data the client cannot receive
                        ch.config().setAutoRead(false);

                        ch.closeFuture().addListener(new ChannelFutureListener() {
                            @Override
                            public void operationComplete(ChannelFuture future) throws Exception {
                                onTargetClosed(ctx, ch, gen);
                            }
                        });
                    }
                })
                .connect(msg.address, msg.port)
                .addListener(new ChannelFutureListener() {
                    @Override
                    public void operationComplete(ChannelFuture future) throws Exception {
                        Channel target = future.channel();
                        if (!future.isSuccess()) {
                            sLogger.debug("proxy connect {}:{} failure - {}", msg.address, msg.port,
                                    future.cause() == null ? "null" : future.cause().toString());
                            handleConnectFailure(ctx, gen, msg.address, msg.port);
                            return;
                        }

                        // Attach and reply only after the previous target stopped forwarding,
                        // otherwise its residual frames could enter this new tunnel
                        cleanup.addListener(cf -> ctx.channel().eventLoop().execute(new Runnable() {
                            @Override
                            public void run() {
                                // Generation changed or channel is gone, the target must not be attached
                                if (generation(ctx).get() != gen || !ctx.channel().isActive() || !target.isActive()) {
                                    target.close();
                                    return;
                                }

                                ctx.channel().attr(ATTR_TARGET).set(target);

                                ControlMessage resp = new ControlMessage();
                                resp.type = "response";
                                resp.action = "success";
                                resp.generation = gen;
                                ctx.writeAndFlush(resp).addListener((ChannelFuture written) -> {
                                    if (!written.isSuccess()) {
                                        target.close();
                                        return;
                                    }
                                    attachTunnel(ctx, target, gen);
                                });
                                sLogger.debug("proxy connect {}:{} success, remote={}", msg.address, msg.port, target.remoteAddress());
                            }
                        }));
                    }
                });
    }

    /**
     * Attach the tunnel handlers in both directions once the success response is written.
     *
     * <p>The target side is attached on the target event loop and re-checks the tunnel identity,
     * so a tunnel replaced in between never keeps a half attached pipeline. The WebSocket side
     * relay is added last because its {@code handlerAdded} would otherwise be the first to open
     * target reads, before the target to WebSocket forwarder exists.</p>
     */
    private void attachTunnel(final ChannelHandlerContext ctx, final Channel target, final int gen) {
        if (generation(ctx).get() != gen || ctx.channel().attr(ATTR_TARGET).get() != target
                || !ctx.channel().isActive() || !target.isActive()) {
            target.close();
            return;
        }
        // The client sends tunnel data only after it received success, so attaching the
        // WebSocket to target forwarder here cannot drop payload
        ctx.pipeline().addLast(new WsProxyWsToRaw(target));

        target.eventLoop().execute(() -> {
            if (generation(ctx).get() != gen || ctx.channel().attr(ATTR_TARGET).get() != target
                    || !ctx.channel().isActive() || !target.isActive()) {
                target.close();
                return;
            }

            target.pipeline().addLast(new WsProxyRawToWs(ctx.channel()));
            // Resume the WebSocket when the target becomes writable again
            target.pipeline().addLast(new WritabilityRelayHandler(ctx.channel()));
            // Start reading only now, the client already got the success response
            target.config().setAutoRead(true);

            // Added after target reads are open, its handlerAdded resumes them on its own
            ctx.channel().eventLoop().execute(() -> {
                if (generation(ctx).get() != gen || ctx.channel().attr(ATTR_TARGET).get() != target
                        || !ctx.channel().isActive()) {
                    return;
                }
                ctx.pipeline().addLast(new WritabilityRelayHandler(target));
            });
        });
    }

    /**
     * Report a failed target connect only when it still belongs to the current generation.
     * A late failure from a replaced connect must not disturb the newer tunnel.
     * The WebSocket stays open and authorized, only this tunnel failed.
     */
    void handleConnectFailure(ChannelHandlerContext ctx, int gen, String address, int port) {
        if (generation(ctx).get() != gen) {
            sLogger.debug("ignore late connect failure {}:{} gen={}", address, port, gen);
            return;
        }
        if (ctx.channel().isActive()) {
            ControlMessage resp = new ControlMessage();
            resp.type = "response";
            resp.action = "failure";
            ctx.writeAndFlush(resp);
        }
    }

    @Override
    public void handlerAdded(ChannelHandlerContext ctx) throws Exception {
        super.handlerAdded(ctx);
        sLogger.trace("ctx={}", ctx);

        // Generate nonce for this connection
        byte[] nonce = new byte[32]; // 256bit nonce long enough
        sSecureRandom.nextBytes(nonce);
        ctx.channel().attr(ATTR_NONCE).set(nonce);
        ctx.channel().attr(ATTR_AUTHORIZED).set(false);
        ctx.channel().attr(ATTR_GENERATION).set(new AtomicInteger());
        ctx.channel().attr(ATTR_TARGET).set(null);

        ControlMessage msg = new ControlMessage();
        msg.type = "hello";
        if (mConfig.proxyUid != null) {
            msg.action = "hs256";
            msg.token  = Base64.getEncoder().encodeToString(nonce);
        }
        ctx.writeAndFlush(msg);

        ctx.channel()
                .closeFuture()
                .addListener(mCloseListener);
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) throws Exception {
        closeTarget(ctx);
        super.channelInactive(ctx);
    }

    /**
     * Close the current target connection and remove its forwarding handlers.
     * Also invalidates the current generation so a late connect response is dropped.
     *
     * @return cleanup of the previous target, completed after its RawToWs handler is removed
     */
    Future<Void> closeTarget(ChannelHandlerContext ctx) {
        generation(ctx).incrementAndGet();

        final Channel target = ctx.channel().attr(ATTR_TARGET).getAndSet(null);
        if (ctx.pipeline().get(WsProxyWsToRaw.class) != null) {
            ctx.pipeline().remove(WsProxyWsToRaw.class);
        }
        if (ctx.pipeline().get(WritabilityRelayHandler.class) != null) {
            ctx.pipeline().remove(WritabilityRelayHandler.class);
        }

        final Future<Void> pending = ctx.channel().attr(ATTR_TARGET_CLEANUP).get();
        if (target == null) {
            // A previous cleanup may still be running, the next connect must wait for it too
            return pending != null ? pending : ctx.executor().newSucceededFuture(null);
        }

        final Promise<Void> cleanup = ctx.executor().newPromise();
        ctx.channel().attr(ATTR_TARGET_CLEANUP).set(cleanup);
        cleanup.addListener(future -> {
            if (ctx.channel().attr(ATTR_TARGET_CLEANUP).get() == cleanup) {
                ctx.channel().attr(ATTR_TARGET_CLEANUP).set(null);
            }
        });

        target.eventLoop().execute(() -> {
            try {
                if (target.pipeline().get(WsProxyRawToWs.class) != null) {
                    target.pipeline().remove(WsProxyRawToWs.class);
                }
                target.close();
            } catch (Exception ex) {
                sLogger.debug("Failed to clean target {}", target);
                sLogger.debug("Failed to clean target", ex);
            } finally {
                // Complete even when the removal fails, a connect barrier must never hang
                cleanup.trySuccess(null);
            }
        });

        return cleanup;
    }

    /**
     * Remove the WebSocket side handler when the target socket is closed by peer.
     * Ignored when the generation advanced, so an old target never disturbs a new tunnel.
     */
    void onTargetClosed(final ChannelHandlerContext ctx, final Channel target, final int gen) {
        ctx.channel().eventLoop().execute(new Runnable() {
            @Override
            public void run() {
                if (generation(ctx).get() != gen) {
                    return;
                }
                if (ctx.channel().attr(ATTR_TARGET).get() == target) {
                    ctx.channel().attr(ATTR_TARGET).set(null);
                    if (ctx.pipeline().get(WsProxyWsToRaw.class) != null) {
                        ctx.pipeline().remove(WsProxyWsToRaw.class);
                    }
                    if (ctx.pipeline().get(WritabilityRelayHandler.class) != null) {
                        ctx.pipeline().remove(WritabilityRelayHandler.class);
                    }
                    sendTargetClosed(ctx, gen);
                }
            }
        });
    }

    /**
     * Notify the client that the current target closed, the WebSocket stays reusable.
     */
    private void sendTargetClosed(ChannelHandlerContext ctx, int gen) {
        if (!ctx.channel().isActive()) {
            return;
        }
        ControlMessage event = new ControlMessage();
        event.type = "event";
        event.action = "closed";
        event.generation = gen;
        ctx.writeAndFlush(event);
    }

    private static AtomicInteger generation(ChannelHandlerContext ctx) {
        return ctx.channel().attr(ATTR_GENERATION).get();
    }

    /**
     * Handle authorization message from client (new protocol).
     * Client sends authorization once per WebSocket connection to avoid
     * sending tokens with every request.
     */
    private void handleAuthorization(ChannelHandlerContext ctx, ControlMessage msg) {
        if (mConfig.proxyUid == null) {
            // Auth is driven by the server configuration, an open server accepts the connection
            sLogger.info("Authorization not required, accept {}", ctx.channel().remoteAddress());
            ControlMessage resp = new ControlMessage();
            resp.type = "authorized";
            ctx.writeAndFlush(resp);
            return;
        }

        byte[] nonce = ctx.channel().attr(ATTR_NONCE).get();

        // Build expected credential using only secret and nonce
        String expectedCredential = new ControlAuthBuilder()
                .setSecret(mConfig.proxyUid)
                .setNonce(nonce)
                .build();

        if (ControlAuthBuilder.matches(expectedCredential, msg.token)) {
            // Authorization successful
            ctx.channel().attr(ATTR_AUTHORIZED).set(true);
            sLogger.info("WebSocket connection {} authorized successfully", ctx.channel().remoteAddress());

            ControlMessage resp = new ControlMessage();
            resp.type = "authorized";
            ctx.writeAndFlush(resp);
        } else {
            // Authorization failed
            sLogger.warn("Authorization failed for {}", ctx.channel().remoteAddress());

            ControlMessage resp = new ControlMessage();
            resp.type = "response";
            resp.action = "reject";
            ctx.writeAndFlush(resp).addListener(ChannelFutureListener.CLOSE);
        }
    }

    @Override // SimpleChannelInboundHandler
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) throws Exception {
        // sLogger.trace("ctx={}", ctx, cause);
        sLogger.debug("connection exception={}", cause.toString());
        if (ctx.channel().isActive()) {
            ctx.channel().writeAndFlush(Unpooled.EMPTY_BUFFER)
                    .addListener(ChannelFutureListener.CLOSE);
        }
    }

    private final ChannelFutureListener mCloseListener = new ChannelFutureListener() {
        @Override
        public void operationComplete(ChannelFuture future) throws Exception {
            //sLogger.trace("future={} channel={}", future, future.channel());
            sLogger.debug("connection lost {}", future.channel().remoteAddress());
        }
    };
}
