package com.rex.proxy.websocket;

import com.google.gson.Gson;
import com.rex.proxy.WslLocal;
import com.rex.proxy.WslServer;
import com.rex.proxy.utils.EchoServer;
import com.rex.proxy.websocket.control.ControlMessage;
import com.rex.proxy.websocket.control.WsProxyControlCodec;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.SimpleUserEventChannelHandler;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.util.concurrent.Future;
import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okio.ByteString;
import org.jetbrains.annotations.NotNull;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Supplier;

import static org.junit.Assert.*;

/**
 * Integration test of the local proxy using the global WebSocket connection pool
 */
public class ConnectionPoolIntegrationTest {

    private WebSocketChannelPoolManager poolManager;

    @Before
    public void setUp() {
        poolManager = WebSocketChannelPoolManager.getInstance();
        poolManager.shutdown();
    }

    @After
    public void tearDown() {
        poolManager.shutdown();
    }

    @Test
    public void testConnectWithPayloadInOneWrite() throws Exception {
        EchoServer echoServer = new EchoServer().start();
        WslServer server = new WslServer()
                .config(new WslServer.Configuration("127.0.0.1", 0))
                .start();

        WslLocal.Configuration config = new WslLocal.Configuration();
        config.bindAddress = "127.0.0.1";
        config.bindPort = 0;
        config.proxyUri = new URI("ws://127.0.0.1:" + server.port() + "/");
        WslLocal local = new WslLocal().config(config).start();

        try {
            // The client sends the CONNECT command and the target payload in one write, so the
            // payload arrives before the tunnel is ready and must not be dropped
            socksEchoPipelined(local.port(), "127.0.0.1", echoServer.port(), "pipelined-payload");
        } finally {
            local.stop();
            server.stop();
            echoServer.stop();
        }
    }

    @Test
    public void testReuseAcrossClientConnections() throws Exception {
        EchoServer echoServer = new EchoServer().start();
        WslServer server = new WslServer()
                .config(new WslServer.Configuration("127.0.0.1", 0))
                .start();

        WslLocal.Configuration config = new WslLocal.Configuration();
        config.bindAddress = "127.0.0.1";
        config.bindPort = 0;
        config.proxyUri = new URI("ws://127.0.0.1:" + server.port() + "/");
        // Keep a single pooled connection so a request can only proceed when the tunnel is reusable
        config.poolMaxConnections = 1;
        WslLocal local = new WslLocal().config(config).start();

        try {
            Channel pooled = poolManager.acquire().get(10, TimeUnit.SECONDS);
            poolManager.release(pooled);

            // A failed target must not throw away the pooled connection
            socksExpectFailure(local.port(), "127.0.0.1", closedPort());
            assertTrue("Failed target must keep the pooled WebSocket open", pooled.isActive());

            socksEcho(local.port(), "127.0.0.1", echoServer.port(), "first-request");
            socksEcho(local.port(), "127.0.0.1", echoServer.port(), "second-request");
        } finally {
            local.stop();
            server.stop();
            echoServer.stop();
        }
    }

    @Test
    public void testFailureReturnsConnectionToPool() throws Exception {
        MockWebServer server = new MockWebServer();
        server.start();
        WebSocketListener failureListener = new WebSocketListener() {
            @Override
            public void onOpen(@NotNull WebSocket webSocket, @NotNull Response response) {
            }

            @Override
            public void onMessage(@NotNull WebSocket webSocket, @NotNull String text) {
                webSocket.send("{\"type\":\"response\",\"action\":\"failure\"}");
            }
        };
        server.enqueue(new MockResponse()
                .withWebSocketUpgrade(failureListener)
                .setHeader("Sec-WebSocket-Protocol", WsProxyProtocol.SUB_PROTOCOL));

        WslLocal.Configuration config = new WslLocal.Configuration();
        config.bindAddress = "127.0.0.1";
        config.bindPort = 0;
        config.proxyUri = new URI("ws://127.0.0.1:" + server.getPort() + "/");
        config.poolMaxConnections = 1;
        WslLocal local = new WslLocal().config(config).start();

        try {
            Channel pooled = poolManager.acquire().get(10, TimeUnit.SECONDS);
            poolManager.release(pooled);

            EmbeddedChannel localChannel = new EmbeddedChannel(new ChannelInboundHandlerAdapter());
            AtomicInteger failedCount = new AtomicInteger();
            CountDownLatch failed = new CountDownLatch(1);
            PooledWebSocketConnector.connect("127.0.0.1", 1, localChannel.pipeline().firstContext(),
                    failureFactory(failedCount, failed));

            assertTrue("Local must be told about the failure", failed.await(10, TimeUnit.SECONDS));

            // The same pooled connection must come back instead of a new one
            Channel again = poolManager.acquire().get(10, TimeUnit.SECONDS);
            assertSame("Failed tunnel must return the same pooled connection", pooled, again);
            assertTrue("Returned connection must stay active", again.isActive());
            assertNull("Tunnel handlers must be removed", again.pipeline().get(WsClientHandler.class));
            assertNull("Tunnel relay must be removed", again.pipeline().get(WritabilityRelayHandler.class));
            assertTrue("The control codec must be the last handler",
                    again.pipeline().lastContext().handler() instanceof WsProxyControlCodec);
            assertEquals("Failure must be reported once", 1, failedCount.get());
            poolManager.release(again);
            localChannel.close();
        } finally {
            local.stop();
            server.close();
        }
    }

