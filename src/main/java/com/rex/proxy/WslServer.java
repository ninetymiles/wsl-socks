package com.rex.proxy;

import com.rex.proxy.websocket.WsServerInitializer;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelOption;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.group.ChannelGroup;
import io.netty.channel.group.ChannelGroupFuture;
import io.netty.channel.group.DefaultChannelGroup;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.ssl.SslContext;
import io.netty.handler.ssl.SslContextBuilder;
import io.netty.handler.ssl.util.SelfSignedCertificate;
import io.netty.util.concurrent.EventExecutor;
import io.netty.util.concurrent.Future;
import io.netty.util.concurrent.GlobalEventExecutor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.net.ssl.SSLException;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.security.cert.Certificate;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * WebSocket proxy server
 */
public class WslServer {

    private static final Logger sLogger = LoggerFactory.getLogger(WslServer.class);

    private EventLoopGroup mBossGroup;
    private EventLoopGroup mWorkerGroup; // Default use Runtime.getRuntime().availableProcessors() * 2
    private ChannelGroup mChildGroup;

    private ChannelFuture mChannelFuture;
    // Kept so the temporary files of a self signed certificate are removed on stop
    private SelfSignedCertificate mSelfSignedCertificate;
    private final AtomicBoolean mRunning = new AtomicBoolean();

    public static class Configuration {
        public String bindAddress;
        public Integer bindPort;
        public Boolean ssl;
        public String sslCert;
        public String sslKey; // In PKCS8 format
        public String sslKeyPassword; // Leave it null if key not encrypted
        public String proxyUid; // Leave it null if you do not need auth
        public String proxyPath; // Leave it null if accept all http path upgrading
        public Integer serverIdleSeconds = 3600; // Close an idle WebSocket after this, 0 disables
        public Configuration() {
        }
        public Configuration(int port) {
            bindPort = port;
        }
        public Configuration(String addr, int port) {
            this(port);
            bindAddress = addr;
        }
        public Configuration(String addr, int port, String cert, String key) {
            this(addr, port);
            ssl = true;
            sslCert = cert;
            sslKey = key;
        }
        public Configuration(String addr, int port, String cert, String key, String keyPassword) {
            this(addr, port, cert, key);
            sslKeyPassword = keyPassword;
        }
        @Override
        public String toString() {
            StringBuilder builder = new StringBuilder();
            builder.append("<@");
            builder.append(Integer.toHexString(hashCode()));
            builder.append(" bindAddress:").append(bindAddress);
            builder.append(" bindPort:").append(bindPort);
            builder.append(" ssl:").append(ssl);
            builder.append(" sslCert:").append(sslCert);
            builder.append(" sslKey:").append(sslKey);
            builder.append(" proxyPath:").append(proxyPath);
            builder.append(">");
            return builder.toString();
        }
    }
    private final Configuration mConfig = new Configuration("0.0.0.0", 9777);

    /**
     * Construct the server
     */
    public WslServer() {
        sLogger.trace("<init>");
    }

    synchronized public WslServer config(Configuration conf) {
        if (conf.bindAddress != null) mConfig.bindAddress = conf.bindAddress;
        if (conf.bindPort != null) mConfig.bindPort = conf.bindPort;
        if (conf.ssl != null) mConfig.ssl = conf.ssl;
        if (conf.sslCert != null) mConfig.sslCert = conf.sslCert;
        if (conf.sslKey != null) mConfig.sslKey = conf.sslKey;
        if (conf.sslKeyPassword != null) mConfig.sslKeyPassword = conf.sslKeyPassword;
        if (conf.proxyUid != null) mConfig.proxyUid = conf.proxyUid;
        if (conf.proxyPath != null) mConfig.proxyPath = conf.proxyPath;
        if (conf.serverIdleSeconds != null) mConfig.serverIdleSeconds = conf.serverIdleSeconds;
        return this;
    }

