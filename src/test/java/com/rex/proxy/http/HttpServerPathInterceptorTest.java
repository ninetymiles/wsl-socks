package com.rex.proxy.http;

import com.google.gson.Gson;
import com.rex.proxy.WslLocal;
import com.rex.proxy.utils.EchoServer;
import com.rex.proxy.utils.TestPorts;
import com.rex.proxy.websocket.WebSocketChannelPoolManager;
import com.rex.proxy.websocket.WsProxyProtocol;
import com.rex.proxy.websocket.control.ControlMessage;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.codec.http.*;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okio.ByteString;
import org.junit.Assume;
import org.junit.Test;
import org.mockito.ArgumentCaptor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

public class HttpServerPathInterceptorTest {

    private static final Logger sLogger = LoggerFactory.getLogger(HttpServerPathInterceptorTest.class.getSimpleName());

    @Test
    public void testProxy() throws Exception {
        EchoServer.ChildListener listener = mock(EchoServer.ChildListener.class);
        EchoServer echo = new EchoServer();
        echo.setChildListener(listener);
        echo.start();
        sLogger.trace("Echo server: {}", echo.port());

        WslLocal.Configuration config = new WslLocal.Configuration();
        EventLoopGroup group = new NioEventLoopGroup();
        EmbeddedChannel channel = new EmbeddedChannel();
        channel.pipeline()
                .addLast(new HttpServerPathInterceptor(config).group(group));

        String url = "127.0.0.1:" + echo.port();
        FullHttpRequest request = new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.CONNECT, url);
        sLogger.trace("Send request to proxy server");
        channel.writeInbound(request);
        assertEquals(0, request.refCnt());
        verify(listener, timeout(3000)).onOpen(any());

        sLogger.trace("Read response from proxy server");
        FullHttpResponse response = channel.readOutbound();
        assertEquals(200, response.status().code());

        sLogger.trace("Send hello to echo server");
        channel.writeInbound(Unpooled.wrappedBuffer("HelloWorld!".getBytes(StandardCharsets.UTF_8)));
        verify(listener, timeout(3000)).onRead(any(), any());

        sLogger.trace("Read response from echo server");
        ByteBuf frame = channel.readOutbound();
        assertEquals("HelloWorld!", StandardCharsets.UTF_8
                .newDecoder()
                .decode(frame.nioBuffer())
                .toString());

