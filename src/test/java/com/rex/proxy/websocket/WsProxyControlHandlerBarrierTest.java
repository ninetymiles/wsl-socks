package com.rex.proxy.websocket;

import com.google.gson.Gson;
import com.rex.proxy.WslServer;
import com.rex.proxy.utils.EchoServer;
import com.rex.proxy.websocket.control.ControlMessage;
import com.rex.proxy.websocket.control.WsProxyControlCodec;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.handler.codec.http.websocketx.BinaryWebSocketFrame;
import io.netty.handler.codec.http.websocketx.TextWebSocketFrame;
import io.netty.util.AttributeKey;
import io.netty.util.ReferenceCountUtil;
import io.netty.util.concurrent.Future;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

/**
 * Test the server side reuse barrier: the next tunnel must not be attached
 * before the previous target stopped forwarding.
 */
public class WsProxyControlHandlerBarrierTest {

    private static final AttributeKey<Channel> ATTR_TARGET = AttributeKey.valueOf("ws.target");
    private static final AttributeKey<AtomicInteger> ATTR_GENERATION = AttributeKey.valueOf("ws.generation");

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
    public void testCloseTargetCompletesAfterTargetLoopRuns() {
        ChannelHandlerContext ctx = mChannel.pipeline().context(mHandler);
        EmbeddedChannel oldTarget = new EmbeddedChannel(new WsProxyRawToWs(mChannel));
        mChannel.pipeline().addLast(new WritabilityRelayHandler(oldTarget));
        mChannel.attr(ATTR_TARGET).set(oldTarget);

        Future<Void> cleanup = mHandler.closeTarget(ctx);
        assertFalse("Cleanup must wait for the target event loop", cleanup.isDone());

        oldTarget.runPendingTasks();
        mChannel.runPendingTasks();

        assertTrue("Cleanup must complete after the target is closed", cleanup.isDone());
        assertFalse("Previous target must be closed", oldTarget.isOpen());
        assertNull("No target must remain attached", mChannel.attr(ATTR_TARGET).get());
        assertNull("No relay handler must remain", mChannel.pipeline().get(WsProxyWsToRaw.class));
        assertNull("No writability relay must remain", mChannel.pipeline().get(WritabilityRelayHandler.class));

        Future<Void> next = mHandler.closeTarget(ctx);
        assertTrue("No target must produce an already completed cleanup", next.isDone());
    }

    @Test
    public void testInFlightCleanupIsReused() {
        ChannelHandlerContext ctx = mChannel.pipeline().context(mHandler);
        EmbeddedChannel oldTarget = new EmbeddedChannel(new WsProxyRawToWs(mChannel));
        mChannel.attr(ATTR_TARGET).set(oldTarget);

        Future<Void> first = mHandler.closeTarget(ctx);
        Future<Void> second = mHandler.closeTarget(ctx);

        assertSame("An in-flight cleanup must be reused, not duplicated", first, second);
        assertFalse(second.isDone());

        oldTarget.runPendingTasks();
        mChannel.runPendingTasks();
        assertTrue(second.isDone());
    }

    @Test
    public void testSuccessWaitsForPreviousTargetCleanup() throws Exception {
        ChildTracker tracker = new ChildTracker();
        EchoServer echoServer = new EchoServer().setChildListener(tracker).start();
        try {
            EmbeddedChannel oldTarget = new EmbeddedChannel(new WsProxyRawToWs(mChannel));
            mChannel.attr(ATTR_TARGET).set(oldTarget);

            send(connectMessage("127.0.0.1", echoServer.port()));
            assertTrue("New target should connect", tracker.anyOpen.await(5, TimeUnit.SECONDS));
            mChannel.runPendingTasks();
            assertNull("No success before the previous target cleanup completes", mChannel.readOutbound());

            // Simulate the residual read of the old target that runs before its removal
            WsProxyRawToWs rawToWs = oldTarget.pipeline().get(WsProxyRawToWs.class);
            assertNotNull(rawToWs);
            io.netty.buffer.ByteBuf residualData = Unpooled.copiedBuffer("RESIDUAL", StandardCharsets.UTF_8);
            rawToWs.channelRead0(oldTarget.pipeline().context(rawToWs), residualData);
            ReferenceCountUtil.release(residualData);
            mChannel.runPendingTasks();

            BinaryWebSocketFrame residual = mChannel.readOutbound();
            assertNotNull("Residual frame must be written before success", residual);
            assertEquals("RESIDUAL", residual.content().toString(StandardCharsets.UTF_8));
            ReferenceCountUtil.release(residual);

            // Finish the old target cleanup, then the new tunnel is attached
            oldTarget.runPendingTasks();
            mChannel.runPendingTasks();
            mChannel.runPendingTasks();

            TextWebSocketFrame frame = mChannel.readOutbound();
            assertNotNull("Success must be sent after the cleanup", frame);
            ControlMessage response = mGson.fromJson(frame.text(), ControlMessage.class);
            frame.release();

            assertEquals("success", response.action);
            assertNotNull("The new relay handler must be attached", mChannel.pipeline().get(WsProxyWsToRaw.class));
            assertNull("No residual frame must follow success", mChannel.readOutbound());
        } finally {
            echoServer.stop();
        }
    }

