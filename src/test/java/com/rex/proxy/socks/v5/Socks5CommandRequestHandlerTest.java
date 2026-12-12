package com.rex.proxy.socks.v5;

import com.rex.proxy.WslLocal;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.handler.codec.socksx.v5.*;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.DatagramSocket;
import java.net.ServerSocket;
import java.net.SocketException;
import java.net.URI;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;

public class Socks5CommandRequestHandlerTest {

    private final Logger mLogger = LoggerFactory.getLogger(Socks5CommandRequestHandlerTest.class.getSimpleName());

    @Test
    public void testConnectDirectSuccess() throws Exception {
        MockWebServer server = new MockWebServer();
        server.enqueue(new MockResponse().setResponseCode(200).setBody("HelloWorld!"));
        server.start();
        mLogger.debug("Mock server [{}:{}]", server.getHostName(), server.getPort());

        EventLoopGroup group = new NioEventLoopGroup();

        EmbeddedChannel channel = new EmbeddedChannel();
        channel.pipeline().addLast(new Socks5CommandRequestHandler(new WslLocal.Configuration()).eventLoop(group.next()));
        channel.writeInbound(new DefaultSocks5CommandRequest(Socks5CommandType.CONNECT,
                Socks5AddressType.IPv4,
                "127.0.0.1",
                server.getPort()));

        DefaultSocks5CommandResponse response = awaitOutbound(channel, 5000);
        assertNotNull(response);
        assertEquals(Socks5CommandStatus.SUCCESS, response.status());

        server.close();
    }

    @Test
    public void testConnectDirectFailed() throws Exception {
        EventLoopGroup group = new NioEventLoopGroup();

        EmbeddedChannel channel = new EmbeddedChannel();
        channel.pipeline().addLast(new Socks5CommandRequestHandler(new WslLocal.Configuration()).eventLoop(group.next()));
        channel.writeInbound(new DefaultSocks5CommandRequest(Socks5CommandType.CONNECT,
                Socks5AddressType.IPv4,
                "127.0.0.1",
                7777));

        DefaultSocks5CommandResponse response = awaitOutbound(channel, 5000);
        assertNotNull(response);
        assertEquals(Socks5CommandStatus.FAILURE, response.status());
    }

    @Test
    public void testTunnelModeRejectsBind() throws Exception {
        EventLoopGroup group = new NioEventLoopGroup();
        EmbeddedChannel channel = new EmbeddedChannel();
        try {
            WslLocal.Configuration config = new WslLocal.Configuration();
            config.proxyUri = new URI("ws://127.0.0.1:1");
            channel.pipeline().addLast(new Socks5CommandRequestHandler(config).eventLoop(group.next()));
            channel.writeInbound(new DefaultSocks5CommandRequest(Socks5CommandType.BIND,
                    Socks5AddressType.IPv4, "0.0.0.0", 0));

            DefaultSocks5CommandResponse response = awaitOutbound(channel, 5000);
            assertNotNull(response);
            assertEquals(Socks5CommandStatus.COMMAND_UNSUPPORTED, response.status());
            channel.runPendingTasks();
            assertFalse("Tunnel mode BIND must close the connection", channel.isActive());
        } finally {
            channel.close();
            group.shutdownGracefully();
        }
    }

    @Test
    public void testTunnelModeRejectsUdpAssociate() throws Exception {
        EventLoopGroup group = new NioEventLoopGroup();
        EmbeddedChannel channel = new EmbeddedChannel();
        try {
            WslLocal.Configuration config = new WslLocal.Configuration();
            config.proxyUri = new URI("ws://127.0.0.1:1");
            channel.pipeline().addLast(new Socks5CommandRequestHandler(config).eventLoop(group.next()));
            channel.writeInbound(new DefaultSocks5CommandRequest(Socks5CommandType.UDP_ASSOCIATE,
                    Socks5AddressType.IPv4, "0.0.0.0", 0));

            DefaultSocks5CommandResponse response = awaitOutbound(channel, 5000);
            assertNotNull(response);
            assertEquals(Socks5CommandStatus.COMMAND_UNSUPPORTED, response.status());
            channel.runPendingTasks();
            assertFalse("Tunnel mode UDP ASSOCIATE must close the connection", channel.isActive());
        } finally {
            channel.close();
            group.shutdownGracefully();
        }
    }

