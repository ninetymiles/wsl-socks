package com.rex.proxy;

import com.rex.proxy.http.HttpServerInitializer;
import com.rex.proxy.socks.SocksServerInitializer;
import com.rex.proxy.websocket.WebSocketChannelPoolManager;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.group.ChannelGroup;
import io.netty.channel.group.ChannelGroupFuture;
import io.netty.channel.group.DefaultChannelGroup;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.util.concurrent.EventExecutor;
import io.netty.util.concurrent.Future;
import io.netty.util.concurrent.GlobalEventExecutor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Socks server
 */
public class WslLocal {

    private static final Logger sLogger = LoggerFactory.getLogger(WslLocal.class);

    private EventLoopGroup mBossGroup;
    private EventLoopGroup mWorkerGroup; // Default use Runtime.getRuntime().availableProcessors() * 2
    private ChannelGroup mChildGroup;

    private ChannelFuture mChannelFuture;
    private final AtomicBoolean mRunning = new AtomicBoolean();

    // Used for vpn support, protect form loop route to tun interface
    public interface SocketCallback {
        void onConnect(Socket socket);
    }

    public static class Configuration {
        public String bindAddress;
        public Integer bindPort;
        public String bindProtocol;
        public String authUser;
        public String authPassword;
        public URI proxyUri;
        public String proxyUid;
        public Boolean proxyCertVerify; // Only works for WSS scheme
        public Integer poolMaxConnections = 256; // Maximum pooled WebSocket connections
        public Integer poolIdleSeconds = 900; // Recycle an idle pooled connection after this, 0 disables
        public SocketCallback callback;
        public Configuration() {
        }
        public Configuration(int port) {
            bindPort = port;
        }
        public Configuration(String addr, int port) {
            this(port);
            bindAddress = addr;
        }
        public Configuration(String addr, int port, URI uri, String uid) {
            this(addr, port);
            proxyUri = uri;
            proxyUid = uid;
            proxyCertVerify = Boolean.FALSE;
        }
        public Configuration(String addr, int port, String user, String password) {
            this(addr, port);
            authUser = user;
            authPassword = password;
        }
    }
    private final Configuration mConfig = new Configuration("0.0.0.0", 1080);

    /**
     * Construct the server
     */
    public WslLocal() {
        sLogger.trace("<init>");
    }

    synchronized public WslLocal config(Configuration conf) {
        if (conf.bindAddress != null) mConfig.bindAddress = conf.bindAddress;
        if (conf.bindPort != null) mConfig.bindPort = conf.bindPort;
        if (conf.bindProtocol != null) mConfig.bindProtocol = conf.bindProtocol;
        if (conf.authUser != null) mConfig.authUser = conf.authUser;
        if (conf.authPassword != null) mConfig.authPassword = conf.authPassword;
        if (conf.proxyUri != null) mConfig.proxyUri = conf.proxyUri;
        if (conf.proxyUid != null) mConfig.proxyUid = conf.proxyUid;
        if (conf.proxyCertVerify != null) mConfig.proxyCertVerify = conf.proxyCertVerify;
        if (conf.poolMaxConnections != null) mConfig.poolMaxConnections = conf.poolMaxConnections;
        if (conf.poolIdleSeconds != null) mConfig.poolIdleSeconds = conf.poolIdleSeconds;
        if (conf.callback != null) mConfig.callback = conf.callback;
        return this;
    }