    @Test
    public void testDuplicateFailureFinishesOnce() throws Exception {
        MockWebServer server = new MockWebServer();
        server.start();
        WebSocketListener duplicateFailureListener = new WebSocketListener() {
            @Override
            public void onOpen(@NotNull WebSocket webSocket, @NotNull Response response) {
            }

            @Override
            public void onMessage(@NotNull WebSocket webSocket, @NotNull String text) {
                // A duplicate failure must not release the same connection twice
                webSocket.send("{\"type\":\"response\",\"action\":\"failure\"}");
                webSocket.send("{\"type\":\"response\",\"action\":\"failure\"}");
            }
        };
        server.enqueue(new MockResponse()
                .withWebSocketUpgrade(duplicateFailureListener)
                .setHeader("Sec-WebSocket-Protocol", WsProxyProtocol.SUB_PROTOCOL));

        WslLocal.Configuration config = new WslLocal.Configuration();
        config.bindAddress = "127.0.0.1";
        config.bindPort = 0;
        config.proxyUri = new URI("ws://127.0.0.1:" + server.getPort() + "/");
        config.poolMaxConnections = 1;
        WslLocal local = new WslLocal().config(config).start();

        try {
            Channel pooled = poolManager.acquire().get(10, TimeUnit.SECONDS);
            poolManager.release(pooled);

            EmbeddedChannel localChannel = new EmbeddedChannel(new ChannelInboundHandlerAdapter());
            AtomicInteger failedCount = new AtomicInteger();
            CountDownLatch failed = new CountDownLatch(1);
            PooledWebSocketConnector.connect("127.0.0.1", 1, localChannel.pipeline().firstContext(),
                    failureFactory(failedCount, failed));

            // Acquiring again synchronizes with the release of the failed tunnel
            Channel again = poolManager.acquire().get(10, TimeUnit.SECONDS);
            assertSame("Duplicate failure must release the connection exactly once", pooled, again);
            assertEquals("Duplicate failure must be reported once", 1, failedCount.get());
            poolManager.release(again);
            localChannel.close();
        } finally {
            local.stop();
            server.close();
        }
    }

    private Supplier<SimpleUserEventChannelHandler<WslLocal.RemoteStateEvent>> failureFactory(
            final AtomicInteger failedCount, final CountDownLatch failed) {
        return () -> new SimpleUserEventChannelHandler<WslLocal.RemoteStateEvent>() {
            @Override
            protected void eventReceived(ChannelHandlerContext ctx, WslLocal.RemoteStateEvent evt) {
                if (evt == WslLocal.RemoteStateEvent.REMOTE_FAILED) {
                    failedCount.incrementAndGet();
                    failed.countDown();
                }
            }
        };
    }