    /**
     * Start the proxy server
     */
    synchronized public WslServer start() {
        if (mChannelFuture != null) {
            sLogger.warn("already started");
            return this;
        }

        // The client recycles an idle pooled tunnel after 900 seconds by default.
        // A shorter server timeout would close a tunnel the client still considers reusable.
        if (mConfig.serverIdleSeconds != 0 && mConfig.serverIdleSeconds <= 900) {
            sLogger.warn("serverIdleSeconds={} should be greater than the client pool idle 900s", mConfig.serverIdleSeconds);
        }

        SslContext sslContext = null; // Make sure always update it
        if (Boolean.TRUE.equals(mConfig.ssl)) {
            if (mConfig.sslCert != null && mConfig.sslKey != null) {
                try (FileInputStream is = new FileInputStream(mConfig.sslCert)) {
                    Certificate cert = CertificateFactory.getInstance("X.509").generateCertificate(is);
                    sLogger.info("Cert s:{}", ((X509Certificate) cert).getSubjectX500Principal().getName());
                    sLogger.info("     i:{}", ((X509Certificate) cert).getIssuerX500Principal().getName());
                } catch (IOException | CertificateException e) {
                    throw new IllegalStateException("Failed to load certificate", e);
                }

                SslContextBuilder sslCtxBuilder = (mConfig.sslKeyPassword != null) ?
                        SslContextBuilder.forServer(new File(mConfig.sslCert), new File(mConfig.sslKey), mConfig.sslKeyPassword) :
                        SslContextBuilder.forServer(new File(mConfig.sslCert), new File(mConfig.sslKey));
                try {
                    sslContext = sslCtxBuilder.build();
                } catch (SSLException ex) {
                    throw new IllegalStateException("Failed to init ssl", ex);
                }
            } else {
                try {
                    SelfSignedCertificate ssc = new SelfSignedCertificate();
                    mSelfSignedCertificate = ssc;
                    sLogger.info("Cert s:{}", ssc.cert().getSubjectX500Principal().getName());
                    sLogger.info("     i:{}", ssc.cert().getIssuerX500Principal().getName());
                    sslContext = SslContextBuilder.forServer(ssc.key(), ssc.cert()).build();
                } catch (CertificateException | SSLException ex) {
                    throw new IllegalStateException("Failed to init ssl", ex);
                }
            }
        }

        SocketAddress address = new InetSocketAddress(mConfig.bindAddress, mConfig.bindPort);
        sLogger.trace("start address=<{}>", address);

        // Recreate the event loops and the child registry on every start, a stop
        // shuts the previous ones down and clears the fields.
        try {
            ensureGroups();
            mChildGroup = new DefaultChannelGroup("wsl-server", GlobalEventExecutor.INSTANCE);

            mChannelFuture = new ServerBootstrap()
                    .group(mBossGroup, mWorkerGroup)
                    .channel(NioServerSocketChannel.class)
                    .option(ChannelOption.SO_REUSEADDR, true)
                    .childHandler(new WsServerInitializer(mWorkerGroup, mConfig, sslContext, mChildGroup))
                    .childOption(ChannelOption.SO_KEEPALIVE, true)
                    .bind(address)
                    .syncUninterruptibly();
        } catch (Throwable ex) {
            // A failed start must not leave the event loops behind, and a later start
            // must work because releaseResources clears every field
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

        SocketAddress sockAddr = mChannelFuture.channel().localAddress();
        if (mConfig.proxyUid == null && !isLoopback(sockAddr)) {
            sLogger.warn("Listening on {} without proxyUid - this proxy accepts unauthenticated clients", sockAddr);
        }
        sLogger.info("Listening on {}", sockAddr);
        mRunning.set(true);
        return this;
    }

    /**
     * Stop the proxy server
     */
    synchronized public WslServer stop() {
        sLogger.info("Stopping server");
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

        // Stop accepting first, then drop the accepted connections. Target channels
        // created for tunnels belong to the worker group and are released by its
        // shutdown below.
        if (listener != null) {
            closeAndAwait(listener.channel());
        }
        if (childChannels != null) {
            closeAndAwait(childChannels, worker);
        }
        shutdownGroup(boss);
        shutdownGroup(worker);

        if (mSelfSignedCertificate != null) {
            mSelfSignedCertificate.delete();
            mSelfSignedCertificate = null;
        }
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

    private static boolean isLoopback(SocketAddress address) {
        if (!(address instanceof InetSocketAddress)) {
            return false;
        }
        InetAddress addr = ((InetSocketAddress) address).getAddress();
        return addr != null && addr.isLoopbackAddress();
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
}