    @Test
    public void testGenerationAdvanceDropsTheWaitingConnect() throws Exception {
        ChildTracker trackerB = new ChildTracker();
        EchoServer echoServerB = new EchoServer().setChildListener(trackerB).start();
        ChildTracker trackerC = new ChildTracker();
        EchoServer echoServerC = new EchoServer().setChildListener(trackerC).start();
        try {
            EmbeddedChannel oldTarget = new EmbeddedChannel(new WsProxyRawToWs(mChannel));
            mChannel.attr(ATTR_TARGET).set(oldTarget);

            send(connectMessage("127.0.0.1", echoServerB.port()));
            assertTrue("Tunnel B should connect", trackerB.anyOpen.await(5, TimeUnit.SECONDS));

            // A newer connect arrives while B is still waiting for the barrier
            send(connectMessage("127.0.0.1", echoServerC.port()));
            assertTrue("Tunnel C should connect", trackerC.anyOpen.await(5, TimeUnit.SECONDS));
            mChannel.runPendingTasks();
            assertNull("No success before the barrier is released", mChannel.readOutbound());

            oldTarget.runPendingTasks();
            mChannel.runPendingTasks();
            mChannel.runPendingTasks();

            TextWebSocketFrame frame = mChannel.readOutbound();
            assertNotNull(frame);
            ControlMessage response = mGson.fromJson(frame.text(), ControlMessage.class);
            frame.release();

            assertEquals("success", response.action);
            assertEquals("Only the latest generation may succeed", generation().get(), response.generation.intValue());
            assertNull("Only one success must be sent", mChannel.readOutbound());
            assertTrue("The stale tunnel B must be closed", trackerB.awaitEmpty(5000));

            // The latest tunnel still works
            mChannel.writeInbound(new BinaryWebSocketFrame(Unpooled.copiedBuffer("ping", StandardCharsets.UTF_8)));
            assertTrue("Tunnel C must receive the data", trackerC.awaitData("ping", 5000));
        } finally {
            echoServerB.stop();
            echoServerC.stop();
        }
    }

    private AtomicInteger generation() {
        return mChannel.attr(ATTR_GENERATION).get();
    }

    private void send(ControlMessage msg) {
        mChannel.writeInbound(new TextWebSocketFrame(mGson.toJson(msg)));
    }

    private ControlMessage connectMessage(String address, int port) {
        ControlMessage msg = new ControlMessage();
        msg.type = "request";
        msg.action = "connect";
        msg.address = address;
        msg.port = port;
        return msg;
    }

    /**
     * Tracks child target sockets and the bytes they receive
     */
    private static final class ChildTracker implements EchoServer.ChildListener {
        private final Set<Channel> openChannels = Collections.synchronizedSet(new HashSet<>());
        private final CountDownLatch anyOpen = new CountDownLatch(1);
        private final StringBuilder received = new StringBuilder();

        @Override
        public void onOpen(Channel ch) {
            openChannels.add(ch);
            anyOpen.countDown();
        }

        @Override
        public void onRead(Channel ch, Object msg) {
            if (msg instanceof io.netty.buffer.ByteBuf) {
                io.netty.buffer.ByteBuf data = (io.netty.buffer.ByteBuf) msg;
                synchronized (received) {
                    received.append(data.toString(StandardCharsets.UTF_8));
                    received.notifyAll();
                }
            }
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

        boolean awaitData(String payload, long millis) throws InterruptedException {
            long deadline = System.currentTimeMillis() + millis;
            synchronized (received) {
                while (received.indexOf(payload) < 0) {
                    long remaining = deadline - System.currentTimeMillis();
                    if (remaining <= 0) {
                        return false;
                    }
                    received.wait(remaining);
                }
                return true;
            }
        }
    }
}
