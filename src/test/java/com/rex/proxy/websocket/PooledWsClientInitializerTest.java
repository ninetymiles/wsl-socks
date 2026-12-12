package com.rex.proxy.websocket;

import com.rex.proxy.WslLocal;
import io.netty.handler.ssl.SslContext;
import org.junit.Test;

import java.net.URI;

import javax.net.ssl.SSLException;

import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;

public class PooledWsClientInitializerTest {

    @Test
    public void testOmittedProxyCertVerifyDoesNotThrow() {
        WslLocal.Configuration config = new WslLocal.Configuration();
        config.proxyUri = URI.create("wss://127.0.0.1:443/");
        // proxyCertVerify stays null when the config file omits it
        assertNull(config.proxyCertVerify);

        // Must not NPE, the missing value defaults to verifying the server certificate
        new PooledWsClientInitializer(config.proxyUri, config.proxyUid, config.proxyCertVerify);
    }

    @Test
    public void testSslFailureDoesNotFallBackToPlaintext() {
        WslLocal.Configuration config = new WslLocal.Configuration();
        config.proxyUri = URI.create("wss://127.0.0.1:443/");

        // A failed SSL context must fail the initializer instead of leaving mSslContext null,
        // which would silently configure a plaintext pipeline for a wss target.
        assertThrows(IllegalStateException.class,
                () -> new PooledWsClientInitializer(config.proxyUri, config.proxyUid, config.proxyCertVerify) {
            @Override
            SslContext buildSslContext() throws SSLException {
                throw new SSLException("broken ssl");
            }
        });
    }
}