    private int closedPort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    @Test
    public void testTargetClosedPropagatesEofAndKeepsPooledConnection() throws Exception {
        EchoServer echoServer = new EchoServer().start();
        ServerSocket closeServer = new ServerSocket(0);
        final CountDownLatch served = new CountDownLatch(1);
        Thread acceptor = new Thread(() -> {
            try (Socket socket = closeServer.accept()) {
                socket.getOutputStream().write("bye".getBytes(StandardCharsets.UTF_8));
                socket.getOutputStream().flush();
                served.countDown();
            } catch (IOException ignored) {
                // Closed by the test
            }
        });
        acceptor.setDaemon(true);
        acceptor.start();

        WslServer server = new WslServer()
                .config(new WslServer.Configuration("127.0.0.1", 0))
                .start();
        WslLocal.Configuration config = new WslLocal.Configuration();
        config.bindAddress = "127.0.0.1";
        config.bindPort = 0;
        config.proxyUri = new URI("ws://127.0.0.1:" + server.port() + "/");
        WslLocal local = new WslLocal().config(config).start();

        try {
            // Prepare one known pooled connection so the first tunnel must reuse it
            Channel pooled = poolManager.acquire().get(10, TimeUnit.SECONDS);
            poolManager.release(pooled);
            awaitRelease(pooled);

            // Target writes then closes, the SOCKS client must receive the data and EOF
            assertEquals("bye", socksReadUntilEof(local.port(), "127.0.0.1", closeServer.getLocalPort()));
            assertTrue("Target should have been served", served.await(5, TimeUnit.SECONDS));

            // A target close must not close the WebSocket, it goes back to the pool
            assertFalse("Target close must not close the pooled WebSocket",
                    pooled.closeFuture().await(1, TimeUnit.SECONDS));

            // The same local proxy keeps serving through the pooled connection
            socksEcho(local.port(), "127.0.0.1", echoServer.port(), "after-closed-event");
        } finally {
            local.stop();
            server.stop();
            echoServer.stop();
            closeServer.close();
        }
    }

    @Test
    public void testLocalOwnsPoolLifecycle() throws Exception {
        WslServer server = new WslServer()
                .config(new WslServer.Configuration("127.0.0.1", 0))
                .start();

        WslLocal.Configuration config = new WslLocal.Configuration();
        config.bindAddress = "127.0.0.1";
        config.bindPort = 0;
        config.proxyUri = new URI("ws://127.0.0.1:" + server.port() + "/");
        WslLocal local = new WslLocal().config(config).start();

        try {
            Channel channel = poolManager.acquire().get(10, TimeUnit.SECONDS);
            assertTrue(channel.isActive());
            poolManager.release(channel);

            local.stop();
            Future<Channel> afterStop = poolManager.acquire();
            assertTrue(afterStop.await(2, TimeUnit.SECONDS));
            assertFalse("Pool should be closed with the local proxy", afterStop.isSuccess());

            local.start();
            Channel restarted = poolManager.acquire().get(10, TimeUnit.SECONDS);
            assertTrue("Restart should create a working pool", restarted.isActive());
            poolManager.release(restarted);
        } finally {
            local.stop();
            server.stop();
        }
    }

    @Test
    public void testReusedConnectionRetriedAfterConnectTimeout() throws Exception {
        MockWebServer server = new MockWebServer();
        server.start();

        final CountDownLatch opens = new CountDownLatch(2);
        WebSocketListener silentListener = new WebSocketListener() {
            @Override
            public void onOpen(@NotNull WebSocket webSocket, @NotNull Response response) {
                opens.countDown();
            }
        };
        WebSocketListener successListener = new WebSocketListener() {
            @Override
            public void onOpen(@NotNull WebSocket webSocket, @NotNull Response response) {
                opens.countDown();
            }

            @Override
            public void onMessage(@NotNull WebSocket webSocket, @NotNull String text) {
                webSocket.send("{\"type\":\"response\",\"action\":\"success\"}");
            }
        };
        server.enqueue(new MockResponse()
                .withWebSocketUpgrade(silentListener)
                .setHeader("Sec-WebSocket-Protocol", WsProxyProtocol.SUB_PROTOCOL));
        server.enqueue(new MockResponse()
                .withWebSocketUpgrade(successListener)
                .setHeader("Sec-WebSocket-Protocol", WsProxyProtocol.SUB_PROTOCOL));

        WslLocal.Configuration config = new WslLocal.Configuration();
        config.bindAddress = "127.0.0.1";
        config.bindPort = 0;
        config.proxyUri = new URI("ws://127.0.0.1:" + server.getPort() + "/");
        WslLocal local = new WslLocal().config(config).start();

        try {
            // Make the pooled channel reused before the tunnel is built
            Channel pooled = poolManager.acquire().get(10, TimeUnit.SECONDS);
            poolManager.release(pooled);
            awaitRelease(pooled);

            EmbeddedChannel localChannel = new EmbeddedChannel(new ChannelInboundHandlerAdapter());
            final CountDownLatch ready = new CountDownLatch(1);
            Supplier<SimpleUserEventChannelHandler<WslLocal.RemoteStateEvent>> factory =
                    () -> new SimpleUserEventChannelHandler<WslLocal.RemoteStateEvent>() {
                        @Override
                        protected void eventReceived(ChannelHandlerContext ctx, WslLocal.RemoteStateEvent evt) {
                            if (evt == WslLocal.RemoteStateEvent.REMOTE_READY) {
                                ready.countDown();
                            }
                        }
                    };
            PooledWebSocketConnector.connect("127.0.0.1", 1, localChannel.pipeline().firstContext(), factory);

            assertTrue("The retried tunnel should establish", ready.await(20, TimeUnit.SECONDS));
            assertTrue("A timed out reused connection should be retried once", opens.await(15, TimeUnit.SECONDS));
            localChannel.close();
        } finally {
            local.stop();
            server.close();
        }
    }

