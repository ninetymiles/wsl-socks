package com.rex.proxy.websocket;

import com.rex.proxy.WslLocal;
import com.rex.proxy.websocket.control.WsProxyControlCodec;
import io.netty.bootstrap.Bootstrap;
import io.netty.channel.*;
import io.netty.channel.pool.AbstractChannelPoolHandler;
import io.netty.channel.pool.ChannelHealthChecker;
import io.netty.channel.pool.FixedChannelPool;
import io.netty.channel.pool.FixedChannelPool.AcquireTimeoutAction;
import io.netty.channel.socket.nio.NioSocketChannel;
import io.netty.util.AttributeKey;
import io.netty.util.concurrent.Future;
import io.netty.util.concurrent.ImmediateEventExecutor;
import io.netty.util.concurrent.Promise;
import io.netty.util.concurrent.ScheduledFuture;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.InetSocketAddress;
import java.net.URI;
import java.util.List;
import java.util.concurrent.TimeUnit;

import javax.net.ssl.SSLException;

/**
 * Manages one global WebSocket connection pool towards the proxy server.
 * A pooled connection can serve any target, the target address is only carried in the connect message.
 */
public class WebSocketChannelPoolManager {

    private static final Logger sLogger = LoggerFactory.getLogger(WebSocketChannelPoolManager.class);

    // Pool configuration
    private static final int POOL_MAX_PENDING_ACQUIRES = 100;
    private static final long POOL_ACQUIRE_TIMEOUT_MILLIS = 10000; // 10 seconds

    static final AttributeKey<Boolean> ATTR_REUSED = AttributeKey.valueOf("ws.pool.reused");
    private static final AttributeKey<Boolean> ATTR_USED = AttributeKey.valueOf("ws.pool.used");
    private static final AttributeKey<ScheduledFuture<?>> ATTR_LEASE = AttributeKey.valueOf("ws.pool.lease");

    // Singleton instance
    private static volatile WebSocketChannelPoolManager sInstance;

    // Snapshot of the values the pool needs, the mutable configuration is not shared
    private volatile URI mProxyUri;
    private volatile String mProxyUid;
    private volatile Boolean mProxyCertVerify;
    private volatile int mMaxConnections;
    private volatile int mIdleSeconds;

    private volatile FixedChannelPool mPool;

    private WebSocketChannelPoolManager() {
        sLogger.trace("<init>");
    }

    /**
     * Get singleton instance
     */
    public static WebSocketChannelPoolManager getInstance() {
        if (sInstance == null) {
            synchronized (WebSocketChannelPoolManager.class) {
                if (sInstance == null) {
                    sInstance = new WebSocketChannelPoolManager();
                }
            }
        }
        return sInstance;
    }

    /**
     * Create the fixed pool. Called by {@link WslLocal#start()}, the pool uses its worker group.
     */
    public synchronized void init(WslLocal.Configuration config, EventLoopGroup group) {
        shutdown();

        mProxyUri = config.proxyUri;
        mProxyUid = config.proxyUid;
        mProxyCertVerify = config.proxyCertVerify;
        mMaxConnections = config.poolMaxConnections;
        mIdleSeconds = config.poolIdleSeconds;

        // Validate the SSL context once here so a broken wss setup fails at start
        // instead of repeatedly when each pooled channel is created.
        if (mProxyUri != null && "wss".equalsIgnoreCase(mProxyUri.getScheme())) {
            try {
                PooledWsClientInitializer.createSslContext(mProxyUri, mProxyCertVerify);
            } catch (SSLException ex) {
                throw new IllegalStateException("Failed to init ssl", ex);
            }
        }

        final URI proxyUri = mProxyUri;
        String wsHost = proxyUri.getHost();
        int wsPort = proxyUri.getPort();
        if (wsPort == -1) {
            if ("wss".equalsIgnoreCase(proxyUri.getScheme())) {
                wsPort = 443;
            } else {
                wsPort = 80;
            }
        }
        InetSocketAddress serverAddress = InetSocketAddress.createUnresolved(wsHost, wsPort);

        Bootstrap bootstrap = new Bootstrap()
                .group(group)
                .channel(NioSocketChannel.class)
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, 15000)
                .option(ChannelOption.SO_KEEPALIVE, true)
                .remoteAddress(serverAddress);

