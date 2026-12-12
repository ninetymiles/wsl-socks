package com.rex.proxy.websocket;

import com.rex.proxy.WslServer;
import com.rex.proxy.utils.EchoServer;
import com.rex.proxy.utils.RecordingWebSocketClient;
import com.rex.proxy.websocket.control.ControlMessage;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okio.ByteString;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import io.netty.channel.Channel;

import java.io.IOException;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

/**
 * Test server side target connection lifecycle over a reused WebSocket
 */
public class WsProxyControlHandlerTest {

    private final OkHttpClient mHttpClient = new OkHttpClient.Builder().build();
    private WslServer mServer;

    @Before
    public void setUp() {
        mServer = new WslServer()
                .config(new WslServer.Configuration("127.0.0.1", 0))
                .start();
    }

    @After
    public void tearDown() {
        if (mServer != null) {
            mServer.stop();
        }
    }

    @Test
    public void testTargetClosedWithWebSocket() throws Exception {
        ChildTracker tracker = new ChildTracker();
        EchoServer echoServer = new EchoServer().setChildListener(tracker).start();
        RecordingWebSocketClient client = connect();
        try {
            client.send(connectMessage("127.0.0.1", echoServer.port()));
            assertEquals("success", client.awaitResponse().action);
            assertTrue("Target should be connected", tracker.anyOpen.await(5, TimeUnit.SECONDS));

            client.close(1000, "done");
            assertTrue("Target should be closed with the WebSocket", tracker.awaitEmpty(5000));
        } finally {
            echoServer.stop();
        }
    }

    @Test
    public void testSecondConnectClosesPreviousTarget() throws Exception {
        ChildTracker tracker1 = new ChildTracker();
        EchoServer echoServer1 = new EchoServer().setChildListener(tracker1).start();
        ChildTracker tracker2 = new ChildTracker();
        EchoServer echoServer2 = new EchoServer().setChildListener(tracker2).start();
        RecordingWebSocketClient client = connect();
        try {
            client.send(connectMessage("127.0.0.1", echoServer1.port()));
            assertEquals("success", client.awaitResponse().action);
            assertTrue(tracker1.anyOpen.await(5, TimeUnit.SECONDS));

            client.send(connectMessage("127.0.0.1", echoServer2.port()));
            assertEquals("success", client.awaitResponse().action);
            assertTrue("Previous target should be closed", tracker1.awaitEmpty(5000));
            assertTrue(tracker2.anyOpen.await(5, TimeUnit.SECONDS));

            client.sendBinary(ByteString.encodeUtf8("ping"));
            assertEquals("ping", client.awaitBinary().utf8());
        } finally {
            echoServer1.stop();
            echoServer2.stop();
        }
    }

    @Test
    public void testDisconnectKeepsWebSocketReusable() throws Exception {
        ChildTracker tracker1 = new ChildTracker();
        EchoServer echoServer1 = new EchoServer().setChildListener(tracker1).start();
        ChildTracker tracker2 = new ChildTracker();
        EchoServer echoServer2 = new EchoServer().setChildListener(tracker2).start();
        RecordingWebSocketClient client = connect();
        try {
            client.send(connectMessage("127.0.0.1", echoServer1.port()));
            assertEquals("success", client.awaitResponse().action);
            assertTrue(tracker1.anyOpen.await(5, TimeUnit.SECONDS));

            ControlMessage disconnect = new ControlMessage();
            disconnect.type = "request";
            disconnect.action = "disconnect";
            client.send(disconnect);
            assertTrue("Disconnect should close the current target", tracker1.awaitEmpty(5000));

            client.send(connectMessage("127.0.0.1", echoServer2.port()));
            assertEquals("success", client.awaitResponse().action);
            client.sendBinary(ByteString.encodeUtf8("again"));
            assertEquals("again", client.awaitBinary().utf8());
        } finally {
            echoServer1.stop();
            echoServer2.stop();
        }
    }

    @Test
    public void testCloseDuringConnectLeavesNoTarget() throws Exception {
        ChildTracker tracker = new ChildTracker();
        EchoServer echoServer = new EchoServer().setChildListener(tracker).start();
        RecordingWebSocketClient client = connect();
        try {
            client.send(connectMessage("127.0.0.1", echoServer.port()));
            client.close(1000, "early");
            assertTrue("No target connection should survive the WebSocket", tracker.awaitEmpty(5000));
        } finally {
            echoServer.stop();
        }
    }

    @Test
    public void testConnectFailureKeepsWebSocketReusable() throws Exception {
        ChildTracker tracker = new ChildTracker();
        EchoServer echoServer = new EchoServer().setChildListener(tracker).start();
        RecordingWebSocketClient client = connect();
        try {
            client.send(connectMessage("127.0.0.1", closedPort()));

            ControlMessage response = client.awaitResponse();
            assertEquals("response", response.type);
            assertEquals("failure", response.action);
            assertNull("Connect failure must not send a closed event", client.pollEvent(300));
            assertFalse("WebSocket must stay open after connect failure",
                    client.awaitClosed(300, TimeUnit.MILLISECONDS));

            // The same WebSocket must serve the next tunnel
            client.send(connectMessage("127.0.0.1", echoServer.port()));
            assertEquals("success", client.awaitResponse().action);
            assertTrue("Target should be connected", tracker.anyOpen.await(5, TimeUnit.SECONDS));
            client.sendBinary(ByteString.encodeUtf8("reused"));
            assertEquals("reused", client.awaitBinary().utf8());
        } finally {
            echoServer.stop();
        }
    }