    @Test
    public void testLocalCloseStopsForwardingBeforeDisconnect() throws Exception {
        MockWebServer server = new MockWebServer();
        server.start();

        final Gson gson = new Gson();
        final List<String> events = Collections.synchronizedList(new ArrayList<>());
        final CountDownLatch disconnected = new CountDownLatch(1);
        WebSocketListener listener = new WebSocketListener() {
            @Override
            public void onOpen(@NotNull WebSocket webSocket, @NotNull Response response) {
            }

            @Override
            public void onMessage(@NotNull WebSocket webSocket, @NotNull String text) {
                ControlMessage msg = gson.fromJson(text, ControlMessage.class);
                if ("request".equals(msg.type) && "connect".equals(msg.action)) {
                    events.add("connect");
                    webSocket.send("{\"type\":\"response\",\"action\":\"success\",\"generation\":1}");
                } else if ("request".equals(msg.type) && "disconnect".equals(msg.action)) {
                    events.add("disconnect");
                    disconnected.countDown();
                }
            }

            @Override
            public void onMessage(@NotNull WebSocket webSocket, @NotNull ByteString bytes) {
                events.add("data:" + bytes.utf8());
            }
        };
        server.enqueue(new MockResponse()
                .withWebSocketUpgrade(listener)
                .setHeader("Sec-WebSocket-Protocol", WsProxyProtocol.SUB_PROTOCOL));

        WslLocal.Configuration config = new WslLocal.Configuration();
        config.bindAddress = "127.0.0.1";
        config.bindPort = 0;
        config.proxyUri = new URI("ws://127.0.0.1:" + server.getPort() + "/");
        config.poolMaxConnections = 1;
        WslLocal local = new WslLocal().config(config).start();

        try {
            Channel pooled = poolManager.acquire().get(10, TimeUnit.SECONDS);
            poolManager.release(pooled);

            EmbeddedChannel localChannel = new EmbeddedChannel(new ChannelInboundHandlerAdapter());
            final CountDownLatch ready = new CountDownLatch(1);
            Supplier<SimpleUserEventChannelHandler<WslLocal.RemoteStateEvent>> factory =
                    () -> new SimpleUserEventChannelHandler<WslLocal.RemoteStateEvent>() {
                        @Override
                        protected void eventReceived(ChannelHandlerContext ctx, WslLocal.RemoteStateEvent evt) {
                            if (evt == WslLocal.RemoteStateEvent.REMOTE_READY) {
                                ready.countDown();
                            }
                        }
                    };
            PooledWebSocketConnector.connect("127.0.0.1", 1, localChannel.pipeline().firstContext(), factory);
            assertTrue("Tunnel should establish on the pooled connection", ready.await(10, TimeUnit.SECONDS));
            assertNotNull("The local pipeline must forward data", localChannel.pipeline().get(WsProxyRawToWs.class));

            localChannel.writeInbound(Unpooled.copiedBuffer("tail", StandardCharsets.UTF_8));
            localChannel.close();

            assertTrue("disconnect must follow the local close", disconnected.await(5, TimeUnit.SECONDS));
            assertNull("RawToWs must be removed on local close",
                    localChannel.pipeline().get(WsProxyRawToWs.class));
            assertEquals("Data must be forwarded before disconnect",
                    Arrays.asList("connect", "data:tail", "disconnect"), new ArrayList<>(events));
        } finally {
            local.stop();
            server.close();
        }
    }

