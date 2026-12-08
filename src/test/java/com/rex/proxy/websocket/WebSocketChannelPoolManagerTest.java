package com.rex.proxy.websocket;

import com.rex.proxy.WslLocal;
import com.rex.proxy.WslServer;
import com.rex.proxy.websocket.control.WsProxyControlCodec;
import io.netty.channel.Channel;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.util.concurrent.Future;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.net.URI;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

/**
 * Test the global WebSocket connection pool
 */
public class WebSocketChannelPoolManagerTest {

    private static final String SECRET = "test-secret";
    private static final long WAIT_SECONDS = 10;

    private WebSocketChannelPoolManager poolManager;
    private WslServer server;
    private NioEventLoopGroup group;
    private WslLocal.Configuration config;

    @Before
    public void setUp() throws Exception {
        poolManager = WebSocketChannelPoolManager.getInstance();

        server = new WslServer()
                .config(new WslServer.Configuration("127.0.0.1", 0))
                .start();

        group = new NioEventLoopGroup();

        config = new WslLocal.Configuration();
        config.proxyUri = new URI("ws://127.0.0.1:" + server.port() + "/");
        config.poolMaxConnections = 4;
        config.poolIdleSeconds = 900;

        poolManager.init(config, group);
    }

    @After
    public void tearDown() {
        poolManager.shutdown();
        if (server != null) {
            server.stop();
        }
        if (group != null) {
            group.shutdownGracefully();
        }
    }

    private Channel acquire() throws Exception {
        Future<Channel> future = poolManager.acquire();
        assertTrue("Acquire should complete", future.await(WAIT_SECONDS, TimeUnit.SECONDS));
        assertTrue("Acquire should succeed", future.isSuccess());
        return future.getNow();
    }

    private void initWithAuth(String clientSecret) throws Exception {
        server.stop();

        WslServer.Configuration serverConfig = new WslServer.Configuration("127.0.0.1", 0);
        serverConfig.proxyUid = SECRET;
        server = new WslServer().config(serverConfig).start();

        config = new WslLocal.Configuration();
        config.proxyUri = new URI("ws://127.0.0.1:" + server.port() + "/");
        config.poolMaxConnections = 4;
        config.poolIdleSeconds = 900;
        config.proxyUid = clientSecret;
        poolManager.init(config, group);
    }

    @Test
    public void testAcquireWithAuthReturnsReadyChannel() throws Exception {
        initWithAuth(SECRET);

        Channel channel = acquire();
        try {
            assertTrue("Acquired channel should be authorized and active", channel.isActive());
        } finally {
            channel.close();
        }
    }

    @Test
    public void testAcquireFailsWhenAuthRejected() throws Exception {
        initWithAuth("wrong-secret");

        Future<Channel> future = poolManager.acquire();
        assertTrue("Rejected acquire should complete", future.await(WAIT_SECONDS, TimeUnit.SECONDS));
        assertFalse("Rejected authorization must not return a channel", future.isSuccess());
    }

    @Test
    public void testAcquireReturnsHandshakenChannel() throws Exception {
        Channel channel = acquire();
        try {
            assertTrue("Channel should be active", channel.isActive());
            assertNotNull("Control codec should be installed after handshake",
                    channel.pipeline().get(WsProxyControlCodec.class));
        } finally {
            channel.close();
        }
    }

    @Test
    public void testReleaseAndAcquireReusesChannel() throws Exception {
        initWithAuth(SECRET);

        Channel first = acquire();
        poolManager.release(first);
        awaitRelease(first);

        Channel second = acquire();
        try {
            assertSame("Released authorized channel should be reused without re-authorizing", first, second);
        } finally {
            poolManager.release(second);
        }
    }

