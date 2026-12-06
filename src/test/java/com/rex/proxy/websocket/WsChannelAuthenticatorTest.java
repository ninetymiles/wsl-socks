package com.rex.proxy.websocket;

import com.google.gson.Gson;
import com.rex.proxy.websocket.control.ControlMessage;
import com.rex.proxy.websocket.control.WsProxyControlCodec;
import io.netty.channel.Channel;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.websocketx.TextWebSocketFrame;
import io.netty.util.concurrent.ImmediateEventExecutor;
import io.netty.util.concurrent.Promise;
import org.junit.After;
import org.junit.Test;

import java.lang.reflect.Method;
import java.util.Base64;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

/**
 * Test authorization of a freshly handshaken pooled WebSocket connection
 */
public class WsChannelAuthenticatorTest {

    private static final String SECRET = "test-secret";

    private EmbeddedChannel channel;
    private Promise<Channel> ready;
    private final Gson gson = new Gson();

    @After
    public void tearDown() {
        if (channel != null && channel.isOpen()) {
            channel.close();
        }
    }

    private void newChannel(String secret, int timeoutSeconds) {
        ready = ImmediateEventExecutor.INSTANCE.newPromise();
        channel = new EmbeddedChannel(
                new WsProxyControlCodec(),
                new WsChannelAuthenticator(ready, secret, timeoutSeconds));
    }

    private ControlMessage readOutbound() {
        TextWebSocketFrame frame = channel.readOutbound();
        if (frame == null) {
            return null;
        }
        ControlMessage msg = gson.fromJson(frame.text(), ControlMessage.class);
        frame.release();
        return msg;
    }

    private void writeInbound(ControlMessage msg) {
        channel.writeInbound(new TextWebSocketFrame(gson.toJson(msg)));
        channel.runPendingTasks();
    }

    private ControlMessage hello(String nonce64) {
        ControlMessage hello = new ControlMessage();
        hello.type = "hello";
        if (nonce64 != null) {
            hello.action = "hs256";
            hello.token = nonce64;
        }
        return hello;
    }

    @Test
    public void testAuthorizationSucceedsThenReady() {
        newChannel(SECRET, 0);

        // Must wait for hello before sending anything
        assertNull(readOutbound());
        assertFalse(ready.isDone());

        writeInbound(hello(Base64.getEncoder().encodeToString(new byte[32])));

        ControlMessage authorization = readOutbound();
        assertNotNull("Should send authorization after a hello with nonce", authorization);
        assertEquals("authorization", authorization.type);
        assertNotNull("Authorization should carry a token", authorization.token);
        assertFalse("Ready must wait for authorized", ready.isDone());

        ControlMessage authorized = new ControlMessage();
        authorized.type = "authorized";
        writeInbound(authorized);

        assertTrue("Ready after authorized", ready.isSuccess());
        assertNull("Authenticator must remove itself once ready",
                channel.pipeline().get(WsChannelAuthenticator.class));
    }

    @Test
    public void testHelloWithoutNonceIsReadyWithoutAuthorization() {
        newChannel(SECRET, 0);

        writeInbound(hello(null));

        assertTrue("Server without auth must not delay readiness", ready.isSuccess());
        assertNull("No authorization must be sent", readOutbound());
        assertNull("Authenticator must remove itself once ready",
                channel.pipeline().get(WsChannelAuthenticator.class));
    }

    @Test
    public void testNoSecretIsReadyWithoutWaiting() {
        newChannel(null, 0);

        assertTrue("Connection without auth is ready after handshake", ready.isSuccess());
        assertNull("No authorization must be sent", readOutbound());

        // A late hello must be harmless
        writeInbound(hello(null));
        assertNull(readOutbound());
    }

    @Test
    public void testRejectFailsReadyAndCloses() {
        newChannel(SECRET, 0);
        writeInbound(hello(Base64.getEncoder().encodeToString(new byte[32])));
        assertNotNull(readOutbound());

        ControlMessage reject = new ControlMessage();
        reject.type = "response";
        reject.action = "reject";
        writeInbound(reject);

        assertTrue("Reject must fail ready", ready.isDone() && !ready.isSuccess());
        assertFalse("Rejected connection must be closed", channel.isActive());
    }

    @Test
    public void testTimeoutFailsReadyAndCloses() throws Exception {
        newChannel(SECRET, 1);

        // EmbeddedEventLoop is package private, advance its clock through reflection
        Method advanceTimeBy = channel.eventLoop().getClass().getDeclaredMethod("advanceTimeBy", long.class);
        advanceTimeBy.setAccessible(true);
        advanceTimeBy.invoke(channel.eventLoop(), TimeUnit.SECONDS.toNanos(1));
        channel.runScheduledPendingTasks();

        assertTrue("Missing hello must fail ready after the timeout", ready.isDone() && !ready.isSuccess());
        assertFalse("Timed out connection must be closed", channel.isActive());
    }
}