    @Test
    public void testTargetClosedSendsClosedEventAndKeepsWebSocket() throws Exception {
        ChildTracker tracker = new ChildTracker();
        EchoServer echoServer = new EchoServer().setChildListener(tracker).start();
        RecordingWebSocketClient client = connect();
        try {
            client.send(connectMessage("127.0.0.1", echoServer.port()));
            ControlMessage success = client.awaitResponse();
            assertEquals("success", success.action);
            assertNotNull("Success response must carry generation", success.generation);
            assertTrue(tracker.anyOpen.await(5, TimeUnit.SECONDS));

            // The target closes its socket normally
            tracker.closeAll();

            ControlMessage event = client.awaitEvent();
            assertEquals("event", event.type);
            assertEquals("closed", event.action);
            assertEquals("Closed event must use the success generation", success.generation, event.generation);

            // The WebSocket must stay usable for another target
            client.send(connectMessage("127.0.0.1", echoServer.port()));
            assertEquals("success", client.awaitResponse().action);
            client.sendBinary(ByteString.encodeUtf8("reused"));
            assertEquals("reused", client.awaitBinary().utf8());
        } finally {
            echoServer.stop();
        }
    }

    @Test
    public void testDisconnectDoesNotSendClosedEvent() throws Exception {
        ChildTracker tracker = new ChildTracker();
        EchoServer echoServer = new EchoServer().setChildListener(tracker).start();
        RecordingWebSocketClient client = connect();
        try {
            client.send(connectMessage("127.0.0.1", echoServer.port()));
            assertEquals("success", client.awaitResponse().action);
            assertTrue(tracker.anyOpen.await(5, TimeUnit.SECONDS));

            ControlMessage disconnect = new ControlMessage();
            disconnect.type = "request";
            disconnect.action = "disconnect";
            client.send(disconnect);

            assertTrue("Disconnect should close the target", tracker.awaitEmpty(5000));
            assertNull("Disconnect must not send a closed event", client.pollEvent(1000));

            client.send(connectMessage("127.0.0.1", echoServer.port()));
            assertEquals("success", client.awaitResponse().action);
        } finally {
            echoServer.stop();
        }
    }

    @Test
    public void testSecondConnectDoesNotSendClosedEvent() throws Exception {
        ChildTracker tracker1 = new ChildTracker();
        EchoServer echoServer1 = new EchoServer().setChildListener(tracker1).start();
        ChildTracker tracker2 = new ChildTracker();
        EchoServer echoServer2 = new EchoServer().setChildListener(tracker2).start();
        RecordingWebSocketClient client = connect();
        try {
            client.send(connectMessage("127.0.0.1", echoServer1.port()));
            assertEquals("success", client.awaitResponse().action);
            assertTrue(tracker1.anyOpen.await(5, TimeUnit.SECONDS));

            client.send(connectMessage("127.0.0.1", echoServer2.port()));
            assertEquals("success", client.awaitResponse().action);
            assertTrue("Previous target should be closed", tracker1.awaitEmpty(5000));
            assertNull("Replacing the target must not send a closed event", client.pollEvent(1000));

            client.sendBinary(ByteString.encodeUtf8("second"));
            assertEquals("second", client.awaitBinary().utf8());
        } finally {
            echoServer1.stop();
            echoServer2.stop();
        }
    }

    @Test
    public void testInvalidConnectKeepsWebSocketReusable() throws Exception {
        ChildTracker tracker = new ChildTracker();
        EchoServer echoServer = new EchoServer().setChildListener(tracker).start();
        RecordingWebSocketClient client = connect();
        try {
            ControlMessage noPort = connectMessage("127.0.0.1", 0);
            noPort.port = null;
            client.send(noPort);
            assertEquals("failure", client.awaitResponse().action);

            client.send(connectMessage("", echoServer.port()));
            assertEquals("failure", client.awaitResponse().action);

            client.send(connectMessage("127.0.0.1", 65536));
            assertEquals("failure", client.awaitResponse().action);

            assertFalse("WebSocket must stay open after invalid connects",
                    client.awaitClosed(300, TimeUnit.MILLISECONDS));

            client.send(connectMessage("127.0.0.1", echoServer.port()));
            assertEquals("success", client.awaitResponse().action);
            client.sendBinary(ByteString.encodeUtf8("valid"));
            assertEquals("valid", client.awaitBinary().utf8());
        } finally {
            echoServer.stop();
        }
    }