    /**
     * Start the socks5 server
     */
    synchronized public WslLocal start() {
        if (mChannelFuture != null) {
            sLogger.warn("already started");
            return this;
        }

        // Credentials take effect as a pair, warn instead of silently running without authentication
        if ((mConfig.authUser == null) != (mConfig.authPassword == null)) {
            sLogger.warn("Only one of authUser and authPassword is configured, authentication is disabled");
        }

        if (mConfig.proxyUri != null) {
            String scheme = mConfig.proxyUri.getScheme() == null ? "ws" : mConfig.proxyUri.getScheme();
            final String host = mConfig.proxyUri.getHost() == null ? "127.0.0.1" : mConfig.proxyUri.getHost();
            final int port;
            if (mConfig.proxyUri.getPort() == -1) {
                if ("ws".equalsIgnoreCase(scheme)) {
                    port = 80;
                } else if ("wss".equalsIgnoreCase(scheme)) {
                    port = 443;
                } else {
                    port = -1;
                }
            } else {
                port = mConfig.proxyUri.getPort();
            }
            if (port == -1) {
                sLogger.error("Unknown port");
                return this;
            }
            if (!"ws".equalsIgnoreCase(scheme) && !"wss".equalsIgnoreCase(scheme)) {
                sLogger.error("Only WS(S) is supported.");
                return this;
            }
            sLogger.trace("scheme:{} host:{} port:{}", scheme, host, port);
        }

        // Recreate the event loops and the child registry on every start, a stop
        // shuts the previous ones down and clears the fields.
        try {
            ensureGroups();
            mChildGroup = new DefaultChannelGroup("wsl-local", GlobalEventExecutor.INSTANCE);

            if (mConfig.proxyUri != null) {
                // The pool is owned by the local proxy lifecycle and uses its worker group
                WebSocketChannelPoolManager.getInstance().init(mConfig, mWorkerGroup);
            }

            ChannelInitializer<SocketChannel> childHandler;
            if ("http".equalsIgnoreCase(mConfig.bindProtocol)) {
                sLogger.info("Bind HTTP proxy");
                childHandler = new HttpServerInitializer(mConfig, mChildGroup);
            } else {
                sLogger.info("Bind SOCKS proxy");
                childHandler = new SocksServerInitializer(mConfig, mChildGroup);
            }
            ServerBootstrap bootstrap = new ServerBootstrap()
                    .group(mBossGroup, mWorkerGroup)
                    .channel(NioServerSocketChannel.class)
                    .option(ChannelOption.SO_REUSEADDR, true)
                    //.handler(new LoggingHandler(LogLevel.INFO))
                    .childHandler(childHandler)
                    .childOption(ChannelOption.SO_KEEPALIVE, true);
            mChannelFuture = bootstrap
                    .bind(new InetSocketAddress(mConfig.bindAddress, mConfig.bindPort))
                    .syncUninterruptibly();
        } catch (Throwable ex) {
            // A failed start must not leave the event loops or the pool behind, and a
            // later start must work because releaseResources clears every field
            sLogger.error("Failed to start", ex);
            releaseResources();
            if (ex instanceof RuntimeException) {
                throw (RuntimeException) ex;
            }
            if (ex instanceof Error) {
                throw (Error) ex;
            }
            // Netty rethrows bind failures as checked exceptions from syncUninterruptibly
            throw new IllegalStateException("Failed to start", ex);
        }

        sLogger.info("Bind address:{}", mChannelFuture.channel().localAddress());
        mRunning.set(true);

        return this;
    }

    /**
     * Stop the socks5 server
     */
    synchronized public WslLocal stop() {
        sLogger.info("stop");
        if (!mRunning.compareAndSet(true, false)) {
            sLogger.warn("not started");
            return this;
        }
        releaseResources();
        return this;
    }

    /**
     * Release everything this instance owns. The fields are cleared first so a concurrent
     * or later start neither sees nor reuses a half closed resource.
     */
    private void releaseResources() {
        final ChannelFuture listener = mChannelFuture;
        final ChannelGroup childChannels = mChildGroup;
        final EventLoopGroup boss = mBossGroup;
        final EventLoopGroup worker = mWorkerGroup;
        mChannelFuture = null;
        mBossGroup = null;
        mWorkerGroup = null;

        // Stop accepting first, then drop the accepted and outbound connections.
        // Target and pooled WebSocket channels belong to the worker group and are
        // released by its shutdown below.
        if (listener != null) {
            closeAndAwait(listener.channel());
        }

        // The pool is a JVM-wide singleton, so stopping one local instance also
        // closes it for every local instance in this JVM (see design known gap G8).
        WebSocketChannelPoolManager.getInstance().shutdown();

        if (childChannels != null) {
            closeAndAwait(childChannels, worker);
        }
        shutdownGroup(boss);
        shutdownGroup(worker);
    }

    /**
     * Close a channel and wait for it, unless the caller already runs on its event loop.
     */
    private static void closeAndAwait(Channel channel) {
        ChannelFuture future = channel.close();
        if (!channel.eventLoop().inEventLoop()) {
            future.awaitUninterruptibly();
        }
    }

    /**
     * Close every channel of the group and wait for it, unless the caller runs on the
     * group event loops, where waiting would block the very loops that must run the closes.
     */
    private static void closeAndAwait(ChannelGroup channels, EventLoopGroup group) {
        ChannelGroupFuture future = channels.close();
        if (group == null || !inEventLoop(group)) {
            future.awaitUninterruptibly();
        }
    }

    private void ensureGroups() {
        if (mBossGroup == null) {
            mBossGroup = new NioEventLoopGroup(1);
        }
        if (mWorkerGroup == null) {
            mWorkerGroup = new NioEventLoopGroup();
        }
    }

    /**
     * Shut a group down without deadlocking when called from its own event loop.
     */
    private static void shutdownGroup(EventLoopGroup group) {
        if (group == null) {
            return;
        }
        Future<?> future = group.shutdownGracefully(0, 5, TimeUnit.SECONDS);
        if (!inEventLoop(group)) {
            future.awaitUninterruptibly();
        }
    }

    private static boolean inEventLoop(EventLoopGroup group) {
        for (EventExecutor executor : group) {
            if (executor.inEventLoop()) {
                return true;
            }
        }
        return false;
    }

    /**
     * Visible for tests: the accepted child channels of the running listener.
     */
    ChannelGroup childChannels() {
        return mChildGroup;
    }

    public int port() {
        try {
            return ((InetSocketAddress) mChannelFuture.channel().localAddress()).getPort();
        } catch (Exception ex) {
            sLogger.warn("Failed to get port");
        }
        return mConfig.bindPort;
    }

    public enum RemoteStateEvent {
        REMOTE_READY,
        REMOTE_FAILED
    }
}
