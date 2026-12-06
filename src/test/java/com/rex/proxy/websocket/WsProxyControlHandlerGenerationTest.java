package com.rex.proxy.websocket;

import com.google.gson.Gson;
import com.rex.proxy.WslServer;
import com.rex.proxy.websocket.control.ControlMessage;
import com.rex.proxy.websocket.control.WsProxyControlCodec;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.handler.codec.http.websocketx.TextWebSocketFrame;
import io.netty.util.AttributeKey;
import io.netty.util.ReferenceCountUtil;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Test the generation guard of a failed target connect on the server side
 */
public class WsProxyControlHandlerGenerationTest {

    private static final AttributeKey<AtomicInteger> ATTR_GENERATION = AttributeKey.valueOf("ws.generation");
    private static final AttributeKey<Boolean> ATTR_AUTHORIZED = AttributeKey.valueOf("ws.authorized");
    private static final AttributeKey<io.netty.channel.Channel> ATTR_TARGET = AttributeKey.valueOf("ws.target");

    private final Gson mGson = new Gson();

    private NioEventLoopGroup mWorkerGroup;
    private WsProxyControlHandler mHandler;
    private EmbeddedChannel mChannel;

    @Before
    public void setUp() {
        mWorkerGroup = new NioEventLoopGroup(1);
        mHandler = new WsProxyControlHandler(mWorkerGroup, new WslServer.Configuration());
        mChannel = new EmbeddedChannel(new WsProxyControlCodec(), mHandler);

        // Drain the hello sent when the handler is added
        ReferenceCountUtil.release(mChannel.readOutbound());
    }

    @After
    public void tearDown() {
        if (mChannel != null && mChannel.isOpen()) {
            mChannel.close();
        }
        if (mWorkerGroup != null) {
            mWorkerGroup.shutdownGracefully();
        }
    }

    @Test
    public void testStaleFailureIsIgnored() {
        generation().set(5);

        mHandler.handleConnectFailure(mChannel.pipeline().context(mHandler), 4, "127.0.0.1", 1);

        assertNull("Stale failure must not write a response", mChannel.readOutbound());
        assertTrue("Stale failure must keep the WebSocket open", mChannel.isActive());
    }

    @Test
    public void testCurrentFailureRepliesFailureAndKeepsWebSocket() {
        generation().set(5);

        mHandler.handleConnectFailure(mChannel.pipeline().context(mHandler), 5, "127.0.0.1", 1);

        TextWebSocketFrame frame = mChannel.readOutbound();
        assertNotNull("Current failure must write a response", frame);
        ControlMessage response = mGson.fromJson(frame.text(), ControlMessage.class);
        frame.release();

        assertEquals("response", response.type);
        assertEquals("failure", response.action);
        assertTrue("Current failure must keep the WebSocket open", mChannel.isActive());
    }

    @Test
    public void testFailureKeepsAuthorization() {
        generation().set(5);
        mChannel.attr(ATTR_AUTHORIZED).set(true);

        mHandler.handleConnectFailure(mChannel.pipeline().context(mHandler), 5, "127.0.0.1", 1);

        ReferenceCountUtil.release(mChannel.readOutbound());
        assertEquals("Authorization must survive a target failure", Boolean.TRUE, mChannel.attr(ATTR_AUTHORIZED).get());
        assertNull("No target must be attached after a failure", mChannel.attr(ATTR_TARGET).get());
        assertNull("No target relay handler must remain", mChannel.pipeline().get(WsProxyWsToRaw.class));
        assertTrue("WebSocket must stay open", mChannel.isActive());
    }

    private AtomicInteger generation() {
        return mChannel.attr(ATTR_GENERATION).get();
    }
}