    @Test
    public void testTargetBannerArrivesAfterSuccess() throws Exception {
        BannerServer bannerServer = new BannerServer("banner", 0);
        RecordingWebSocketClient client = connect();
        try {
            client.send(connectMessage("127.0.0.1", bannerServer.port()));

            Object first = client.awaitFrame();
            assertTrue("Success must precede target data, got " + first, first instanceof ControlMessage);
            assertEquals("success", ((ControlMessage) first).action);

            Object second = client.awaitFrame();
            assertTrue("Target banner must not be dropped, got " + second, second instanceof ByteString);
            assertEquals("banner", ((ByteString) second).utf8());
        } finally {
            bannerServer.stop();
        }
    }

    @Test
    public void testReplacedTargetDeliversNoData() throws Exception {
        // The greeting is delayed so it is written after the tunnel was replaced
        BannerServer bannerServer = new BannerServer("stale", 300);
        ChildTracker tracker = new ChildTracker();
        EchoServer echoServer = new EchoServer().setChildListener(tracker).start();
        RecordingWebSocketClient client = connect();
        try {
            client.send(connectMessage("127.0.0.1", bannerServer.port()));
            assertEquals("success", client.awaitResponse().action);

            ControlMessage disconnect = new ControlMessage();
            disconnect.type = "request";
            disconnect.action = "disconnect";
            client.send(disconnect);

            client.send(connectMessage("127.0.0.1", echoServer.port()));
            assertEquals("success", client.awaitResponse().action);
            assertTrue(tracker.anyOpen.await(5, TimeUnit.SECONDS));
            client.sendBinary(ByteString.encodeUtf8("fresh"));
            assertEquals("fresh", client.awaitBinary().utf8());
            assertNull("A replaced target must not deliver data", client.pollBinary(700));
        } finally {
            bannerServer.stop();
            echoServer.stop();
        }
    }

    private int closedPort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    private ControlMessage connectMessage(String address, int port) {
        ControlMessage msg = new ControlMessage();
        msg.type = "request";
        msg.action = "connect";
        msg.address = address;
        msg.port = port;
        return msg;
    }

    private RecordingWebSocketClient connect() throws Exception {
        RecordingWebSocketClient client = new RecordingWebSocketClient();
        mHttpClient.newWebSocket(
                new Request.Builder()
                        .url("ws://127.0.0.1:" + mServer.port() + "/")
                        .addHeader("Sec-WebSocket-Protocol", WsProxyProtocol.SUB_PROTOCOL)
                        .build(), client);
        assertTrue("WebSocket should open", client.awaitOpen(5, TimeUnit.SECONDS));
        return client;
    }

    /**
     * A target that writes a greeting right after accept, optionally delayed,
     * then keeps the connection open until the tunnel closes it
     */
    private static final class BannerServer {
        private final ServerSocket mSocket;
        private final Thread mThread;

        BannerServer(final String banner, final long delayMillis) throws IOException {
            mSocket = new ServerSocket(0);
            mThread = new Thread(() -> {
                try (Socket socket = mSocket.accept()) {
                    if (delayMillis > 0) {
                        Thread.sleep(delayMillis);
                    }
                    socket.getOutputStream().write(banner.getBytes(StandardCharsets.UTF_8));
                    socket.getOutputStream().flush();
                    while (socket.getInputStream().read() != -1) {
                        // Keep the target open until the tunnel closes it
                    }
                } catch (Exception ignored) {
                    // Closed by the test
                }
            }, "banner-server");
            mThread.setDaemon(true);
            mThread.start();
        }

        int port() {
            return mSocket.getLocalPort();
        }

        void stop() {
            try {
                mSocket.close();
            } catch (IOException ignored) {
                // Already closed
            }
            mThread.interrupt();
        }
    }

    /**
     * Tracks child target sockets on the echo server
     */
    private static final class ChildTracker implements EchoServer.ChildListener {
        final Set<Channel> openChannels = Collections.synchronizedSet(new HashSet<>());
        final CountDownLatch anyOpen = new CountDownLatch(1);

        @Override
        public void onOpen(Channel ch) {
            openChannels.add(ch);
            anyOpen.countDown();
        }

        @Override
        public void onRead(Channel ch, Object msg) {
        }

        @Override
        public void onWrite(Channel ch, Object msg) {
        }

        @Override
        public void onClosed(Channel ch) {
            synchronized (openChannels) {
                openChannels.remove(ch);
                openChannels.notifyAll();
            }
        }

        boolean awaitEmpty(long millis) throws InterruptedException {
            long deadline = System.currentTimeMillis() + millis;
            synchronized (openChannels) {
                while (!openChannels.isEmpty()) {
                    long remaining = deadline - System.currentTimeMillis();
                    if (remaining <= 0) {
                        return false;
                    }
                    openChannels.wait(remaining);
                }
                return true;
            }
        }

        void closeAll() {
            Channel[] channels;
            synchronized (openChannels) {
                channels = openChannels.toArray(new Channel[0]);
            }
            for (Channel ch : channels) {
                ch.close();
            }
        }
    }
}