        // Shutdown everything
        echo.stop();
    }

    @Test
    public void testAuthorization() throws Exception {
        EchoServer.ChildListener listener = mock(EchoServer.ChildListener.class);
        EchoServer echo = new EchoServer();
        echo.setChildListener(listener);
        echo.start();
        sLogger.trace("Echo server: {}", echo.port());

        WslLocal.Configuration config = new WslLocal.Configuration();
        config.authUser = "account";
        config.authPassword = "password";
        EventLoopGroup group = new NioEventLoopGroup();
        EmbeddedChannel channel = new EmbeddedChannel();
        channel.pipeline()
                .addLast(new HttpServerPathInterceptor(config).group(group));

        // Base64 of "account:password", fixed here so the test does not depend on the implementation
        String credential = "Basic YWNjb3VudDpwYXNzd29yZA==";
        String url = "127.0.0.1:" + echo.port();
        FullHttpRequest request = new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.CONNECT, url);
        request.headers().set(HttpHeaderNames.PROXY_AUTHORIZATION, credential);
        sLogger.trace("Send request to proxy server");
        channel.writeInbound(request);
        verify(listener, timeout(3000)).onOpen(any());

        sLogger.trace("Read response from proxy server");
        FullHttpResponse response = channel.readOutbound();
        assertEquals(200, response.status().code());

        // Shutdown everything
        echo.stop();
    }

    @Test
    public void testAuthorizationFailureDoesNotConnect() throws Exception {
        EchoServer.ChildListener listener = mock(EchoServer.ChildListener.class);
        EchoServer echo = new EchoServer();
        echo.setChildListener(listener);
        echo.start();

        WslLocal.Configuration config = new WslLocal.Configuration();
        config.authUser = "account";
        config.authPassword = "password";
        EventLoopGroup group = new NioEventLoopGroup();
        EmbeddedChannel channel = new EmbeddedChannel();
        try {
            channel.pipeline()
                    .addLast(new HttpServerPathInterceptor(config).group(group));

            FullHttpRequest request = new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.CONNECT,
                    "127.0.0.1:" + echo.port());
            request.headers().set(HttpHeaderNames.PROXY_AUTHORIZATION, "Basic invalid");
            channel.writeInbound(request);

            assertEquals(0, request.refCnt());
            FullHttpResponse response = channel.readOutbound();
            assertEquals(407, response.status().code());
            assertEquals("0", response.headers().get(HttpHeaderNames.CONTENT_LENGTH));

            // A rejected request must not open a target connection
            verify(listener, after(500).never()).onOpen(any());
        } finally {
            channel.close();
            group.shutdownGracefully();
            echo.stop();
        }
    }

    @Test
    public void testConnectFailureUsesCapturedValues() throws Exception {
        int closedPort;
        try (ServerSocket socket = new ServerSocket(0)) {
            closedPort = socket.getLocalPort();
        }

        WslLocal.Configuration config = new WslLocal.Configuration();
        EventLoopGroup group = new NioEventLoopGroup();
        CountDownLatch responseWritten = new CountDownLatch(1);
        EmbeddedChannel channel = new EmbeddedChannel();
        try {
            channel.pipeline()
                    .addLast(new ChannelOutboundHandlerAdapter() {
                        @Override
                        public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) {
                            // Count down after the write is recorded, so readOutbound() cannot race it
                            ctx.write(msg, promise).addListener(future -> responseWritten.countDown());
                        }
                    })
                    .addLast(new HttpServerPathInterceptor(config).group(group));

            FullHttpRequest request = new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.CONNECT,
                    "127.0.0.1:" + closedPort);
            sLogger.trace("Send request to unreachable target");
            channel.writeInbound(request);
            assertEquals(0, request.refCnt());

            assertTrue("No response written by the failure branch", responseWritten.await(3, TimeUnit.SECONDS));
            FullHttpResponse response = channel.readOutbound();
            assertEquals(406, response.status().code());
        } finally {
            channel.close();
            group.shutdownGracefully();
        }
    }

    @Test
    public void testBridgeWebsocket() throws Exception {
        Gson gson = new Gson();
        WebSocketListener listener = mock(WebSocketListener.class);
        MockWebServer server = new MockWebServer();
        server.enqueue(new MockResponse()
                .withWebSocketUpgrade(listener)
                .setHeader("Sec-WebSocket-Protocol", WsProxyProtocol.SUB_PROTOCOL));
        server.start();
        sLogger.trace("MockServer: {}", server.url("/"));

        WslLocal.Configuration config = new WslLocal.Configuration();
        config.proxyUri = new URI("ws://localhost:" + server.getPort());
        EventLoopGroup group = new NioEventLoopGroup();
        WebSocketChannelPoolManager.getInstance().init(config, group);
        try {
            EmbeddedChannel channel = new EmbeddedChannel();
            CountDownLatch responseWritten = new CountDownLatch(1);
            channel.pipeline()
                    .addLast(new ChannelOutboundHandlerAdapter() {
                        @Override
                        public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) {
                            ctx.write(msg, promise).addListener(future -> responseWritten.countDown());
                        }
                    })
                    .addLast(new HttpServerPathInterceptor(config).group(group));

            String targetHost = "some.host";
            int targetPort = 12345;
            FullHttpRequest request = new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.CONNECT, targetHost + ":" + targetPort);
            request.headers().set("HOST", targetHost);
            sLogger.trace("Send request to proxy server");
            channel.writeInbound(request);

            ArgumentCaptor<WebSocket> ws = ArgumentCaptor.forClass(WebSocket.class);
            verify(listener, timeout(10000)).onOpen(ws.capture(), any());

            // WslServer handshake without auth
            ControlMessage msg = new ControlMessage();
            msg.type = "hello";
            ws.getValue().send(gson.toJson(msg));

            // WslLocal request tunnel to target address
            ArgumentCaptor<String> ack = ArgumentCaptor.forClass(String.class);
            verify(listener, timeout(10000)).onMessage(any(), ack.capture());
            msg = gson.fromJson(ack.getAllValues().get(0), ControlMessage.class);
            assertEquals("request", msg.type);
            assertEquals("connect", msg.action);
            assertEquals(targetHost, msg.address);
            assertEquals(Integer.valueOf(targetPort), msg.port);

            // WslServer accept the request to allow WslLocal set up the bridge
            msg = new ControlMessage();
            msg.type = "response";
            msg.action = "success";
            ws.getValue().send(gson.toJson(msg));

            assertTrue("Proxy must answer after the tunnel is ready",
                    responseWritten.await(5, TimeUnit.SECONDS));
            sLogger.trace("Read response from proxy server");
            FullHttpResponse response = channel.readOutbound();
            assertEquals(200, response.status().code());

            // Raw bytes from the client become binary frames on the tunnel
            channel.writeInbound(Unpooled.copiedBuffer("Hello", StandardCharsets.UTF_8));
            verify(listener, timeout(5000)).onMessage(any(), eq(ByteString.encodeUtf8("Hello")));

            // Binary frames from the tunnel are written back to the raw client socket
            ws.getValue().send(ByteString.encodeUtf8("World"));
            ByteBuf received = awaitOutbound(channel, 5000);
            assertNotNull("Tunnel data must reach the raw client", received);
            assertEquals("World", received.toString(StandardCharsets.UTF_8));
            received.release();
        } finally {
            WebSocketChannelPoolManager.getInstance().shutdown();
            group.shutdownGracefully();

            // Shutdown everything
            server.close();
        }
    }

    @Test
    public void testAuthorizationSchemeIsCaseInsensitive() throws Exception {
        EchoServer.ChildListener listener = mock(EchoServer.ChildListener.class);
        EchoServer echo = new EchoServer();
        echo.setChildListener(listener);
        echo.start();
        WslLocal.Configuration config = new WslLocal.Configuration();
        config.authUser = "account";
        config.authPassword = "password";
        EventLoopGroup group = new NioEventLoopGroup();
        EmbeddedChannel channel = new EmbeddedChannel();
        try {
            channel.pipeline().addLast(new HttpServerPathInterceptor(config).group(group));

            FullHttpRequest request = new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.CONNECT,
                    "127.0.0.1:" + echo.port());
            request.headers().set(HttpHeaderNames.PROXY_AUTHORIZATION, "basic YWNjb3VudDpwYXNzd29yZA==");
            channel.writeInbound(request);

            verify(listener, timeout(3000)).onOpen(any());
            FullHttpResponse response = channel.readOutbound();
            assertEquals(200, response.status().code());
        } finally {
            channel.close();
            group.shutdownGracefully();
            echo.stop();
        }
    }

    @Test
    public void testSingleCredentialDisablesAuthentication() throws Exception {
        EchoServer echo = new EchoServer().start();
        WslLocal.Configuration config = new WslLocal.Configuration();
        config.authUser = "account"; // password intentionally missing, credentials work as a pair
        EventLoopGroup group = new NioEventLoopGroup();
        EmbeddedChannel channel = new EmbeddedChannel();
        try {
            channel.pipeline().addLast(new HttpServerPathInterceptor(config).group(group));
            channel.writeInbound(new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.CONNECT,
                    "127.0.0.1:" + echo.port()));

            Object response = awaitOutboundMessage(channel, 5000);
            assertNotNull(response);
            assertEquals("A single configured credential must not require Proxy-Authorization", 200,
                    ((FullHttpResponse) response).status().code());
        } finally {
            channel.close();
            group.shutdownGracefully();
            echo.stop();
        }
    }

    @Test
    public void testAuthorizationTokenIsCaseSensitive() {
        EmbeddedChannel channel = new EmbeddedChannel(new HttpServerPathInterceptor(authConfig()));
        try {
            FullHttpRequest request = new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.CONNECT,
                    "127.0.0.1:" + TestPorts.freePort());
            // Same letters as the valid token, different case: Base64 is case sensitive
            request.headers().set(HttpHeaderNames.PROXY_AUTHORIZATION, "Basic ywnjbgvuddpwyxnzd29yza==");
            channel.writeInbound(request);

            FullHttpResponse response = channel.readOutbound();
            assertEquals(407, response.status().code());
            assertEquals("Basic realm=\"wsl-socks\"", response.headers().get(HttpHeaderNames.PROXY_AUTHENTICATE));
        } finally {
            channel.close();
        }
    }

    @Test
    public void testAuthorizationMissingHeaderIsChallenged() {
        EmbeddedChannel channel = new EmbeddedChannel(new HttpServerPathInterceptor(authConfig()));
        try {
            FullHttpRequest request = new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.CONNECT,
                    "127.0.0.1:" + TestPorts.freePort());
            channel.writeInbound(request);

            FullHttpResponse response = channel.readOutbound();
            assertEquals(407, response.status().code());
            assertEquals("Basic realm=\"wsl-socks\"", response.headers().get(HttpHeaderNames.PROXY_AUTHENTICATE));
        } finally {
            channel.close();
        }
    }

    @Test
    public void testMalformedAuthorizationHeaderIsRejected() {
        EmbeddedChannel channel = new EmbeddedChannel(new HttpServerPathInterceptor(authConfig()));
        try {
            FullHttpRequest request = new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.CONNECT,
                    "127.0.0.1:" + TestPorts.freePort());
            request.headers().set(HttpHeaderNames.PROXY_AUTHORIZATION, "BasicNoSpace");
            channel.writeInbound(request);

            FullHttpResponse response = channel.readOutbound();
            assertEquals(407, response.status().code());
        } finally {
            channel.close();
        }
    }

    @Test
    public void testNonConnectMethodNotAllowed() {
        EmbeddedChannel channel = new EmbeddedChannel(new HttpServerPathInterceptor(new WslLocal.Configuration()));
        try {
            channel.writeInbound(new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "http://localhost/"));

            FullHttpResponse response = channel.readOutbound();
            assertEquals(405, response.status().code());
            assertEquals("0", response.headers().get(HttpHeaderNames.CONTENT_LENGTH));
        } finally {
            channel.close();
        }
    }

    @Test
    public void testBadRequestForInvalidAuthorities() {
        String[] uris = {
                "127.0.0.1",              // no port
                "127.0.0.1:abc",          // non numeric port
                "127.0.0.1:0",            // out of range
                "127.0.0.1:70000",        // out of range
                "127.0.0.1:99999999999",  // int overflow
                "127.0.0.1:443/path",     // not a bare authority
                "[::1:443",               // unclosed IPv6 literal
        };
        for (String uri : uris) {
            EmbeddedChannel channel = new EmbeddedChannel(new HttpServerPathInterceptor(new WslLocal.Configuration()));
            try {
                channel.writeInbound(new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.CONNECT, uri));

                FullHttpResponse response = channel.readOutbound();
                assertNotNull("No response for " + uri, response);
                assertEquals(uri, 400, response.status().code());
                assertEquals(uri, "0", response.headers().get(HttpHeaderNames.CONTENT_LENGTH));
            } finally {
                channel.close();
            }
        }
    }

    @Test
    public void testIpv6TunnelAddressHasNoBrackets() throws Exception {
        Gson gson = new Gson();
        WebSocketListener listener = mock(WebSocketListener.class);
        MockWebServer server = new MockWebServer();
        server.enqueue(new MockResponse()
                .withWebSocketUpgrade(listener)
                .setHeader("Sec-WebSocket-Protocol", WsProxyProtocol.SUB_PROTOCOL));
        server.start();

        WslLocal.Configuration config = new WslLocal.Configuration();
        config.proxyUri = new URI("ws://localhost:" + server.getPort());
        EventLoopGroup group = new NioEventLoopGroup();
        WebSocketChannelPoolManager.getInstance().init(config, group);
        EmbeddedChannel channel = new EmbeddedChannel();
        try {
            channel.pipeline().addLast(new HttpServerPathInterceptor(config).group(group));
            channel.writeInbound(new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.CONNECT, "[::1]:8443"));

            ArgumentCaptor<WebSocket> ws = ArgumentCaptor.forClass(WebSocket.class);
            verify(listener, timeout(10000)).onOpen(ws.capture(), any());

            ArgumentCaptor<String> message = ArgumentCaptor.forClass(String.class);
            verify(listener, timeout(10000)).onMessage(any(), message.capture());
            ControlMessage msg = gson.fromJson(message.getValue(), ControlMessage.class);
            assertEquals("::1", msg.address);
            assertEquals(Integer.valueOf(8443), msg.port);
        } finally {
            channel.close();
            WebSocketChannelPoolManager.getInstance().shutdown();
            group.shutdownGracefully();
            server.close();
        }
    }

    @Test
    public void testIpv6DirectTunnelForwardsData() throws Exception {
        ServerSocket echoServer;
        try {
            // IPv6 only loopback listener, mirrors what an IPv6 only deployment looks like
            echoServer = new ServerSocket(0, 50, InetAddress.getByName("::1"));
        } catch (IOException ex) {
            Assume.assumeNoException("IPv6 loopback is not available", ex);
            return;
        }

        Thread echo = new Thread(() -> {
            try (Socket socket = echoServer.accept();
                 InputStream in = socket.getInputStream();
                 OutputStream out = socket.getOutputStream()) {
                byte[] buffer = new byte[1024];
                int read;
                while ((read = in.read(buffer)) != -1) {
                    out.write(buffer, 0, read);
                    out.flush();
                }
            } catch (IOException ex) {
                // The proxy closes the connection when the test finishes
            }
        }, "ipv6-echo");
        echo.setDaemon(true);
        echo.start();

        EventLoopGroup group = new NioEventLoopGroup();
        EmbeddedChannel channel = new EmbeddedChannel();
        try {
            channel.pipeline().addLast(new HttpServerPathInterceptor(new WslLocal.Configuration()).group(group));
            channel.writeInbound(new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.CONNECT,
                    "[::1]:" + echoServer.getLocalPort()));

            Object response = awaitOutboundMessage(channel, 5000);
            assertNotNull("No response for the IPv6 target", response);
            assertEquals("IPv6 direct tunnel must be established", 200,
                    ((FullHttpResponse) response).status().code());

            channel.writeInbound(Unpooled.copiedBuffer("Hello6", StandardCharsets.UTF_8));
            ByteBuf echoed = awaitOutbound(channel, 5000);
            assertNotNull("IPv6 direct tunnel must forward data", echoed);
            assertEquals("Hello6", echoed.toString(StandardCharsets.UTF_8));
            echoed.release();
        } finally {
            channel.close();
            group.shutdownGracefully();
            echoServer.close();
        }
    }

    @Test
    public void testTunnelFailureResponse() throws Exception {
        MockWebServer server = new MockWebServer();
        server.enqueue(new MockResponse()
                .withWebSocketUpgrade(new WebSocketListener() {
                    @Override
                    public void onMessage(WebSocket webSocket, String text) {
                        webSocket.send("{\"type\":\"response\",\"action\":\"failure\"}");
                    }
                })
                .setHeader("Sec-WebSocket-Protocol", WsProxyProtocol.SUB_PROTOCOL));
        server.start();

        WslLocal.Configuration config = new WslLocal.Configuration();
        config.proxyUri = new URI("ws://localhost:" + server.getPort());
        EventLoopGroup group = new NioEventLoopGroup();
        WebSocketChannelPoolManager.getInstance().init(config, group);
        EmbeddedChannel channel = new EmbeddedChannel();
        CountDownLatch responseWritten = new CountDownLatch(1);
        try {
            channel.pipeline()
                    .addLast(new ChannelOutboundHandlerAdapter() {
                        @Override
                        public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) {
                            ctx.write(msg, promise).addListener(future -> responseWritten.countDown());
                        }
                    })
                    .addLast(new HttpServerPathInterceptor(config).group(group));

            channel.writeInbound(new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.CONNECT, "some.host:12345"));

            assertTrue("Tunnel failure must be reported", responseWritten.await(10, TimeUnit.SECONDS));
            FullHttpResponse response = channel.readOutbound();
            assertEquals(406, response.status().code());
        } finally {
            channel.close();
            WebSocketChannelPoolManager.getInstance().shutdown();
            group.shutdownGracefully();
            server.close();
        }
    }

    @Test
    public void testHandshakeReadTimeoutClosesIdleConnection() throws Exception {
        EventLoopGroup group = new NioEventLoopGroup(1);
        Channel server = null;
        try {
            server = new ServerBootstrap()
                    .group(group)
                    .channel(NioServerSocketChannel.class)
                    .childHandler(new HttpServerInitializer(new WslLocal.Configuration(), null, 1))
                    .bind("127.0.0.1", 0)
                    .sync()
                    .channel();

            int port = ((InetSocketAddress) server.localAddress()).getPort();
            Socket socket = new Socket();
            try {
                socket.connect(new InetSocketAddress("127.0.0.1", port), 3000);
                socket.setSoTimeout(5000);
                assertEquals("An idle handshake must be closed by the read timeout", -1,
                        socket.getInputStream().read());
            } finally {
                socket.close();
            }
        } finally {
            if (server != null) {
                server.close().syncUninterruptibly();
            }
            group.shutdownGracefully();
        }
    }

    @Test
    public void testReadTimeoutIsRemovedAfterTunnelEstablished() throws Exception {
        EchoServer echo = new EchoServer().start();
        EventLoopGroup group = new NioEventLoopGroup(1);
        Channel server = null;
        Socket client = new Socket();
        try {
            server = new ServerBootstrap()
                    .group(group)
                    .channel(NioServerSocketChannel.class)
                    .childHandler(new HttpServerInitializer(new WslLocal.Configuration(), null, 1))
                    .bind("127.0.0.1", 0)
                    .sync()
                    .channel();

            int port = ((InetSocketAddress) server.localAddress()).getPort();
            client.connect(new InetSocketAddress("127.0.0.1", port), 3000);
            client.setSoTimeout(5000);

            DataOutputStream out = new DataOutputStream(client.getOutputStream());
            BufferedReader in = new BufferedReader(new InputStreamReader(client.getInputStream()));
            out.write(("CONNECT 127.0.0.1:" + echo.port() + " HTTP/1.1\r\n").getBytes(StandardCharsets.UTF_8));
            out.write("Host: 127.0.0.1\r\n\r\n".getBytes(StandardCharsets.UTF_8));
            out.flush();

            String statusLine = in.readLine();
            assertNotNull(statusLine);
            assertTrue(statusLine, statusLine.contains("200"));
            String line;
            do {
                line = in.readLine();
            } while (line != null && !line.isEmpty());

            // Wait past the handshake timeout: an established tunnel must not be idle closed
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1500));

            out.write("Ping\r\n".getBytes(StandardCharsets.UTF_8));
            out.flush();
            assertEquals("Ping", in.readLine());
        } finally {
            client.close();
            if (server != null) {
                server.close().syncUninterruptibly();
            }
            group.shutdownGracefully();
            echo.stop();
        }
    }

    private static WslLocal.Configuration authConfig() {
        WslLocal.Configuration config = new WslLocal.Configuration();
        config.authUser = "account";
        config.authPassword = "password";
        return config;
    }

    private static ByteBuf awaitOutbound(EmbeddedChannel channel, long millis) {
        return (ByteBuf) awaitOutboundMessage(channel, millis);
    }

    private static Object awaitOutboundMessage(EmbeddedChannel channel, long millis) {
        long deadline = System.currentTimeMillis() + millis;
        while (System.currentTimeMillis() < deadline) {
            Object msg = channel.readOutbound();
            if (msg != null) {
                return msg;
            }
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(10));
        }
        return channel.readOutbound();
    }

    @Test
    public void testRegexConnect() {
        Pattern pattern = Pattern.compile(HttpServerPathInterceptor.REGEX_CONNECT);
        Matcher matcher = pattern.matcher("127.0.0.1:443");
        assertTrue(matcher.find());
        assertEquals("127.0.0.1", matcher.group(1));
        assertEquals("443", matcher.group(2));

        matcher = pattern.matcher("server.example.com:443");
        assertTrue(matcher.find());
        assertEquals("server.example.com", matcher.group(1));
        assertEquals("443", matcher.group(2));

//        // HttpURLConnection will use legacy GET/POST instead CONNECT tunnel
//        matcher = pattern.matcher("http://localhost:2000/info");
//        assertTrue(matcher.find());
//        assertEquals("localhost", matcher.group(1));
//        assertEquals("2000", matcher.group(2));
    }
}