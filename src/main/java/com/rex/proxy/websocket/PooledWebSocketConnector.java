package com.rex.proxy.websocket;

import com.rex.proxy.WslLocal;
import com.rex.proxy.websocket.control.ControlMessage;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.SimpleUserEventChannelHandler;
import io.netty.util.concurrent.Future;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

/**
 * Helper class to manage pooled WebSocket connections.
 * Handles acquiring a connection from the pool, sending connect request,
 * and setting up data forwarding handlers.
 */
public class PooledWebSocketConnector {

    private static final Logger sLogger = LoggerFactory.getLogger(PooledWebSocketConnector.class);

    /**
     * Connect to target address using a pooled WebSocket connection.
     *
     * @param dstAddr Destination address
     * @param dstPort Destination port
     * @param localCtx Local socket context (SOCKS or HTTP)
     * @param stateHandlerFactory Creates a state handler per attempt, a retry needs a fresh instance
     */
    public static void connect(
            String dstAddr,
            int dstPort,
            ChannelHandlerContext localCtx,
            Supplier<SimpleUserEventChannelHandler<WslLocal.RemoteStateEvent>> stateHandlerFactory) {

        sLogger.debug("Connect to {}:{} using pooled WebSocket", dstAddr, dstPort);
        new Tunnel(dstAddr, dstPort, localCtx, stateHandlerFactory).start();
    }

    /**
     * One tunnel over one pooled WebSocket connection.
     * A tunnel owns the acquire, assemble, release and retry sequence of a single local connection.
     */
    private static final class Tunnel {

        private final String mDstAddr;
        private final int mDstPort;
        private final ChannelHandlerContext mLocalCtx;
        private final Supplier<SimpleUserEventChannelHandler<WslLocal.RemoteStateEvent>> mStateHandlerFactory;

        private volatile Channel mWsChannel;
        private volatile ChannelFutureListener mWsCloseListener;
        private volatile SimpleUserEventChannelHandler<WslLocal.RemoteStateEvent> mStateHandler;
        private volatile boolean mLocalClosed;
        private final AtomicBoolean mFinished = new AtomicBoolean();

        Tunnel(String dstAddr, int dstPort, ChannelHandlerContext localCtx,
               Supplier<SimpleUserEventChannelHandler<WslLocal.RemoteStateEvent>> stateHandlerFactory) {
            mDstAddr = dstAddr;
            mDstPort = dstPort;
            mLocalCtx = localCtx;
            mStateHandlerFactory = stateHandlerFactory;
        }

        void start() {
            mLocalCtx.channel().closeFuture().addListener(future -> onLocalClosed());
            acquire(0);
        }

        private void acquire(final int attempt) {
            WebSocketChannelPoolManager.getInstance().acquire().addListener(new io.netty.util.concurrent.GenericFutureListener<Future<Channel>>() {
                @Override
                public void operationComplete(Future<Channel> future) {
                    if (!future.isSuccess()) {
                        sLogger.warn("Failed to acquire WebSocket channel: {}", future.cause().toString());
                        if (!mLocalClosed) {
                            reportFailure();
                        }
                        return;
                    }
                    final Channel wsChannel = future.getNow();
                    if (mLocalClosed || mFinished.get()) {
                        wsChannel.close();
                        return;
                    }
                    if (wsChannel.eventLoop().inEventLoop()) {
                        assemble(wsChannel, attempt);
                    } else {
                        wsChannel.eventLoop().execute(() -> assemble(wsChannel, attempt));
                    }
                }
            });
        }

        private void assemble(Channel wsChannel, final int attempt) {
            if (mFinished.get()) {
                // The tunnel finished while this acquisition was in flight
                wsChannel.close();
                return;
            }
            try {
                mWsChannel = wsChannel;
                wsChannel.attr(WsClientHandler.ATTR_ESTABLISHED).set(false);
                boolean reused = Boolean.TRUE.equals(wsChannel.attr(WebSocketChannelPoolManager.ATTR_REUSED).get());

                // A handler instance can not be added again after removal, so every attempt
                // needs its own handler from the factory
                mStateHandler = mStateHandlerFactory.get();
                wsChannel.pipeline().addLast("stateHandler", mStateHandler);
                WsClientHandler clientHandler = new WsClientHandler(
                        mLocalCtx.channel(), mDstAddr, mDstPort,
                        () -> onConnectTimeout(attempt, reused),
                        this::onConnectFailed);
                wsChannel.pipeline().addLast("wsClientHandler", clientHandler);

                mWsCloseListener = future -> {
                    if (!tryFinish()) {
                        return;
                    }
                    sLogger.debug("WebSocket connection lost {}", future.channel().remoteAddress());
                    if (mLocalCtx.channel().isActive()) {
                        mLocalCtx.channel().close();
                    }
                };
                wsChannel.closeFuture().addListener(mWsCloseListener);
            } catch (Exception ex) {
                // This runs inside the pool acquisition callback, outside the inbound request try/catch,
                // so a failed assembly must report the failure and close the channel explicitly.
                sLogger.warn("Failed to assemble pooled channel - {}", ex.getClass().getSimpleName());
                sLogger.debug("Failed to assemble pooled channel", ex);
                wsChannel.close();
                if (!mLocalClosed) {
                    reportFailure();
                }
            }
        }

