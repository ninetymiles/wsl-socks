package com.rex.proxy.websocket;

import com.google.gson.Gson;
import com.rex.proxy.WslServer;
import com.rex.proxy.utils.EchoServer;
import com.rex.proxy.websocket.control.ControlMessage;
import com.rex.proxy.websocket.control.WsProxyControlCodec;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.handler.codec.http.websocketx.TextWebSocketFrame;
import io.netty.util.ReferenceCountUtil;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * Test that an idle target close is reported through the closed event
 */
public class WsProxyControlHandlerIdleTest {

    private final Gson mGson = new Gson();

    private NioEventLoopGroup mGroup;
    private EchoServer mEchoServer;
    private EmbeddedChannel mChannel;

    @Before
    public void setUp() throws Exception {
        mGroup = new NioEventLoopGroup(1);
        mEchoServer = new EchoServer().start();
        // Inject a short idle timeout instead of waiting the production 900 seconds
        mChannel = new EmbeddedChannel(new WsProxyControlCodec(),
                new WsProxyControlHandler(mGroup, new WslServer.Configuration(), 1));

        // Drain the hello sent when the handler is added
        ReferenceCountUtil.release(mChannel.readOutbound());
    }

    @After
    public void tearDown() {
        if (mChannel != null && mChannel.isOpen()) {
            mChannel.close();
        }
        if (mGroup != null) {
            mGroup.shutdownGracefully();
        }
        if (mEchoServer != null) {
            mEchoServer.stop();
        }
    }

    @Test
    public void testIdleTargetCloseSendsClosedEvent() throws Exception {
        ControlMessage connect = new ControlMessage();
        connect.type = "request";
        connect.action = "connect";
        connect.address = "127.0.0.1";
        connect.port = mEchoServer.port();
        mChannel.writeInbound(new TextWebSocketFrame(mGson.toJson(connect)));

        ControlMessage success = awaitMessage("response", 15000);
        assertEquals("success", success.action);
        assertNotNull("Success response must carry generation", success.generation);

        ControlMessage event = awaitMessage("event", 15000);
        assertEquals("closed", event.action);
        assertEquals("Idle close must use the success generation", success.generation, event.generation);
        assertTrue("Idle target close must keep the WebSocket", mChannel.isActive());
    }

    private ControlMessage awaitMessage(String type, long timeoutMillis) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMillis;
        while (System.currentTimeMillis() < deadline) {
            mChannel.runPendingTasks();
            Object outbound = mChannel.readOutbound();
            if (outbound instanceof TextWebSocketFrame) {
                String text = ((TextWebSocketFrame) outbound).text();
                ((TextWebSocketFrame) outbound).release();
                ControlMessage msg = mGson.fromJson(text, ControlMessage.class);
                if (type.equals(msg.type)) {
                    return msg;
                }
            }
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(10));
        }
        fail("No " + type + " message received");
        return null;
    }
}
