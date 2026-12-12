package com.rex.proxy.websocket.control;

/**
 * WebSocket control message
 *
 * 1. Handshake
 * Server will send hello message when client connected.
 * S -> C {'type':'hello'}
 *
 * If authentication enabled, server will send with auth algorithm and nonce, default hs256 (HmacSHA256)
 * S -> C {'type':'hello', 'action':'hs256', 'token':'NONCE'}
 *
 * 2. Authorization (New Protocol - for connection pooling)
 * After receiving hello with nonce, client can authenticate once per WebSocket connection:
 * C -> S {'type':'authorization', 'token':'TOKEN'}
 *
 * TOKEN = HMAC.init(SECRET).update(NONCE)
 *
 * If token is valid, server responds with:
 * S -> C {'type':'authorized'}
 *
 * After authorization, all subsequent requests on this WebSocket do NOT need tokens.
 * The WebSocket connection remains authenticated even when reused from connection pool.
 *
 * 3. Proxy
 * When handshake completed, client can start request for proxy connection.
 * C -> S {'type':'request', 'action':'connect', 'address':'www.google.com', 'port':'443'}
 *
 * For backward compatibility, old clients can still include token in each request:
 * C -> S {'type':'request', 'action':'connect', 'address':'www.google.com', 'port':'443', 'token':'TOKEN'}
 * TOKEN = HMAC.init(SECRET).update(NONCE).update(address).update(port)
 *
 * If token valid (or connection already authorized) and proxy connection success:
 * S -> C {'type':'response', 'action':'success', 'generation':N}
 *
 * After success response, all the BinaryWebSocketFrame traffics will tunnel between client and proxy host
 *
 * When the current target connection is closed normally, server notifies the client without closing the WebSocket:
 * S -> C {'type':'event', 'action':'closed', 'generation':N}
 *
 * generation correlates success with closed, it identifies the current tunnel of a reused WebSocket.
 *
 * If the target connection failed, server replies a failure response and keeps the WebSocket and its
 * authorization state, so the connection can be reused for another target. Only this target tunnel fails.
 * S -> C {'type':'response', 'action':'failure'}
 * The client reports the failure to the inbound connection and returns the WebSocket to the pool.
 *
 * If token auth failed, server will send reject response, and force shutdown the socket after 3 seconds
 * S -> C {'type':'response', 'action':'reject'}
 */
public class ControlMessage {
    public String type;
    public String action;

    public String token;
    public String address;
    public Integer port;
    public Integer generation; // Only used by success response and closed event
}
