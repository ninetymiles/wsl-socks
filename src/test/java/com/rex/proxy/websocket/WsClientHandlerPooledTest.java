package com.rex.proxy.websocket;

import com.google.gson.Gson;
import com.rex.proxy.WslLocal;
import com.rex.proxy.websocket.control.ControlMessage;
import com.rex.proxy.websocket.control.WsProxyControlCodec;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.websocketx.TextWebSocketFrame;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.*;

/**
 * Test WsClientHandler connect flow on a ready pooled WebSocket connection
 */
public class WsClientHandlerPooledTest {

    private EmbeddedChannel wsChannel;
    private EmbeddedChannel localChannel;
    private EventCapture capture;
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

    private void newChannel() {
        capture = new EventCapture();
        wsChannel = new EmbeddedChannel(
                new WsProxyControlCodec(),
                new WsClientHandler(localChannel, "www.example.com", 443, null),
                capture);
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
    public void testConnectSentImmediately() {
        newChannel();

        ControlMessage connect = readOutbound();
        assertNotNull("Ready connection should send connect immediately", connect);
        assertEquals("request", connect.type);
        assertEquals("connect", connect.action);
        assertEquals("www.example.com", connect.address);
        assertEquals(Integer.valueOf(443), connect.port);
        assertNull("Connection level authorization must not carry a per-request token", connect.token);
    }

    @Test
    public void testSuccessEstablishesTunnel() {
        newChannel();
        assertNotNull(readOutbound());

        ControlMessage success = success(7);
        writeInbound(success);

        assertTrue("Channel should stay active after success", wsChannel.isActive());
        assertNotNull("Should install WebSocket to raw handler",
                wsChannel.pipeline().get(WsProxyWsToRaw.class));
        assertEquals(Boolean.TRUE, wsChannel.attr(WsClientHandler.ATTR_ESTABLISHED).get());
        assertNotNull("Handler must stay in the pipeline to receive closed",
                wsChannel.pipeline().get(WsClientHandler.class));
    }

    @Test
    public void testMatchingClosedClosesLocalConnection() {
        newChannel();
        assertNotNull(readOutbound());
        writeInbound(success(7));
        assertTrue(localChannel.isActive());

        writeInbound(closed(7));

        assertFalse("Matching closed must close the local connection", localChannel.isActive());
        assertTrue("Closed event must keep the WebSocket", wsChannel.isActive());
    }

    @Test
    public void testStaleClosedIsIgnored() {
        newChannel();
        assertNotNull(readOutbound());
        writeInbound(success(7));

        writeInbound(closed(6));

        assertTrue("Stale closed must not close the local connection", localChannel.isActive());
        assertTrue("Stale closed must keep the WebSocket", wsChannel.isActive());
    }

    @Test
    public void testMissingGenerationKeepsWorking() {
        newChannel();
        assertNotNull(readOutbound());

        ControlMessage success = new ControlMessage();
        success.type = "response";
        success.action = "success";
        writeInbound(success);

        assertTrue("Old server success must keep the WebSocket", wsChannel.isActive());
        assertNotNull("Tunnel handlers must still be installed", wsChannel.pipeline().get(WsProxyWsToRaw.class));

        // Without a generation no closed event can match
        writeInbound(closed(1));
        assertTrue("Missing generation must not close the local connection", localChannel.isActive());
    }

    @Test
    public void testLegacyPipelineIgnoresClosedEvent() {
        newChannel();
        assertNotNull(readOutbound());
        writeInbound(success(7));

        // A legacy client removes the handler after success and never sees the event
        wsChannel.pipeline().remove(WsClientHandler.class);
        writeInbound(closed(7));

        assertTrue("Legacy pipeline must keep the WebSocket", wsChannel.isActive());
        assertTrue("Legacy pipeline must not close the local connection", localChannel.isActive());
    }

    private ControlMessage success(int generation) {
        ControlMessage success = new ControlMessage();
        success.type = "response";
        success.action = "success";
        success.generation = generation;
        return success;
    }

    private ControlMessage closed(int generation) {
        ControlMessage event = new ControlMessage();
        event.type = "event";
        event.action = "closed";
        event.generation = generation;
        return event;
    }

    @Test
    public void testFailureReportsRemoteFailed() {
        newChannel();
        assertNotNull(readOutbound());

        ControlMessage failure = new ControlMessage();
        failure.type = "response";
        failure.action = "reject";
        writeInbound(failure);

        assertTrue("Failure must report REMOTE_FAILED", capture.events.contains(WslLocal.RemoteStateEvent.REMOTE_FAILED));
        assertFalse("Failed connection must be closed", wsChannel.isActive());
    }

    private static class EventCapture extends ChannelInboundHandlerAdapter {

        private final List<Object> events = new ArrayList<>();

        @Override
        public void userEventTriggered(ChannelHandlerContext ctx, Object evt) throws Exception {
            events.add(evt);
            super.userEventTriggered(ctx, evt);
        }
    }
}