        AbstractChannelPoolHandler poolHandler = new AbstractChannelPoolHandler() {
            @Override
            public void channelCreated(Channel ch) throws Exception {
                sLogger.debug("Create new WebSocket channel {}", ch);
                new PooledWsClientInitializer(mProxyUri, mProxyUid, mProxyCertVerify).initChannel((io.netty.channel.socket.SocketChannel) ch);

                // FixedChannelPool only returns a permit on release(), so a channel closed by any
                // handler while acquired must be released to avoid leaking a permit forever.
                // A second release closes the channel instead of returning it, which is safe
                // because the first release already returned the permit.
                ch.closeFuture().addListener(future -> {
                    final FixedChannelPool pool = mPool;
                    if (pool != null) {
                        pool.release(ch);
                    }
                });
            }

            @Override
            public void channelAcquired(Channel ch) throws Exception {
                ScheduledFuture<?> lease = ch.attr(ATTR_LEASE).getAndSet(null);
                if (lease != null) {
                    lease.cancel(false);
                }
                boolean reused = Boolean.TRUE.equals(ch.attr(ATTR_USED).get());
                ch.attr(ATTR_USED).set(true);
                ch.attr(ATTR_REUSED).set(reused);
                sLogger.debug("Acquired channel {} from pool, reused={}", ch, reused);
            }

            @Override
            public void channelReleased(Channel ch) throws Exception {
                if (mIdleSeconds > 0) {
                    ScheduledFuture<?> lease = ch.eventLoop().schedule(
                            () -> ch.close(), mIdleSeconds, TimeUnit.SECONDS);
                    ch.attr(ATTR_LEASE).set(lease);
                }
                sLogger.debug("Released channel {} to pool", ch);
            }
        };

        ChannelHealthChecker healthChecker = channel -> {
            Promise<Channel> ready = channel.attr(PooledWsClientInitializer.ATTR_READY).get();
            boolean healthy = channel.isActive() && ready != null && ready.isSuccess();
            sLogger.trace("Health check for channel {}: {}", channel, healthy);
            return channel.eventLoop().newSucceededFuture(healthy);
        };

        mPool = new FixedChannelPool(bootstrap, poolHandler, healthChecker,
                AcquireTimeoutAction.FAIL, POOL_ACQUIRE_TIMEOUT_MILLIS,
                mMaxConnections, POOL_MAX_PENDING_ACQUIRES);
        sLogger.info("WebSocket pool created, maxConnections={}", mMaxConnections);
    }

    /**
     * Acquire a channel that finished the WebSocket handshake and is ready for a connect request.
     */
    public Future<Channel> acquire() {
        final FixedChannelPool pool = mPool;
        if (pool == null) {
            Promise<Channel> failed = ImmediateEventExecutor.INSTANCE.newPromise();
            failed.setFailure(new IllegalStateException("WebSocket pool not initialized"));
            return failed;
        }

        final Promise<Channel> result = ImmediateEventExecutor.INSTANCE.newPromise();
        pool.acquire().addListener((Future<Channel> future) -> {
            if (!future.isSuccess()) {
                result.tryFailure(future.cause());
                return;
            }

            final Channel channel = future.getNow();
            Promise<Channel> ready = channel.attr(PooledWsClientInitializer.ATTR_READY).get();
            if (ready == null) {
                result.tryFailure(new IllegalStateException("Pooled channel without handshake promise"));
                channel.close();
                return;
            }

            if (ready.isDone()) {
                if (ready.isSuccess()) {
                    result.trySuccess(channel);
                } else {
                    result.tryFailure(ready.cause());
                    channel.close();
                }
                return;
            }

            ready.addListener((Future<Channel> handshake) -> {
                if (handshake.isSuccess()) {
                    result.trySuccess(channel);
                } else {
                    result.tryFailure(handshake.cause());
                    channel.close();
                }
            });
        });
        return result;
    }

    /**
     * Reset the channel to the reusable protocol state and put it back, close it when that fails.
     */
    public void release(final Channel channel) {
        if (channel == null) {
            return;
        }
        channel.eventLoop().execute(() -> release0(channel));
    }

    private void release0(Channel channel) {
        final FixedChannelPool pool = mPool;
        if (pool == null) {
            channel.close();
            return;
        }
        if (!channel.isActive()) {
            channel.close();
            return;
        }

        ChannelHandlerContext boundary = channel.pipeline().context(WsProxyControlCodec.class);
        if (boundary == null) {
            sLogger.warn("Release channel {} without control codec, closing", channel);
            channel.close();
            return;
        }

        // Remove everything after the control codec, it is the boundary of tunnel level handlers
        ChannelPipeline pipeline = channel.pipeline();
        List<String> names = pipeline.names();
        int boundaryIndex = names.indexOf(boundary.name());

        // lastContext() is the last real handler, everything between it and the codec is tunnel level
        int lastRealIndex = names.indexOf(pipeline.lastContext().name());
        for (int index = lastRealIndex; index > boundaryIndex; index--) {
            pipeline.remove(names.get(index));
        }

        // The control codec must be the last real handler, otherwise the channel is not reusable
        if (pipeline.lastContext() != boundary || !channel.isActive()) {
            sLogger.warn("Release channel {} with residual handlers {}, closing", channel, pipeline.names());
            channel.close();
            return;
        }

        // A tunnel may have paused reads for backpressure, never hand a paused channel back
        channel.config().setAutoRead(true);
        pool.release(channel);
    }

    /**
     * Close the pool and release resources. Called by {@link WslLocal#stop()}.
     */
    public synchronized void shutdown() {
        if (mPool != null) {
            sLogger.info("Shutting down connection pool");
            mPool.close();
            mPool = null;
        }
    }
}
