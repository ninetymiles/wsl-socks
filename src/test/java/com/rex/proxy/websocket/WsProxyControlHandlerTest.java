package com.rex.proxy.websocket;

import com.google.gson.Gson;
import com.rex.proxy.WslServer;
import com.rex.proxy.utils.EchoServer;
import com.rex.proxy.websocket.control.ControlMessage;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;
import okio.ByteString;
import org.jetbrains.annotations.NotNull;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import io.netty.channel.Channel;

import java.io.IOException;
import java.net.ServerSocket;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

/**
 * Test server side target connection lifecycle over a reused WebSocket
 */
public class WsProxyControlHandlerTest {

    private final Gson mGson = new Gson();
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
        Client client = connect();
        try {
            client.send(connectMessage("127.0.0.1", echoServer.port()));
            assertEquals("success", client.awaitResponse().action);
            assertTrue("Target should be connected", tracker.anyOpen.await(5, TimeUnit.SECONDS));

            client.webSocket.close(1000, "done");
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
        Client client = connect();
        try {
            client.send(connectMessage("127.0.0.1", echoServer1.port()));
            assertEquals("success", client.awaitResponse().action);
            assertTrue(tracker1.anyOpen.await(5, TimeUnit.SECONDS));

            client.send(connectMessage("127.0.0.1", echoServer2.port()));
            assertEquals("success", client.awaitResponse().action);
            assertTrue("Previous target should be closed", tracker1.awaitEmpty(5000));
            assertTrue(tracker2.anyOpen.await(5, TimeUnit.SECONDS));

            client.webSocket.send(ByteString.encodeUtf8("ping"));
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
        Client client = connect();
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
            client.webSocket.send(ByteString.encodeUtf8("again"));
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
        Client client = connect();
        try {
            client.send(connectMessage("127.0.0.1", echoServer.port()));
            client.webSocket.close(1000, "early");
            assertTrue("No target connection should survive the WebSocket", tracker.awaitEmpty(5000));
        } finally {
            echoServer.stop();
        }
    }

    @Test
    public void testConnectFailureKeepsWebSocketReusable() throws Exception {
        ChildTracker tracker = new ChildTracker();
        EchoServer echoServer = new EchoServer().setChildListener(tracker).start();
        Client client = connect();
        try {
            client.send(connectMessage("127.0.0.1", closedPort()));

            ControlMessage response = client.awaitResponse();
            assertEquals("response", response.type);
            assertEquals("failure", response.action);
            assertNull("Connect failure must not send a closed event", client.pollEvent(300));
            assertFalse("WebSocket must stay open after connect failure",
                    client.closed.await(300, TimeUnit.MILLISECONDS));

            // The same WebSocket must serve the next tunnel
            client.send(connectMessage("127.0.0.1", echoServer.port()));
            assertEquals("success", client.awaitResponse().action);
            assertTrue("Target should be connected", tracker.anyOpen.await(5, TimeUnit.SECONDS));
            client.webSocket.send(ByteString.encodeUtf8("reused"));
            assertEquals("reused", client.awaitBinary().utf8());
        } finally {
            echoServer.stop();
        }
    }

    @Test
    public void testTargetClosedSendsClosedEventAndKeepsWebSocket() throws Exception {
        ChildTracker tracker = new ChildTracker();
        EchoServer echoServer = new EchoServer().setChildListener(tracker).start();
        Client client = connect();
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
            client.webSocket.send(ByteString.encodeUtf8("reused"));
            assertEquals("reused", client.awaitBinary().utf8());
        } finally {
            echoServer.stop();
        }
    }

