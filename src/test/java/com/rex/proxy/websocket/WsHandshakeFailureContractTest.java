package com.rex.proxy.websocket;

import com.rex.proxy.WslLocal;
import com.rex.proxy.utils.TestPorts;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.After;
import org.junit.Test;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.URI;
import java.time.Duration;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.fail;

/**
 * Contract of the local proxy when the WebSocket handshake never upgrades.
 */
public class WsHandshakeFailureContractTest {

    private MockWebServer mServer;
    private WslLocal mLocal;

    @After
    public void tearDown() throws IOException {
        if (mLocal != null) {
            mLocal.stop();
        }
        if (mServer != null) {
            mServer.shutdown();
        }
    }

    @Test
    public void testServerReturns404FailsClient() throws Exception {
        assertHandshakeFailure(new MockResponse().setResponseCode(404));
    }

    @Test
    public void testServerReturnsNonUpgradeResponseFailsClient() throws Exception {
        assertHandshakeFailure(new MockResponse().setResponseCode(200).setBody("not a websocket"));
    }

    private void assertHandshakeFailure(MockResponse response) throws Exception {
        mServer = new MockWebServer();
        mServer.enqueue(response);
        mServer.start();

        WslLocal.Configuration config = new WslLocal.Configuration();
        config.bindAddress = "127.0.0.1";
        config.bindPort = 0;
        config.proxyUri = new URI("ws://127.0.0.1:" + mServer.getPort() + "/");
        mLocal = new WslLocal().config(config).start();

        OkHttpClient client = new OkHttpClient.Builder()
                .proxy(new Proxy(Proxy.Type.SOCKS, new InetSocketAddress("127.0.0.1", mLocal.port())))
                .callTimeout(Duration.ofSeconds(5))
                .build();
        Request request = new Request.Builder()
                .url("http://127.0.0.1:" + TestPorts.freePort() + "/")
                .build();

        try {
            client.newCall(request).execute();
            fail("A failed WebSocket handshake must fail the inbound request");
        } catch (IOException expected) {
            assertFalse("The local proxy must report a failure instead of waiting for the call timeout",
                    expected instanceof InterruptedIOException);
        }
    }
}
