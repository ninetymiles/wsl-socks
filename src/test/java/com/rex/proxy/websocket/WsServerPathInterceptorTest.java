package com.rex.proxy.websocket;

import com.rex.proxy.WslServer;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaderValues;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpServerCodec;
import io.netty.handler.codec.http.HttpVersion;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

public class WsServerPathInterceptorTest {

    @Test
    public void testMissingSubProtocolRejected() {
        assertRejected(null);
    }

    @Test
    public void testWrongSubProtocolRejected() {
        assertRejected("other.protocol");
    }

    @Test
    public void testProxySubProtocolAccepted() {
        NioEventLoopGroup group = new NioEventLoopGroup(1);
        EmbeddedChannel channel = null;
        try {
            // HttpServerCodec mirrors the production pipeline and lets the handshaker
            // install the WebSocket encoder/decoder
            channel = new EmbeddedChannel(new HttpServerCodec(),
                    new WsServerPathInterceptor(group, new WslServer.Configuration()));
            // A comma separated value proves every offered protocol is inspected
            channel.writeInbound(upgradeRequest("other.protocol, " + WsProxyProtocol.SUB_PROTOCOL));

            assertTrue("WebSocket should stay open", channel.isActive());
            assertNotNull("Control handler should be installed", channel.pipeline().get(WsProxyControlHandler.class));
        } finally {
            if (channel != null) {
                channel.finishAndReleaseAll();
            }
            group.shutdownGracefully();
        }
    }

    @Test
    public void testInvalidPathNotFoundCarriesNoBody() {
        NioEventLoopGroup group = new NioEventLoopGroup(1);
        EmbeddedChannel channel = null;
        try {
            WslServer.Configuration config = new WslServer.Configuration();
            config.proxyPath = "/ws";
            channel = new EmbeddedChannel(new WsServerPathInterceptor(group, config));
            channel.writeInbound(upgradeRequest(WsProxyProtocol.SUB_PROTOCOL));
            channel.runPendingTasks();

            Object out = channel.readOutbound();
            assertTrue("Expected an HTTP error response", out instanceof FullHttpResponse);
            FullHttpResponse response = (FullHttpResponse) out;
            assertEquals(HttpResponseStatus.NOT_FOUND, response.status());
            assertEquals("0", response.headers().get(HttpHeaderNames.CONTENT_LENGTH));
            response.release();
        } finally {
            if (channel != null) {
                channel.finishAndReleaseAll();
            }
            group.shutdownGracefully();
        }
    }

    private static void assertRejected(String subProtocol) {
        NioEventLoopGroup group = new NioEventLoopGroup(1);
        EmbeddedChannel channel = null;
        try {
            channel = new EmbeddedChannel(new WsServerPathInterceptor(group, new WslServer.Configuration()));
            channel.writeInbound(upgradeRequest(subProtocol));
            channel.runPendingTasks();

            Object out = channel.readOutbound();
            assertTrue("Expected an HTTP error response", out instanceof FullHttpResponse);
            FullHttpResponse response = (FullHttpResponse) out;
            assertEquals(HttpResponseStatus.BAD_REQUEST, response.status());
            assertEquals("0", response.headers().get(HttpHeaderNames.CONTENT_LENGTH));
            response.release();

            channel.runPendingTasks();
            assertFalse("Channel should be closed after rejecting the handshake", channel.isActive());
        } finally {
            if (channel != null) {
                channel.finishAndReleaseAll();
            }
            group.shutdownGracefully();
        }
    }

    private static FullHttpRequest upgradeRequest(String subProtocol) {
        FullHttpRequest request = new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "/");
        request.headers().set(HttpHeaderNames.HOST, "127.0.0.1");
        request.headers().set(HttpHeaderNames.UPGRADE, HttpHeaderValues.WEBSOCKET);
        request.headers().set(HttpHeaderNames.CONNECTION, HttpHeaderValues.UPGRADE);
        request.headers().set(HttpHeaderNames.SEC_WEBSOCKET_KEY, "dGhlIHNhbXBsZSBub25jZQ==");
        request.headers().set(HttpHeaderNames.SEC_WEBSOCKET_VERSION, "13");
        if (subProtocol != null) {
            request.headers().set(HttpHeaderNames.SEC_WEBSOCKET_PROTOCOL, subProtocol);
        }
        return request;
    }
}