    @Test
    public void testIdleConnectionClosedAfterLease() throws Exception {
        config.poolIdleSeconds = 1;
        poolManager.init(config, group);

        Channel first = acquire();
        poolManager.release(first);

        assertTrue("Idle pooled connection should be closed after the lease",
                first.closeFuture().await(5, TimeUnit.SECONDS));
        assertFalse(first.isActive());

        Channel second = acquire();
        try {
            assertNotSame("Closed idle connection must be replaced", first, second);
            assertTrue(second.isActive());
        } finally {
            second.close();
        }
    }

    @Test
    public void testClosedAcquiredChannelFreesCapacity() throws Exception {
        config.poolMaxConnections = 1;
        poolManager.init(config, group);

        Channel first = acquire();
        first.close();
        assertTrue("Acquired channel should be closed", first.closeFuture().await(5, TimeUnit.SECONDS));

        // Capacity must be freed, otherwise this acquire times out
        Channel second = acquire();
        try {
            assertNotSame("Closed channel must not be reused", first, second);
            assertTrue(second.isActive());
        } finally {
            second.close();
        }
    }

    @Test
    public void testCapacityQueuesAcquire() throws Exception {
        config.poolMaxConnections = 1;
        poolManager.init(config, group);

        Channel first = acquire();
        Future<Channel> pending = poolManager.acquire();
        assertFalse("Second acquire should wait for capacity", pending.isDone());

        poolManager.release(first);
        assertTrue("Queued acquire should complete after release", pending.await(WAIT_SECONDS, TimeUnit.SECONDS));
        assertTrue(pending.isSuccess());
        pending.getNow().close();
    }

    @Test
    public void testReleaseRestoresAutoRead() throws Exception {
        Channel first = acquire();
        // Simulate a tunnel that paused reads because the destination was not writable
        first.config().setAutoRead(false);
        assertFalse("Precondition: reads are paused", first.config().isAutoRead());

        poolManager.release(first);
        awaitRelease(first);

        Channel second = acquire();
        try {
            assertSame("The paused channel should be reused after release", first, second);
            assertTrue("A released channel must never keep reads disabled", second.config().isAutoRead());
        } finally {
            poolManager.release(second);
        }
    }

    @Test
    public void testAcquireTimeoutFails() throws Exception {
        config.poolMaxConnections = 1;
        poolManager.init(config, group);

        Channel first = acquire();
        Future<Channel> pending = poolManager.acquire();

        assertTrue("Queued acquire should time out", pending.await(WAIT_SECONDS + 5, TimeUnit.SECONDS));
        assertFalse("Queued acquire should fail after timeout", pending.isSuccess());

        first.close();
    }

    @Test
    public void testReleaseRejectsChannelWithoutCodecBoundary() throws Exception {
        config.poolMaxConnections = 1;
        poolManager.init(config, group);

        Channel first = acquire();
        first.pipeline().remove(WsProxyControlCodec.class);
        poolManager.release(first);

        assertTrue("A channel without the control codec must be closed",
                first.closeFuture().await(5, TimeUnit.SECONDS));

        Channel second = acquire();
        try {
            assertNotSame("The closed channel must not be returned to the pool", first, second);
            assertTrue(second.isActive());
        } finally {
            second.close();
        }
    }

    @Test
    public void testAcquireBeforeIdleDeadlineKeepsChannel() throws Exception {
        config.poolIdleSeconds = 1;
        poolManager.init(config, group);

        Channel first = acquire();
        poolManager.release(first);
        awaitRelease(first);

        Channel again = acquire();
        try {
            assertSame("A channel acquired before the idle deadline must be reused", first, again);
            assertFalse("The idle lease must be cancelled by acquire",
                    again.closeFuture().await(1500, TimeUnit.MILLISECONDS));
            assertTrue(again.isActive());
        } finally {
            again.close();
        }
    }

    /**
     * Wait until the asynchronous release task has run on the channel event loop.
     */
    private void awaitRelease(Channel channel) throws Exception {
        channel.eventLoop().submit(() -> {
        }).sync();
    }
}