    @Test
    public void testBind() throws Exception {
        EventLoopGroup group = new NioEventLoopGroup();

        EmbeddedChannel channel = new EmbeddedChannel();
        channel.pipeline().addLast(new Socks5CommandRequestHandler(new WslLocal.Configuration()).eventLoop(group.next()));
        channel.writeInbound(new DefaultSocks5CommandRequest(Socks5CommandType.BIND,
                Socks5AddressType.IPv4,
                "0.0.0.0",
                0));

        DefaultSocks5CommandResponse response = awaitOutbound(channel, 5000);
        assertNotNull(response);
        assertEquals(Socks5CommandStatus.SUCCESS, response.status());

        SocketException expect = null;
        try {
            ServerSocket server = new ServerSocket(response.bndPort());
            server.close();
        } catch (SocketException ex) {
            // Failed to bind port will throw SocketException
            expect = ex;
        }
        assertNotNull(expect);
    }

    @Test
    public void testUdpAssociate() throws Exception {
        EventLoopGroup group = new NioEventLoopGroup();

        EmbeddedChannel channel = new EmbeddedChannel();
        channel.pipeline()
                .addLast(new Socks5CommandRequestHandler(new WslLocal.Configuration()).eventLoop(group.next()));
        channel.writeInbound(new DefaultSocks5CommandRequest(Socks5CommandType.UDP_ASSOCIATE,
                Socks5AddressType.IPv4,
                "0.0.0.0",
                0));

        DefaultSocks5CommandResponse response = awaitOutbound(channel, 5000);
        assertNotNull(response);
        assertEquals(Socks5CommandStatus.SUCCESS, response.status());
        //mLogger.debug("response:{}", response);

        SocketException expect = null;
        try {
            DatagramSocket socket = new DatagramSocket(response.bndPort());
            socket.close();
        } catch (SocketException ex) {
            // Failed to bind port will throw SocketException
            expect = ex;
        }
        assertNotNull(expect);
    }

    @Test
    public void testUdpAssociateAbort() throws Exception {
        // When TCP control channel disconnected, should also abort the udp binding
        EventLoopGroup group = new NioEventLoopGroup();

        EmbeddedChannel channel = new EmbeddedChannel();
        channel.pipeline()
                .addLast(new Socks5CommandRequestHandler(new WslLocal.Configuration()).eventLoop(group.next()));
        channel.writeInbound(new DefaultSocks5CommandRequest(Socks5CommandType.UDP_ASSOCIATE,
                Socks5AddressType.IPv4,
                "0.0.0.0",
                0));
        DefaultSocks5CommandResponse response = awaitOutbound(channel, 5000);
        assertNotNull(response);
        //mLogger.debug("response={}", response);
        assertEquals(Socks5CommandStatus.SUCCESS, response.status());

        channel.close().sync();

        // Check the port becomes free once the abort released the UDP socket
        DatagramSocket socket = null;
        long deadline = System.currentTimeMillis() + 5000;
        while (socket == null && System.currentTimeMillis() < deadline) {
            try {
                socket = new DatagramSocket(response.bndPort());
            } catch (SocketException ex) {
                // Failed to bind port will throw SocketException
                mLogger.warn("Failed to bind port - {}", ex.getMessage());
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(10));
            }
        }
        assertNotNull(socket);
        socket.close();
    }

    /**
     * Poll the embedded channel outbound queue until a response is written or the deadline passes.
     */
    @SuppressWarnings("unchecked")
    private static <T> T awaitOutbound(EmbeddedChannel channel, long timeoutMillis) {
        long deadline = System.currentTimeMillis() + timeoutMillis;
        while (System.currentTimeMillis() < deadline) {
            Object msg = channel.readOutbound();
            if (msg != null) {
                return (T) msg;
            }
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(5));
        }
        return null;
    }
}