    @Test
    public void testTargetResidualDataDoesNotReachNextTunnel() throws Exception {
        // Target A writes its final payload and closes, the client releases the tunnel,
        // then a new tunnel B is built on the same pooled WebSocket
        final ServerSocket targetA = new ServerSocket(0);
        Thread acceptor = new Thread(() -> {
            try (Socket socket = targetA.accept()) {
                socket.getOutputStream().write("A-MARK".getBytes(StandardCharsets.UTF_8));
                socket.getOutputStream().flush();
            } catch (IOException ignored) {
                // Closed by the test
            }
        });
        acceptor.setDaemon(true);
        acceptor.start();

        EchoServer echoServerB = new EchoServer().start();
        WslServer server = new WslServer()
                .config(new WslServer.Configuration("127.0.0.1", 0))
                .start();
        WslLocal.Configuration config = new WslLocal.Configuration();
        config.bindAddress = "127.0.0.1";
        config.bindPort = 0;
        config.proxyUri = new URI("ws://127.0.0.1:" + server.port() + "/");
        config.poolMaxConnections = 1;
        WslLocal local = new WslLocal().config(config).start();

        try {
            Channel pooled = poolManager.acquire().get(10, TimeUnit.SECONDS);
            poolManager.release(pooled);

            assertEquals("Residual data must reach its own tunnel",
                    "A-MARK", socksReadUntilEof(local.port(), "127.0.0.1", targetA.getLocalPort()));
            // Equal payload length, a leaked frame would be read instead of B-ONLY
            socksEcho(local.port(), "127.0.0.1", echoServerB.port(), "B-ONLY");
        } finally {
            local.stop();
            server.stop();
            echoServerB.stop();
            targetA.close();
        }
    }

    @Test
    public void testLocalResidualDataDoesNotReachNextTarget() throws Exception {
        RecordingTracker trackerA = new RecordingTracker();
        EchoServer echoServerA = new EchoServer().setChildListener(trackerA).start();
        RecordingTracker trackerB = new RecordingTracker();
        EchoServer echoServerB = new EchoServer().setChildListener(trackerB).start();
        WslServer server = new WslServer()
                .config(new WslServer.Configuration("127.0.0.1", 0))
                .start();
        WslLocal.Configuration config = new WslLocal.Configuration();
        config.bindAddress = "127.0.0.1";
        config.bindPort = 0;
        config.proxyUri = new URI("ws://127.0.0.1:" + server.port() + "/");
        config.poolMaxConnections = 1;
        WslLocal local = new WslLocal().config(config).start();

        try {
            Channel pooled = poolManager.acquire().get(10, TimeUnit.SECONDS);
            poolManager.release(pooled);

            socksSendAndClose(local.port(), "127.0.0.1", echoServerA.port(), "A-TAIL");
            assertTrue("Target A must receive the data before the local close",
                    trackerA.awaitData("A-TAIL", 5000));

            socksEcho(local.port(), "127.0.0.1", echoServerB.port(), "B-ONLY");
            assertFalse("Residual data of A must not reach target B",
                    trackerB.received().contains("A-TAIL"));
            assertTrue("Target B must receive its own data", trackerB.received().contains("B-ONLY"));
        } finally {
            local.stop();
            server.stop();
            echoServerA.stop();
            echoServerB.stop();
        }
    }