    @Test
    public void testDisconnectDoesNotSendClosedEvent() throws Exception {
        ChildTracker tracker = new ChildTracker();
        EchoServer echoServer = new EchoServer().setChildListener(tracker).start();
        Client client = connect();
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
        Client client = connect();
        try {
            client.send(connectMessage("127.0.0.1", echoServer1.port()));
            assertEquals("success", client.awaitResponse().action);
            assertTrue(tracker1.anyOpen.await(5, TimeUnit.SECONDS));

            client.send(connectMessage("127.0.0.1", echoServer2.port()));
            assertEquals("success", client.awaitResponse().action);
            assertTrue("Previous target should be closed", tracker1.awaitEmpty(5000));
            assertNull("Replacing the target must not send a closed event", client.pollEvent(1000));

            client.webSocket.send(ByteString.encodeUtf8("second"));
            assertEquals("second", client.awaitBinary().utf8());
        } finally {
            echoServer1.stop();
            echoServer2.stop();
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

    private Client connect() throws Exception {
        Client client = new Client();
        client.webSocket = mHttpClient.newWebSocket(
                new Request.Builder()
                        .url("ws://127.0.0.1:" + mServer.port() + "/")
                        .addHeader("Sec-WebSocket-Protocol", WsProxyProtocol.SUB_PROTOCOL)
                        .build(), client);
        assertTrue("WebSocket should open", client.open.await(5, TimeUnit.SECONDS));
        return client;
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
            openChannels.remove(ch);
        }

        boolean awaitEmpty(long millis) throws InterruptedException {
            long deadline = System.currentTimeMillis() + millis;
            while (System.currentTimeMillis() < deadline) {
                if (openChannels.isEmpty()) {
                    return true;
                }
                Thread.sleep(50);
            }
            return openChannels.isEmpty();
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

    /**
     * OkHttp client collecting text and binary messages
     */
    private final class Client extends WebSocketListener {
        final BlockingQueue<ControlMessage> responses = new LinkedBlockingQueue<>();
        final BlockingQueue<ControlMessage> events = new LinkedBlockingQueue<>();
        final BlockingQueue<ByteString> binaries = new LinkedBlockingQueue<>();
        final CountDownLatch open = new CountDownLatch(1);
        final CountDownLatch closed = new CountDownLatch(1);
        WebSocket webSocket;

        @Override
        public void onOpen(@NotNull WebSocket webSocket, @NotNull Response response) {
            this.webSocket = webSocket;
            open.countDown();
        }

        @Override
        public void onMessage(@NotNull WebSocket webSocket, @NotNull String text) {
            ControlMessage msg = mGson.fromJson(text, ControlMessage.class);
            if ("response".equals(msg.type)) {
                responses.add(msg);
            } else if ("event".equals(msg.type)) {
                events.add(msg);
            }
        }

        @Override
        public void onMessage(@NotNull WebSocket webSocket, @NotNull ByteString bytes) {
            binaries.add(bytes);
        }

        @Override
        public void onClosing(@NotNull WebSocket webSocket, int code, String reason) {
            webSocket.close(1000, null);
            closed.countDown();
        }

        @Override
        public void onClosed(@NotNull WebSocket webSocket, int code, String reason) {
            closed.countDown();
        }

        @Override
        public void onFailure(@NotNull WebSocket webSocket, @NotNull Throwable t, Response response) {
            closed.countDown();
        }

        void send(ControlMessage msg) {
            webSocket.send(mGson.toJson(msg));
        }

        ControlMessage awaitResponse() throws InterruptedException {
            ControlMessage msg = responses.poll(5, TimeUnit.SECONDS);
            assertNotNull("Should receive a control response", msg);
            return msg;
        }

        ByteString awaitBinary() throws InterruptedException {
            ByteString bytes = binaries.poll(5, TimeUnit.SECONDS);
            assertNotNull("Should receive binary data", bytes);
            return bytes;
        }

        ControlMessage awaitEvent() throws InterruptedException {
            ControlMessage msg = events.poll(5, TimeUnit.SECONDS);
            assertNotNull("Should receive a control event", msg);
            return msg;
        }

        ControlMessage pollEvent(long millis) throws InterruptedException {
            return events.poll(millis, TimeUnit.MILLISECONDS);
        }
    }
}
