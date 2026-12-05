package com.rex.proxy.websocket;

import com.rex.proxy.WslLocal;
import com.rex.proxy.websocket.control.ControlAuthBuilder;
import com.rex.proxy.websocket.control.ControlMessage;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.util.AttributeKey;
import io.netty.util.concurrent.ScheduledFuture;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Base64;
import java.util.concurrent.TimeUnit;

/**
 * Handle control messages from WebSocket server.
 * Note: Requires WsProxyControlCodec in the pipeline before this handler to convert TextWebSocketFrame to ControlMessage.
 */
public class WsClientHandler extends SimpleChannelInboundHandler<ControlMessage> {

    private static final Logger sLogger = LoggerFactory.getLogger(WsClientHandler.class);

    // Wait at most this long for the success/failure response of a connect request
    private static final long CONNECT_RESPONSE_TIMEOUT_MILLIS = 10000;

    // Mark a pooled WebSocket whose current tunnel finished the connect handshake
    static final AttributeKey<Boolean> ATTR_ESTABLISHED = AttributeKey.valueOf("ws.tunnel.established");

    private final Channel mSocksChannel; // Accepted socks client
    private final String mDstAddress;
    private final int mDstPort;
    private final String mSecret;
    private final boolean mReused; // Reused pooled connection is already authorized
    private final Runnable mConnectTimeout; // Invoked when no connect response arrives in time

    private byte[] mNonce;
    private boolean mAuthSent;
    private boolean mConnectSent;
    private ScheduledFuture<?> mTimeoutFuture;

    public WsClientHandler(Channel channel, String dstAddr, int dstPort, String secret, boolean reused, Runnable connectTimeout) {
        sLogger.trace("<init> dstAddr={} dstPort={} reused={}", dstAddr, dstPort, reused);
        mSocksChannel = channel;
        mDstAddress = dstAddr;
        mDstPort = dstPort;
        mSecret = secret;
        mReused = reused;
        mConnectTimeout = connectTimeout;
    }

    @Override // ChannelInboundHandler
    public void handlerRemoved(ChannelHandlerContext ctx) throws Exception {
        // Never let a released channel be closed by a stale connect response timeout
        cancelTimeout();
        super.handlerRemoved(ctx);
    }

    @Override // ChannelInboundHandler
    public void handlerAdded(ChannelHandlerContext ctx) throws Exception {
        super.handlerAdded(ctx);
        sLogger.trace("WsClientHandler added to pipeline, reused={}", mReused);

        // A reused connection is already authorized, and a connection without auth can connect directly.
        // Only a new connection with auth must wait for hello and finish authorization first.
        if (mReused || mSecret == null) {
            sendConnectRequest(ctx);
            scheduleTimeout(ctx);
        }
    }

    @Override // SimpleChannelInboundHandler
    protected void channelRead0(ChannelHandlerContext ctx, ControlMessage response) throws Exception {
        sLogger.trace("read msg:{}", response);

        if ("response".equalsIgnoreCase(response.type)) {
            cancelTimeout();
            if ("success".equalsIgnoreCase(response.action)) {
                // Success
                sLogger.debug("Relay {} with {}", mSocksChannel, ctx.channel());
                ctx.channel().attr(ATTR_ESTABLISHED).set(true);
                //ctx.pipeline().addLast(new LoggingHandler(LogLevel.DEBUG)); // Print relayed data
                ctx.pipeline().addLast(new WsProxyWsToRaw(mSocksChannel));
                mSocksChannel.pipeline().addLast(new WsProxyRawToWs(ctx.channel()));

                // XXX: Fire event on pipeline, make sure deliver to all the handlers
                ctx.pipeline().fireUserEventTriggered(WslLocal.RemoteStateEvent.REMOTE_READY);

                // Remove this handler after successful connection setup
                ctx.pipeline().remove(this);
            } else {
                // Failure
                sLogger.warn("WsClient got response {}", response.action);
                ctx.pipeline().fireUserEventTriggered(WslLocal.RemoteStateEvent.REMOTE_FAILED);

                // Close the socket immediately, avoid server left in TIME_WAIT state
                ctx.writeAndFlush(Unpooled.EMPTY_BUFFER)
                        .addListener(ChannelFutureListener.CLOSE);
            }
        } else if ("authorized".equalsIgnoreCase(response.type)) {
            // Authorization successful, now send connect request
            sLogger.debug("Authorization successful, sending connect request");
            sendConnectRequest(ctx);
            scheduleTimeout(ctx);
        } else if ("hello".equalsIgnoreCase(response.type)) {
            if (response.token != null) {
                mNonce = Base64.getDecoder().decode(response.token);
            }

            // New connection with auth, finish authorization before connecting
            if (mSecret != null && !mAuthSent && !mConnectSent) {
                sendAuthorization(ctx);
            }
        }
    }

    /**
     * Send authorization message to server (new protocol)
     */
    private void sendAuthorization(ChannelHandlerContext ctx) {
        mAuthSent = true;
        ControlMessage authMsg = new ControlMessage();
        authMsg.type = "authorization";
        // Token = HMAC(secret, nonce)
        authMsg.token = new ControlAuthBuilder()
                .setSecret(mSecret)
                .setNonce(mNonce)
                .build();
        sLogger.trace("Send authorization");
        ctx.writeAndFlush(authMsg);
    }

    /**
     * Send connect request to WslServer
     */
    private void sendConnectRequest(ChannelHandlerContext ctx) {
        if (mConnectSent) {
            return;
        }
        mConnectSent = true;

        ControlMessage request = new ControlMessage();
        request.type = "request";
        request.action = "connect";
        request.address = mDstAddress;
        request.port = mDstPort;

        sLogger.trace("Send connect request: address={} port={}", mDstAddress, mDstPort);
        ctx.writeAndFlush(request);
    }

    private void scheduleTimeout(final ChannelHandlerContext ctx) {
        cancelTimeout();
        mTimeoutFuture = ctx.executor().schedule(new Runnable() {
            @Override
            public void run() {
                if (mTimeoutFuture == null) {
                    return;
                }
                sLogger.warn("Connect response timeout {}:{}", mDstAddress, mDstPort);
                if (mConnectTimeout != null) {
                    mConnectTimeout.run();
                } else {
                    ctx.pipeline().fireUserEventTriggered(WslLocal.RemoteStateEvent.REMOTE_FAILED);
                }
                ctx.close();
            }
        }, CONNECT_RESPONSE_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS);
    }

    private void cancelTimeout() {
        if (mTimeoutFuture != null) {
            mTimeoutFuture.cancel(false);
            mTimeoutFuture = null;
        }
    }

    @Override // SimpleChannelInboundHandler
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) throws Exception {
        //sLogger.warn("ClientHandler caught exception\n", cause);
        sLogger.debug("{}", cause.toString());
        cancelTimeout();
        ctx.close();
        //mOutput.close();
    }
}
