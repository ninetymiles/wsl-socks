package com.rex.proxy.websocket;

import com.rex.proxy.WslServer;
import com.rex.proxy.utils.EchoServer;
import com.rex.proxy.utils.RecordingWebSocketClient;
import com.rex.proxy.websocket.control.ControlMessage;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Contract of malformed and unsupported control messages on a real WebSocket tunnel.
 */
public class WsControlMessageContractTest {

    private final OkHttpClient mHttpClient = new OkHttpClient.Builder().build();
    private WslServer mServer;
    private EchoServer mEchoServer;

    @Before
    public void setUp() throws Exception {
        mServer = new WslServer()
                .config(new WslServer.Configuration("127.0.0.1", 0))
                .start();
        mEchoServer = new EchoServer().start();
    }

    @After
    public void tearDown() {
        if (mEchoServer != null) {
            mEchoServer.stop();
        }
        if (mServer != null) {
            mServer.stop();
        }
    }

    @Test
    public void testInvalidJsonClosesConnection() throws Exception {
        RecordingWebSocketClient client = connect();
        client.sendText("{not-json");
        assertTrue("A text frame that is not JSON must close the connection",
                client.awaitClosed(5, TimeUnit.SECONDS));
    }

    @Test
    public void testNullMessageClosesConnection() throws Exception {
        RecordingWebSocketClient client = connect();
        client.sendText("null");
        assertTrue("A null control message must close the connection",
                client.awaitClosed(5, TimeUnit.SECONDS));
    }

    @Test
    public void testUnknownActionIsIgnored() throws Exception {
        RecordingWebSocketClient client = connect();
        client.sendText("{\"type\":\"request\",\"action\":\"future\"}");

        assertNull("An unknown action must not produce a response", client.pollResponse(500));

        ControlMessage connect = new ControlMessage();
        connect.type = "request";
        connect.action = "connect";
        connect.address = "127.0.0.1";
        connect.port = mEchoServer.port();
        client.send(connect);

        assertEquals("The connection must stay usable after an unknown action",
                "success", client.awaitResponse().action);
    }

    private RecordingWebSocketClient connect() throws Exception {
        RecordingWebSocketClient client = new RecordingWebSocketClient();
        mHttpClient.newWebSocket(new Request.Builder()
                .url("ws://127.0.0.1:" + mServer.port() + "/")
                .addHeader("Sec-WebSocket-Protocol", WsProxyProtocol.SUB_PROTOCOL)
                .build(), client);
        assertTrue("WebSocket should open", client.awaitOpen(5, TimeUnit.SECONDS));
        return client;
    }
}
