package com.rex.proxy.websocket;

/**
 * Protocol constants shared by the WebSocket tunnel client and server.
 */
public final class WsProxyProtocol {

    /**
     * Subprotocol negotiated by both ends of the tunnel.
     */
    public static final String SUB_PROTOCOL = "com.rex.websocket.protocol.proxy2";

    /**
     * Maximum WebSocket frame payload accepted by the client handshake, in bytes.
     */
    public static final int MAX_FRAME_PAYLOAD = 65535;

    /**
     * Maximum raw bytes packed into a single WebSocket frame when bridging TCP to WS.
     */
    public static final int FRAME_LIMIT = 65535;

    /**
     * Maximum aggregated HTTP content length for the proxy handshakes, in bytes.
     */
    public static final int MAX_HTTP_CONTENT_LENGTH = 1 << 16;

    /**
     * Close an orphan target connection that received no traffic for this long.
     */
    public static final int TARGET_IDLE_SECONDS = 900;

    /**
     * Close an HTTP proxy inbound connection that sends nothing during the handshake.
     * The handler is removed once the tunnel is established, it never applies to the tunnel.
     */
    public static final int HTTP_HANDSHAKE_TIMEOUT_SECONDS = 30;

    private WsProxyProtocol() {
    }
}