        private void onLocalClosed() {
            mLocalClosed = true;
            // Win the completion before the null check, otherwise an in-flight acquire
            // may assemble a tunnel that nobody will ever clean up
            if (!tryFinish()) {
                return;
            }

            Channel wsChannel = mWsChannel;
            if (wsChannel == null) {
                return;
            }
            removeWsCloseListener(wsChannel);

            if (Boolean.TRUE.equals(wsChannel.attr(WsClientHandler.ATTR_ESTABLISHED).get()) && wsChannel.isActive()) {
                // Stop forwarding local reads before sending disconnect. A read that is already
                // queued in the local event loop would otherwise be written to a WebSocket that
                // the next tunnel may already have acquired.
                removeRawToWs();

                // The tunnel is alive, release the target first, then return the connection to the pool
                ControlMessage msg = new ControlMessage();
                msg.type = "request";
                msg.action = "disconnect";
                wsChannel.writeAndFlush(msg).addListener(future -> {
                    if (future.isSuccess()) {
                        WebSocketChannelPoolManager.getInstance().release(wsChannel);
                    } else {
                        wsChannel.close();
                    }
                });
            } else {
                // Tunnel never established, the WebSocket may be half dead and must not be reused
                wsChannel.close();
            }
        }

        private void onConnectTimeout(int attempt, boolean reused) {
            if (mFinished.get()) {
                return;
            }
            Channel wsChannel = mWsChannel;
            if (wsChannel != null) {
                removeWsCloseListener(wsChannel);
                if (mStateHandler != null && wsChannel.pipeline().context(mStateHandler) != null) {
                    wsChannel.pipeline().remove(mStateHandler);
                }
                wsChannel.close();
                mWsChannel = null;
            }

            if (mLocalClosed) {
                return;
            }
            if (attempt == 0 && reused) {
                // A dead pooled connection caused the timeout, retry once with a fresh connection
                acquire(1);
                return;
            }
            reportFailure();
        }

        /**
         * The server reported that this target failed to connect. The WebSocket itself is healthy,
         * so finish this tunnel and return the connection to the pool instead of closing it.
         */
        private void onConnectFailed() {
            // Only the winner of the completion may report and release, a concurrent
            // local close already owns the cleanup otherwise
            if (!reportFailure()) {
                return;
            }

            Channel wsChannel = mWsChannel;
            if (wsChannel == null) {
                return;
            }
            // The tunnel no longer owns the connection, do not let a later close close the local side
            removeWsCloseListener(wsChannel);
            WebSocketChannelPoolManager.getInstance().release(wsChannel);
        }

        /**
         * Remove the local to WebSocket forwarding handler.
         * The local pipeline may already be destroyed, disconnect and release must still proceed.
         */
        private void removeRawToWs() {
            try {
                if (mLocalCtx.pipeline().get(WsProxyRawToWs.class) != null) {
                    mLocalCtx.pipeline().remove(WsProxyRawToWs.class);
                }
            } catch (Exception ex) {
                sLogger.debug("Failed to remove {} - {}", WsProxyRawToWs.class.getSimpleName(), ex.toString());
            }
        }

        private void removeWsCloseListener(Channel wsChannel) {
            if (mWsCloseListener != null && wsChannel != null) {
                wsChannel.closeFuture().removeListener(mWsCloseListener);
                mWsCloseListener = null;
            }
        }

        /**
         * Try to become the only thread that finishes this tunnel.
         */
        private boolean tryFinish() {
            return mFinished.compareAndSet(false, true);
        }

        /**
         * @return true when this caller won the completion and reported the failure
         */
        private boolean reportFailure() {
            if (!tryFinish()) {
                return false;
            }
            try {
                SimpleUserEventChannelHandler<WslLocal.RemoteStateEvent> stateHandler = mStateHandler;
                if (stateHandler == null) {
                    stateHandler = mStateHandlerFactory.get();
                }
                stateHandler.userEventTriggered(mLocalCtx, WslLocal.RemoteStateEvent.REMOTE_FAILED);
            } catch (Exception ex) {
                sLogger.debug("Failed to report remote failure", ex);
            }
            return true;
        }
    }
}
