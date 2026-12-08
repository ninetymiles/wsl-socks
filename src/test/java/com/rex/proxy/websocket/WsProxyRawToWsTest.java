package com.rex.proxy.websocket;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.websocketx.BinaryWebSocketFrame;
import io.netty.util.ReferenceCountUtil;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

public class WsProxyRawToWsTest {

    @Test
    public void testBufferToBinaryFrame() throws Exception {
        EmbeddedChannel inbound = new EmbeddedChannel();
        EmbeddedChannel outbound = new EmbeddedChannel();
        WsProxyRawToWs proxy = new WsProxyRawToWs(outbound);

        inbound.pipeline().addLast(proxy);
        inbound.writeInbound(Unpooled.wrappedBuffer("HelloWorld!".getBytes()));

        BinaryWebSocketFrame frame = outbound.readOutbound();
        assertEquals("HelloWorld!", StandardCharsets.UTF_8
                .newDecoder()
                .decode(frame.content().nioBuffer())
                .toString());
    }

    @Test
    public void testLargeBufferToBinaryFrame() throws Exception {
        EmbeddedChannel inbound = new EmbeddedChannel();
        EmbeddedChannel outbound = new EmbeddedChannel();
        WsProxyRawToWs proxy = new WsProxyRawToWs(outbound);

        inbound.pipeline().addLast(proxy);

        ByteArrayOutputStream output = new ByteArrayOutputStream();
        int total = 65536 * 2;
        for (int i = 0; i < total; i++) {
            output.write(((i % 26) + 'A'));
        }
        inbound.writeInbound(Unpooled.wrappedBuffer(output.toByteArray()), 0, output.size());

        int offset = 0;
        BinaryWebSocketFrame frame = outbound.readOutbound();
        while (frame != null) {
            ByteBuffer data = frame.content().nioBuffer();

            int idx = 0; // The first byte
            assertEquals(((idx + offset) % 26) + 'A', data.get(idx));

            idx = data.remaining() - 1; // The last byte
            assertEquals(((idx + offset) % 26) + 'A', data.get(idx));

            idx = data.remaining() / 2; // The middle byte
            assertEquals(((idx + offset) % 26) + 'A', data.get(idx));

            offset += data.remaining();
            frame = outbound.readOutbound();
        }
        assertEquals(output.size(), offset);

        inbound.close();
        outbound.close();
    }

    @Test
    public void testFrameLimitBoundary() {
        assertFrameCount(65535, 65535, 1);
        assertFrameCount(65536, 65535, 2);
    }

    private void assertFrameCount(int total, int expectedFirst, int expectedFrames) {
        EmbeddedChannel inbound = new EmbeddedChannel();
        EmbeddedChannel outbound = new EmbeddedChannel();
        inbound.pipeline().addLast(new WsProxyRawToWs(outbound));

        inbound.writeInbound(Unpooled.wrappedBuffer(new byte[total]));

        int frames = 0;
        int bytes = 0;
        BinaryWebSocketFrame frame = outbound.readOutbound();
        while (frame != null) {
            frames++;
            int size = frame.content().readableBytes();
            if (frames == 1) {
                assertEquals(expectedFirst, size);
            }
            bytes += size;
            frame.release();
            frame = outbound.readOutbound();
        }
        assertEquals(expectedFrames, frames);
        assertEquals(total, bytes);

        inbound.close();
        outbound.close();
    }

    @Test
    public void testRefCount() throws Exception {
        EmbeddedChannel inbound = new EmbeddedChannel();
        EmbeddedChannel outbound = new EmbeddedChannel();
        WsProxyRawToWs proxy = new WsProxyRawToWs(outbound);

        ByteBuf data = Unpooled.wrappedBuffer("HelloWorld!".getBytes());
        assertEquals(1, data.refCnt());

        inbound.pipeline().addLast(proxy);
        inbound.writeInbound(data);

        BinaryWebSocketFrame frame = outbound.readOutbound();
        assertEquals(1, frame.refCnt());
        assertEquals(1, data.refCnt());

        inbound.close();
        outbound.close();
    }

    @Test
    public void testCaughtException() throws Exception {
        EmbeddedChannel inbound = new EmbeddedChannel(); // ByteBuf
        EmbeddedChannel outbound = new EmbeddedChannel(); // BinaryWebSocketFrame
        WsProxyRawToWs proxy = new WsProxyRawToWs(outbound);

        inbound.pipeline()
                .addLast(proxy)
                .fireExceptionCaught(new RuntimeException("Mock"));

        // New behavior: handler removes itself from pipeline to allow connection reuse
        // outbound channel should remain active (not closed)
        assertTrue("Output channel should remain active for connection pool reuse", outbound.isActive());
        // The proxy handler should be removed from pipeline
        assertNull("Handler should be removed from pipeline", inbound.pipeline().get(WsProxyRawToWs.class));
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

        inbound.pipeline().addLast(new WsProxyRawToWs(outbound));
        inbound.writeInbound(Unpooled.copiedBuffer("data", StandardCharsets.UTF_8));

        assertFalse("Source must stop reading while the destination is not writable",
                inbound.config().isAutoRead());
        verify(outbound).writeAndFlush(any(BinaryWebSocketFrame.class));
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

        inbound.pipeline().addLast(new WsProxyRawToWs(outbound));
        inbound.writeInbound(Unpooled.copiedBuffer("data", StandardCharsets.UTF_8));

        assertTrue("Source must keep reading while the destination is writable",
                inbound.config().isAutoRead());
    }

    @Test
    public void testDoesNotStayPausedWhenOutputBecomesWritableDuringPause() throws Exception {
        EmbeddedChannel inbound = new EmbeddedChannel();
        Channel outbound = mock(Channel.class);
        // Unwritable for the pause decision, writable again for the re-check after pausing
        when(outbound.isWritable()).thenReturn(false, true);
        when(outbound.writeAndFlush(any())).thenAnswer(invocation -> {
            ReferenceCountUtil.release(invocation.getArgument(0));
            return null;
        });

        inbound.pipeline().addLast(new WsProxyRawToWs(outbound));
        inbound.writeInbound(Unpooled.copiedBuffer("data", StandardCharsets.UTF_8));

        assertTrue("A destination that turned writable during the pause must not leave the source paused",
                inbound.config().isAutoRead());
    }
}
