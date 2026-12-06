package com.rex.proxy.websocket.control;

import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.websocketx.TextWebSocketFrame;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Test control message codec compatibility with generation and unknown fields
 */
public class WsProxyControlCodecTest {

    private EmbeddedChannel mChannel;

    @Before
    public void setUp() {
        mChannel = new EmbeddedChannel(new WsProxyControlCodec());
    }

    @After
    public void tearDown() {
        if (mChannel != null && mChannel.isOpen()) {
            mChannel.close();
        }
    }

    @Test
    public void testEncodeSuccessWithGeneration() {
        ControlMessage msg = new ControlMessage();
        msg.type = "response";
        msg.action = "success";
        msg.generation = 7;

        assertTrue(mChannel.writeOutbound(msg));
        String json = readOutboundText();

        assertTrue("Success must carry generation: " + json, json.contains("\"generation\":7"));
        assertTrue(json.contains("\"type\":\"response\""));
        assertTrue(json.contains("\"action\":\"success\""));
    }

    @Test
    public void testEncodeAndDecodeClosedEvent() {
        ControlMessage event = new ControlMessage();
        event.type = "event";
        event.action = "closed";
        event.generation = 3;

        assertTrue(mChannel.writeOutbound(event));
        String json = readOutboundText();

        assertTrue(mChannel.writeInbound(new TextWebSocketFrame(json)));
        ControlMessage decoded = mChannel.readInbound();

        assertEquals("event", decoded.type);
        assertEquals("closed", decoded.action);
        assertEquals(Integer.valueOf(3), decoded.generation);
    }

    @Test
    public void testDecodeIgnoresUnknownFields() {
        String json = "{\"type\":\"event\",\"action\":\"closed\",\"generation\":7,"
                + "\"future\":{\"nested\":true},\"unknown\":\"value\"}";

        assertTrue(mChannel.writeInbound(new TextWebSocketFrame(json)));
        ControlMessage decoded = mChannel.readInbound();

        assertNotNull(decoded);
        assertEquals("event", decoded.type);
        assertEquals("closed", decoded.action);
        assertEquals(Integer.valueOf(7), decoded.generation);
        assertNull(decoded.address);
        assertNull(decoded.port);
    }

    @Test
    public void testDecodeUnknownType() {
        assertTrue(mChannel.writeInbound(new TextWebSocketFrame("{\"type\":\"mystery\",\"action\":\"future\"}")));
        ControlMessage decoded = mChannel.readInbound();

        assertNotNull("Unknown type must still decode", decoded);
        assertEquals("mystery", decoded.type);
        assertEquals("future", decoded.action);
        assertTrue("Decoding an unknown type must not close the channel", mChannel.isActive());
    }

    private String readOutboundText() {
        TextWebSocketFrame frame = mChannel.readOutbound();
        assertNotNull("Should encode a text frame", frame);
        String text = frame.text();
        frame.release();
        return text;
    }
}