    @Test
    public void testBackpressureRecoversAfterSlowConsumer() throws Exception {
        final byte[] payload = new byte[2 * 1024 * 1024];
        for (int i = 0; i < payload.length; i++) {
            payload[i] = (byte) (i % 251);
        }

        ServerSocket payloadServer = new ServerSocket(0);
        Thread writer = new Thread(() -> {
            try (Socket socket = payloadServer.accept()) {
                socket.getOutputStream().write(payload);
                socket.getOutputStream().flush();
            } catch (IOException ignored) {
                // Closed by the test
            }
        });
        writer.setDaemon(true);
        writer.start();

        WslServer server = new WslServer()
                .config(new WslServer.Configuration("127.0.0.1", 0))
                .start();
        WslLocal.Configuration config = new WslLocal.Configuration();
        config.bindAddress = "127.0.0.1";
        config.bindPort = 0;
        config.proxyUri = new URI("ws://127.0.0.1:" + server.port() + "/");
        config.poolMaxConnections = 1;
        WslLocal local = new WslLocal().config(config).start();

        try {
            Socket client = new Socket();
            // A tiny receive buffer makes the consumer fall behind quickly
            client.setReceiveBufferSize(4096);
            client.connect(new InetSocketAddress("127.0.0.1", local.port()), 3000);
            client.setSoTimeout(30000);
            try {
                socksHandshake(client, "127.0.0.1", payloadServer.getLocalPort());

                // Stop consuming and give the tunnel a bounded window to fill the pipe.
                // There is no observable event for "backpressure applied", so this is a deliberate wait.
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1500));

                DataInputStream in = new DataInputStream(client.getInputStream());
                byte[] received = new byte[payload.length];
                in.readFully(received);
                assertArrayEquals("All bytes must arrive after the slow consumer resumes", payload, received);
            } finally {
                client.close();
            }
        } finally {
            local.stop();
            server.stop();
            payloadServer.close();
        }
    }

    private void socksHandshake(Socket client, String host, int targetPort) throws Exception {
        DataOutputStream out = new DataOutputStream(client.getOutputStream());
        DataInputStream in = new DataInputStream(client.getInputStream());

        out.write(new byte[] { 0x05, 0x01, 0x00 });
        assertEquals(0x05, in.readUnsignedByte());
        assertEquals(0x00, in.readUnsignedByte());

        out.writeByte(0x05);
        out.writeByte(0x01);
        out.writeByte(0x00);
        out.writeByte(0x01);
        out.write(InetAddress.getByName(host).getAddress());
        out.writeShort(targetPort);

        byte[] response = new byte[10];
        in.readFully(response);
        assertEquals(0x00, response[1]);
    }

    private void socksSendAndClose(int proxyPort, String host, int targetPort, String payload) throws Exception {
        Socket client = new Socket();
        try {
            client.connect(new InetSocketAddress("127.0.0.1", proxyPort), 3000);
            client.setSoTimeout(5000);
            DataOutputStream out = new DataOutputStream(client.getOutputStream());
            DataInputStream in = new DataInputStream(client.getInputStream());

            out.write(new byte[] { 0x05, 0x01, 0x00 });
            assertEquals(0x05, in.readUnsignedByte());
            assertEquals(0x00, in.readUnsignedByte());

            out.writeByte(0x05);
            out.writeByte(0x01);
            out.writeByte(0x00);
            out.writeByte(0x01);
            out.write(InetAddress.getByName(host).getAddress());
            out.writeShort(targetPort);

            byte[] response = new byte[10];
            in.readFully(response);
            assertEquals(0x00, response[1]);

            out.write(payload.getBytes(StandardCharsets.UTF_8));
            out.flush();
        } finally {
            client.close();
        }
    }

    /**
     * Records the bytes received by each target connection
     */
    private static final class RecordingTracker implements EchoServer.ChildListener {
        private final StringBuilder received = new StringBuilder();

        @Override
        public void onOpen(Channel ch) {
        }

        @Override
        public void onRead(Channel ch, Object msg) {
            if (msg instanceof io.netty.buffer.ByteBuf) {
                io.netty.buffer.ByteBuf data = (io.netty.buffer.ByteBuf) msg;
                synchronized (received) {
                    received.append(data.toString(StandardCharsets.UTF_8));
                }
            }
        }

        @Override
        public void onWrite(Channel ch, Object msg) {
        }

        @Override
        public void onClosed(Channel ch) {
        }

        String received() {
            synchronized (received) {
                return received.toString();
            }
        }

        boolean awaitData(String payload, long millis) throws InterruptedException {
            long deadline = System.currentTimeMillis() + millis;
            while (System.currentTimeMillis() < deadline) {
                if (received().contains(payload)) {
                    return true;
                }
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(10));
            }
            return received().contains(payload);
        }
    }

    /**
     * Wait until the asynchronous release task has run on the channel event loop.
     */
    private void awaitRelease(Channel channel) throws Exception {
        channel.eventLoop().submit(() -> {
        }).sync();
    }

    private void socksExpectFailure(int proxyPort, String host, int targetPort) throws Exception {
        Socket client = new Socket();
        try {
            client.connect(new InetSocketAddress("127.0.0.1", proxyPort), 3000);
            client.setSoTimeout(5000);
            DataOutputStream out = new DataOutputStream(client.getOutputStream());
            DataInputStream in = new DataInputStream(client.getInputStream());

            out.write(new byte[] { 0x05, 0x01, 0x00 });
            assertEquals(0x05, in.readUnsignedByte());
            assertEquals(0x00, in.readUnsignedByte());

            out.writeByte(0x05);
            out.writeByte(0x01);
            out.writeByte(0x00);
            out.writeByte(0x01);
            out.write(InetAddress.getByName(host).getAddress());
            out.writeShort(targetPort);

            byte[] response = new byte[10];
            in.readFully(response);
            assertEquals("SOCKS must report FAILURE for an unreachable target", 0x01, response[1]);
        } finally {
            client.close();
        }
    }

    private void socksEcho(int proxyPort, String host, int targetPort, String payload) throws Exception {
        Socket client = new Socket();
        try {
            client.connect(new InetSocketAddress("127.0.0.1", proxyPort), 3000);
            client.setSoTimeout(5000);
            DataOutputStream out = new DataOutputStream(client.getOutputStream());
            DataInputStream in = new DataInputStream(client.getInputStream());

            out.write(new byte[] { 0x05, 0x01, 0x00 });
            assertEquals(0x05, in.readUnsignedByte());
            assertEquals(0x00, in.readUnsignedByte());

            out.writeByte(0x05);
            out.writeByte(0x01);
            out.writeByte(0x00);
            out.writeByte(0x01);
            out.write(InetAddress.getByName(host).getAddress());
            out.writeShort(targetPort);

            byte[] response = new byte[10];
            in.readFully(response);
            assertEquals(0x00, response[1]);

            byte[] data = payload.getBytes(StandardCharsets.UTF_8);
            out.write(data);
            byte[] echo = new byte[data.length];
            in.readFully(echo);
            assertArrayEquals(data, echo);
        } finally {
            client.close();
        }
    }

    private void socksEchoPipelined(int proxyPort, String host, int targetPort, String payload) throws Exception {
        Socket client = new Socket();
        try {
            client.connect(new InetSocketAddress("127.0.0.1", proxyPort), 3000);
            client.setSoTimeout(5000);
            DataOutputStream out = new DataOutputStream(client.getOutputStream());
            DataInputStream in = new DataInputStream(client.getInputStream());

            out.write(new byte[] { 0x05, 0x01, 0x00 });
            assertEquals(0x05, in.readUnsignedByte());
            assertEquals(0x00, in.readUnsignedByte());

            byte[] data = payload.getBytes(StandardCharsets.UTF_8);
            ByteArrayOutputStream request = new ByteArrayOutputStream();
            request.write(0x05); // VER
            request.write(0x01); // CONNECT
            request.write(0x00); // RSV
            request.write(0x01); // IPv4
            request.write(InetAddress.getByName(host).getAddress());
            request.write((targetPort >> 8) & 0xff);
            request.write(targetPort & 0xff);
            request.write(data); // Payload in the same write as the command
            out.write(request.toByteArray());
            out.flush();

            byte[] response = new byte[10];
            in.readFully(response);
            assertEquals(0x00, response[1]);

            byte[] echo = new byte[data.length];
            in.readFully(echo);
            assertArrayEquals("Payload sent before SUCCESS must reach the target", data, echo);
        } finally {
            client.close();
        }
    }

    private String socksReadUntilEof(int proxyPort, String host, int targetPort) throws Exception {
        Socket client = new Socket();
        try {
            client.connect(new InetSocketAddress("127.0.0.1", proxyPort), 3000);
            client.setSoTimeout(5000);
            DataOutputStream out = new DataOutputStream(client.getOutputStream());
            DataInputStream in = new DataInputStream(client.getInputStream());

            out.write(new byte[] { 0x05, 0x01, 0x00 });
            assertEquals(0x05, in.readUnsignedByte());
            assertEquals(0x00, in.readUnsignedByte());

            out.writeByte(0x05);
            out.writeByte(0x01);
            out.writeByte(0x00);
            out.writeByte(0x01);
            out.write(InetAddress.getByName(host).getAddress());
            out.writeShort(targetPort);

            byte[] response = new byte[10];
            in.readFully(response);
            assertEquals(0x00, response[1]);

            ByteArrayOutputStream received = new ByteArrayOutputStream();
            byte[] buffer = new byte[64];
            int read;
            while ((read = in.read(buffer)) != -1) {
                received.write(buffer, 0, read);
            }
            return new String(received.toByteArray(), StandardCharsets.UTF_8);
        } finally {
            client.close();
        }
    }
}
