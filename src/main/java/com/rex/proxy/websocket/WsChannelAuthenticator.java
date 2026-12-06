package com.rex.proxy.websocket;

import com.rex.proxy.websocket.control.ControlAuthBuilder;
import com.rex.proxy.websocket.control.ControlMessage;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.util.concurrent.Promise;
import io.netty.util.concurrent.ScheduledFuture;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Base64;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Authorize a freshly handshaken pooled WebSocket connection before it is marked ready.
 * Added by {@link PooledWsClientInitializer} after the control codec, removed once done.
 * When no secret is configured, or the server hello carries no nonce, the connection is
 * ready without an authorization round trip.
 */
public class WsChannelAuthenticator extends SimpleChannelInboundHandler<ControlMessage> {

    private static final Logger sLogger = LoggerFactory.getLogger(WsChannelAuthenticator.class);

    // Waiting time for hello/authorization, 0 disables it
    static final int DEFAULT_HANDSHAKE_TIMEOUT_SECONDS = 10;

    private final Promise<Channel> mReady;
    private final String mSecret;
    private final int mTimeoutSeconds;

    private boolean mAuthorizationSent;
    private boolean mDone;
    private ScheduledFuture<?> mTimeoutFuture;

    public WsChannelAuthenticator(Promise<Channel> ready, String secret) {
        this(ready, secret, DEFAULT_HANDSHAKE_TIMEOUT_SECONDS);
    }

    WsChannelAuthenticator(Promise<Channel> ready, String secret, int timeoutSeconds) {
        sLogger.trace("<init> timeoutSeconds={}", timeoutSeconds);
        mReady = ready;
        mSecret = secret;
        mTimeoutSeconds = timeoutSeconds;
    }

    @Override // ChannelInboundHandler
    public void handlerAdded(ChannelHandlerContext ctx) throws Exception {
        super.handlerAdded(ctx);
        if (mSecret == null) {
            // No auth configured, the connection is ready as soon as the handshake is done.
            // Remove after handlerAdded returns, a handler may not remove itself here.
            mDone = true;
            mReady.trySuccess(ctx.channel());
            ctx.executor().execute(new Runnable() {
                @Override
                public void run() {
                    removeSelf(ctx);
                }
            });
            return;
        }
        scheduleTimeout(ctx);
    }

    @Override // ChannelInboundHandler
    public void handlerRemoved(ChannelHandlerContext ctx) throws Exception {
        cancelTimeout();
        super.handlerRemoved(ctx);
    }

    @Override // SimpleChannelInboundHandler
    protected void channelRead0(ChannelHandlerContext ctx, ControlMessage msg) throws Exception {
        sLogger.trace("read msg:{}", msg);
        if (mDone) {
            return;
        }

        if ("hello".equalsIgnoreCase(msg.type)) {
            handleHello(ctx, msg);
        } else if ("authorized".equalsIgnoreCase(msg.type)) {
            ready(ctx);
        } else {
            // reject or any unexpected message, the connection must not be handed out
            fail(ctx, new IllegalStateException("Unexpected authorization message: " + msg.type));
        }
    }

    private void handleHello(ChannelHandlerContext ctx, ControlMessage hello) {
        if (hello.token == null) {
            // The server does not require authorization, connect without sending it
            sLogger.debug("Server hello without nonce, authorization not required");
            ready(ctx);
            return;
        }
        if (mAuthorizationSent) {
            return;
        }
        mAuthorizationSent = true;

        ControlMessage authorization = new ControlMessage();
        authorization.type = "authorization";
        try {
            authorization.token = new ControlAuthBuilder()
                    .setSecret(mSecret)
                    .setNonce(Base64.getDecoder().decode(hello.token))
                    .build();
        } catch (IllegalArgumentException ex) {
            fail(ctx, ex);
            return;
        }
        sLogger.trace("Send authorization");
        ctx.writeAndFlush(authorization);
    }

    private void ready(ChannelHandlerContext ctx) {
        if (mDone) {
            return;
        }
        mDone = true;
        cancelTimeout();
        removeSelf(ctx);
        sLogger.debug("Pooled WebSocket connection ready {}", ctx.channel());
        mReady.trySuccess(ctx.channel());
    }

    private void fail(ChannelHandlerContext ctx, Throwable cause) {
        if (mDone) {
            return;
        }
        mDone = true;
        cancelTimeout();
        removeSelf(ctx);
        sLogger.debug("Pooled WebSocket authorization failed - {}", cause.toString());
        mReady.tryFailure(cause);
        ctx.close();
    }

    private void removeSelf(ChannelHandlerContext ctx) {
        if (ctx.pipeline().context(this) != null) {
            ctx.pipeline().remove(this);
        }
    }

    private void scheduleTimeout(final ChannelHandlerContext ctx) {
        if (mTimeoutSeconds <= 0) {
            return;
        }
        mTimeoutFuture = ctx.executor().schedule(new Runnable() {
            @Override
            public void run() {
                mTimeoutFuture = null;
                fail(ctx, new TimeoutException("Authorization not completed in " + mTimeoutSeconds + "s"));
            }
        }, mTimeoutSeconds, TimeUnit.SECONDS);
    }

    private void cancelTimeout() {
        if (mTimeoutFuture != null) {
            mTimeoutFuture.cancel(false);
            mTimeoutFuture = null;
        }
    }
}
