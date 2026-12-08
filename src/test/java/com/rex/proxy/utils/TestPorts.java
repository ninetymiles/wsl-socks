package com.rex.proxy.utils;

import java.io.IOException;
import java.net.ServerSocket;

/**
 * Allocates a temporary local port for tests instead of relying on a fixed number.
 */
public final class TestPorts {

    private TestPorts() {
    }

    /**
     * Return a port that is free at call time; bind it again with port 0 or reuse this value.
     */
    public static int freePort() {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        } catch (IOException ex) {
            throw new IllegalStateException("Failed to allocate a free port", ex);
        }
    }
}
