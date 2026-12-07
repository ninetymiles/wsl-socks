package com.rex.proxy.websocket;

import com.rex.proxy.WslLocal;
import org.junit.Test;

import java.net.URI;

import static org.junit.Assert.assertNull;

public class PooledWsClientInitializerTest {

    @Test
    public void testOmittedProxyCertVerifyDoesNotThrow() {
        WslLocal.Configuration config = new WslLocal.Configuration();
        config.proxyUri = URI.create("wss://127.0.0.1:443/");
        // proxyCertVerify stays null when the config file omits it
        assertNull(config.proxyCertVerify);

        // Must not NPE, the missing value defaults to verifying the server certificate
        new PooledWsClientInitializer(config);
    }
}
