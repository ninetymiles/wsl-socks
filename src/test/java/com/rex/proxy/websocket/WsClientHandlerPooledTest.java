package com.rex.proxy.websocket;

import com.google.gson.Gson;
import com.rex.proxy.websocket.control.ControlMessage;
import com.rex.proxy.websocket.control.WsProxyControlCodec;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.websocketx.TextWebSocketFrame;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.util.Base64;

import static org.junit.Assert.*;

/**
 * Test WsClientHandler connect flow for new, reused and unauthenticated connections
 */
public class WsClientHandlerPooledTest {

    private static final String SECRET = "test-secret";

    private EmbeddedChannel wsChannel;
    private EmbeddedChannel localChannel;
    private Gson gson;

    @Before
    public void setUp() {
        localChannel = new EmbeddedChannel();
        gson = new Gson();
    }

    @After
    public void tearDown() {
        if (wsChannel != null && wsChannel.isOpen()) {
            wsChannel.close();
        }
        if (localChannel != null && localChannel.isOpen()) {
            localChannel.close();
        }
    }

    private ControlMessage readOutbound() {
        TextWebSocketFrame frame = wsChannel.readOutbound();
        if (frame == null) {
            return null;
        }
        ControlMessage msg = gson.fromJson(frame.text(), ControlMessage.class);
        frame.release();
        return msg;
    }

    private void writeInbound(ControlMessage msg) {
        wsChannel.writeInbound(new TextWebSocketFrame(gson.toJson(msg)));
        wsChannel.runPendingTasks();
    }

    @Test
    public void testNewConnectionWithAuthAuthorizesThenConnects() {
        wsChannel = new EmbeddedChannel(
                new WsProxyControlCodec(),
                new WsClientHandler(localChannel, "www.example.com", 443, SECRET, false, null));

        assertNull("New authenticated connection must wait for hello", readOutbound());

        ControlMessage hello = new ControlMessage();
        hello.type = "hello";
        hello.action = "hs256";
        hello.token = Base64.getEncoder().encodeToString(new byte[32]);
        writeInbound(hello);

        ControlMessage authorization = readOutbound();
        assertNotNull("Should send authorization first", authorization);
        assertEquals("authorization", authorization.type);
        assertNotNull("Authorization should carry token", authorization.token);
        assertNull("Should not send connect before authorization", readOutbound());

        ControlMessage authorized = new ControlMessage();
        authorized.type = "authorized";
        writeInbound(authorized);

        ControlMessage connect = readOutbound();
        assertNotNull("Should send connect after authorization", connect);
        assertEquals("request", connect.type);
        assertEquals("connect", connect.action);
        assertEquals("www.example.com", connect.address);
        assertEquals(Integer.valueOf(443), connect.port);
        assertNull("Authorized connection must not carry per-request token", connect.token);
    }

    @Test
    public void testReusedConnectionConnectsDirectly() {
        wsChannel = new EmbeddedChannel(
                new WsProxyControlCodec(),
                new WsClientHandler(localChannel, "www.example.com", 443, SECRET, true, null));

        ControlMessage connect = readOutbound();
        assertNotNull("Reused connection should send connect immediately", connect);
        assertEquals("request", connect.type);
        assertEquals("connect", connect.action);
        assertNull("Reused connection should not carry token", connect.token);
    }

    @Test
    public void testNewConnectionWithoutAuthConnectsDirectly() {
        wsChannel = new EmbeddedChannel(
                new WsProxyControlCodec(),
                new WsClientHandler(localChannel, "www.example.com", 443, null, false, null));

        ControlMessage connect = readOutbound();
        assertNotNull("No auth connection should send connect immediately", connect);
        assertEquals("connect", connect.action);
        assertNull(connect.token);

        // hello arriving later must not trigger a second connect
        ControlMessage hello = new ControlMessage();
        hello.type = "hello";
        writeInbound(hello);
        assertNull("hello must not produce another connect", readOutbound());
    }

    @Test
    public void testSuccessEstablishesTunnel() {
        wsChannel = new EmbeddedChannel(
                new WsProxyControlCodec(),
                new WsClientHandler(localChannel, "www.example.com", 443, null, false, null));
        assertNotNull(readOutbound());

        ControlMessage success = new ControlMessage();
        success.type = "response";
        success.action = "success";
        writeInbound(success);

        assertTrue("Channel should stay active after success", wsChannel.isActive());
        assertNotNull("Should install WebSocket to raw handler",
                wsChannel.pipeline().get(WsProxyWsToRaw.class));
        assertEquals(Boolean.TRUE, wsChannel.attr(WsClientHandler.ATTR_ESTABLISHED).get());
    }
}
