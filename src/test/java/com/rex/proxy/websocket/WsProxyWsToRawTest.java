package com.rex.proxy.websocket;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.websocketx.BinaryWebSocketFrame;
import io.netty.handler.codec.http.websocketx.WebSocketFrame;
import io.netty.util.ReferenceCountUtil;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Random;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

public class WsProxyWsToRawTest {

    @Test
    public void testBinaryFrameToBuffer() throws Exception {
        EmbeddedChannel inbound = new EmbeddedChannel();
        EmbeddedChannel outbound = new EmbeddedChannel();
        WsProxyWsToRaw proxy = new WsProxyWsToRaw(outbound);

        inbound.pipeline().addLast(proxy);
        inbound.writeInbound(new BinaryWebSocketFrame(Unpooled.wrappedBuffer("HelloWorld!".getBytes())));

        ByteBuf data = outbound.readOutbound();
        assertEquals("HelloWorld!", StandardCharsets.UTF_8
                .newDecoder()
                .decode(data.nioBuffer())
                .toString());

        inbound.close();
        outbound.close();
    }

    @Test
    public void testLargeBinaryFrameToBuffer() throws Exception {
        EmbeddedChannel inbound = new EmbeddedChannel();
        EmbeddedChannel outbound = new EmbeddedChannel();
        WsProxyWsToRaw proxy = new WsProxyWsToRaw(outbound);

        inbound.pipeline().addLast(proxy);

        ByteArrayOutputStream input = new ByteArrayOutputStream();
        int total = 65536 * 2;
        for (int i = 0; i < total; i++) {
            input.write(((i % 26) + 'A'));
        }
        inbound.writeInbound(new BinaryWebSocketFrame(Unpooled.wrappedBuffer(input.toByteArray())));

        ByteBuf data = outbound.readOutbound();
        byte[] output = data.array();
        assertEquals(input.size(), output.length);

        int idx = 0; // The first byte
        assertEquals((idx % 26) + 'A', data.nioBuffer().get(idx));

        idx = output.length - 1; // The last byte
        assertEquals((idx % 26) + 'A', data.nioBuffer().get(idx));

        Random rand = new Random();
        for (int i = 0; i < 9; i++) {
            idx = rand.nextInt(total);
            assertEquals((idx % 26) + 'A', data.nioBuffer().get(idx));
        }

        inbound.close();
        outbound.close();
    }

    @Test
    public void testRefCount() throws Exception {
        EmbeddedChannel inbound = new EmbeddedChannel();
        EmbeddedChannel outbound = new EmbeddedChannel();
        WsProxyWsToRaw proxy = new WsProxyWsToRaw(outbound);

        WebSocketFrame frame = new BinaryWebSocketFrame(Unpooled.wrappedBuffer("HelloWorld!".getBytes()));
        assertEquals(1, frame.refCnt());
        inbound.pipeline().addLast(proxy);
        inbound.writeInbound(frame);

        ByteBuf data = outbound.readOutbound();
        assertEquals(1, data.refCnt());
        assertEquals(1, frame.refCnt());

        inbound.close();
        outbound.close();
    }

    @Test
    public void testCaughtException() throws Exception {
        EmbeddedChannel inbound = new EmbeddedChannel(); // BinaryWebSocketFrame
        EmbeddedChannel outbound = new EmbeddedChannel(); // ByteBuf
        WsProxyWsToRaw proxy = new WsProxyWsToRaw(outbound);

        inbound.pipeline()
                .addLast(proxy)
                .fireExceptionCaught(new RuntimeException("Mock"));
        assertFalse(outbound.isActive());
    }

    @Test
    public void testPausesSourceWhenOutputNotWritable() throws Exception {
        EmbeddedChannel inbound = new EmbeddedChannel();
        Channel outbound = mock(Channel.class);
        when(outbound.isWritable()).thenReturn(false);
        when(outbound.writeAndFlush(any())).thenAnswer(invocation -> {
            ReferenceCountUtil.release(invocation.getArgument(0));
            return null;
        });

        inbound.pipeline().addLast(new WsProxyWsToRaw(outbound));
        inbound.writeInbound(new BinaryWebSocketFrame(
                Unpooled.copiedBuffer("data", StandardCharsets.UTF_8)));

        assertFalse("WebSocket source must stop reading while the target is not writable",
                inbound.config().isAutoRead());
        verify(outbound).writeAndFlush(any(ByteBuf.class));
    }

    @Test
    public void testKeepsReadingWhenOutputWritable() throws Exception {
        EmbeddedChannel inbound = new EmbeddedChannel();
        Channel outbound = mock(Channel.class);
        when(outbound.isWritable()).thenReturn(true);
        when(outbound.writeAndFlush(any())).thenAnswer(invocation -> {
            ReferenceCountUtil.release(invocation.getArgument(0));
            return null;
        });

        inbound.pipeline().addLast(new WsProxyWsToRaw(outbound));
        inbound.writeInbound(new BinaryWebSocketFrame(
                Unpooled.copiedBuffer("data", StandardCharsets.UTF_8)));

        assertTrue("WebSocket source must keep reading while the target is writable",
                inbound.config().isAutoRead());
    }
}
