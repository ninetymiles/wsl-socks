package com.rex.proxy.websocket;

import com.rex.proxy.WslLocal;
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

import java.util.concurrent.TimeUnit;

/**
 * Handle control messages of one tunnel over a pooled WebSocket connection.
 * The connection is already authorized when this handler is added, so it sends connect directly.
 * Note: Requires WsProxyControlCodec in the pipeline before this handler to convert TextWebSocketFrame to ControlMessage.
 */
public class WsClientHandler extends SimpleChannelInboundHandler<ControlMessage> {

    private static final Logger sLogger = LoggerFactory.getLogger(WsClientHandler.class);

    // Wait at most this long for the success/failure response of a connect request
    private static final long CONNECT_RESPONSE_TIMEOUT_MILLIS = 10000;

    // Mark a pooled WebSocket whose current tunnel finished the connect handshake
    static final AttributeKey<Boolean> ATTR_ESTABLISHED = AttributeKey.valueOf("ws.tunnel.established");

    private final Channel mLocalChannel; // Accepted local client channel, SOCKS or HTTP
    private final String mDstAddress;
    private final int mDstPort;
    private final Runnable mConnectTimeout; // Invoked when no connect response arrives in time
    private final Runnable mConnectFailed; // Invoked when the server reports this target connect failed

    private boolean mConnectSent;
    private ScheduledFuture<?> mTimeoutFuture;
    // Generation of the current tunnel, received from success and matched against closed
    private int mGeneration = -1;

    public WsClientHandler(Channel channel, String dstAddr, int dstPort,
                           Runnable connectTimeout, Runnable connectFailed) {
        sLogger.trace("<init> dstAddr={} dstPort={}", dstAddr, dstPort);
        mLocalChannel = channel;
        mDstAddress = dstAddr;
        mDstPort = dstPort;
        mConnectTimeout = connectTimeout;
        mConnectFailed = connectFailed;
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
        sLogger.trace("WsClientHandler added to pipeline");

        sendConnectRequest(ctx);
        scheduleTimeout(ctx);
    }

    @Override // SimpleChannelInboundHandler
    protected void channelRead0(ChannelHandlerContext ctx, ControlMessage response) throws Exception {
        sLogger.trace("read msg:{}", response);

        // Server notifies the end of the current target, the WebSocket stays reusable.
        // Ignore a late event that belongs to a previous tunnel.
        if ("event".equalsIgnoreCase(response.type) && "closed".equalsIgnoreCase(response.action)) {
            if (response.generation != null && response.generation == mGeneration) {
                sLogger.debug("Target closed by remote, close local {}", mLocalChannel);
                mLocalChannel.close();
            }
            return;
        }

        if (!"response".equalsIgnoreCase(response.type)) {
            return;
        }

        cancelTimeout();
        if ("success".equalsIgnoreCase(response.action)) {
            // Success
            sLogger.debug("Relay {} with {}", mLocalChannel, ctx.channel());
            if (response.generation != null) {
                mGeneration = response.generation;
            }
            ctx.channel().attr(ATTR_ESTABLISHED).set(true);
            //ctx.pipeline().addLast(new LoggingHandler(LogLevel.DEBUG)); // Print relayed data
            // Resume the local side when the WebSocket becomes writable again
            ctx.pipeline().addLast(new WritabilityRelayHandler(mLocalChannel));
            ctx.pipeline().addLast(new WsProxyWsToRaw(mLocalChannel));

            // Attach the local side on the local event loop: the state handler reacts to the
            // event below and dispatches its own work to the same loop, so it runs after this.
            final Channel wsChannel = ctx.channel();
            Runnable attachLocal = () -> {
                if (!mLocalChannel.isActive()) {
                    return;
                }
                // Resume the WebSocket when the local side becomes writable again
                mLocalChannel.pipeline().addLast(new WsProxyRawToWs(wsChannel));
                mLocalChannel.pipeline().addLast(new WritabilityRelayHandler(wsChannel));
            };
            if (mLocalChannel.eventLoop().inEventLoop()) {
                attachLocal.run();
            } else {
                mLocalChannel.eventLoop().execute(attachLocal);
            }

            // XXX: Fire event on pipeline, make sure deliver to all the handlers
            ctx.pipeline().fireUserEventTriggered(WslLocal.RemoteStateEvent.REMOTE_READY);

            // Stay in the pipeline to handle the closed event of this tunnel
        } else if ("failure".equalsIgnoreCase(response.action)) {
            // Only this target failed, the WebSocket stays reusable and authorized
            sLogger.debug("WsClient got target failure response");
            if (mConnectFailed != null) {
                mConnectFailed.run();
            }
        } else {
            // Reject or unknown response, the authorization is not trustworthy any more
            sLogger.warn("WsClient got response {}", response.action);
            ctx.pipeline().fireUserEventTriggered(WslLocal.RemoteStateEvent.REMOTE_FAILED);

            // Close the socket immediately, avoid server left in TIME_WAIT state
            ctx.writeAndFlush(Unpooled.EMPTY_BUFFER)
                    .addListener(ChannelFutureListener.CLOSE);
        }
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
