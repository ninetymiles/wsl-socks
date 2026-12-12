package com.rex.proxy.websocket;

import com.rex.proxy.websocket.control.WsProxyControlCodec;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.SimpleUserEventChannelHandler;
import io.netty.channel.socket.SocketChannel;
import io.netty.handler.codec.http.HttpClientCodec;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http.websocketx.WebSocketClientProtocolHandler;
import io.netty.handler.codec.http.websocketx.WebSocketVersion;
import io.netty.handler.ssl.SslContext;
import io.netty.handler.ssl.SslContextBuilder;
import io.netty.handler.ssl.util.InsecureTrustManagerFactory;
import io.netty.util.AttributeKey;
import io.netty.util.concurrent.Promise;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.nio.channels.ClosedChannelException;
import javax.net.ssl.SSLException;

/**
 * Initialize WebSocket client channel for connection pooling.
 * This initializer only sets up the protocol stack (SSL, HTTP, WebSocket)
 * and does NOT set up business handlers or closeFuture listeners.
 * Business handlers will be added/removed dynamically when acquiring/releasing from pool.
 */
public class PooledWsClientInitializer extends ChannelInitializer<SocketChannel> {

    private static final Logger sLogger = LoggerFactory.getLogger(PooledWsClientInitializer.class);

    // Completed once the WebSocket handshake finished, the pool waits it before handing out a channel
    static final AttributeKey<Promise<Channel>> ATTR_READY = AttributeKey.valueOf("ws.ready");

    private final URI mProxyUri;
    private final String mProxyUid;
    private final Boolean mProxyCertVerify;
    private SslContext mSslContext;

    public PooledWsClientInitializer(URI proxyUri, String proxyUid, Boolean proxyCertVerify) {
        sLogger.trace("<init>");
        mProxyUri = proxyUri;
        mProxyUid = proxyUid;
        mProxyCertVerify = proxyCertVerify;

        try {
            mSslContext = buildSslContext();
        } catch (SSLException ex) {
            // Never fall back to a plaintext pipeline when wss was requested
            throw new IllegalStateException("Failed to init ssl", ex);
        }
    }

    /**
     * Build the client SSL context, null for a plain ws scheme.
     * Visible for tests and validated eagerly when the pool is initialized.
     */
    static SslContext createSslContext(URI proxyUri, Boolean proxyCertVerify) throws SSLException {
        if (!"wss".equalsIgnoreCase(proxyUri.getScheme())) {
            return null;
        }
        SslContextBuilder builder = SslContextBuilder.forClient();
        // An omitted value defaults to verifying the server certificate
        if (Boolean.FALSE.equals(proxyCertVerify)) {
            builder.trustManager(InsecureTrustManagerFactory.INSTANCE);
        }
        return builder.build();
    }

    SslContext buildSslContext() throws SSLException {
        return createSslContext(mProxyUri, mProxyCertVerify);
    }

    @Override // ChannelInitializer
    protected void initChannel(SocketChannel ch) throws Exception {
        sLogger.trace("Initialize pooled WebSocket channel: {}", ch);

        if (mSslContext == null && "wss".equalsIgnoreCase(mProxyUri.getScheme())) {
            throw new SSLException("SSL context unavailable for wss");
        }

        final Promise<Channel> ready = ch.eventLoop().newPromise();
        ch.attr(ATTR_READY).set(ready);
        ch.closeFuture().addListener(future -> {
            if (!ready.isDone()) {
                ready.tryFailure(new ClosedChannelException());
            }
        });

        if (mSslContext != null) {
            // TLS-SNI: https://www.cloudflare.com/learning/ssl/what-is-sni/
            ch.pipeline().addLast(mSslContext.newHandler(ch.alloc(), mProxyUri.getHost(), mProxyUri.getPort()));
        }

        ch.pipeline()
                .addLast(new HttpClientCodec())
                .addLast(new HttpObjectAggregator(WsProxyProtocol.MAX_HTTP_CONTENT_LENGTH))
                .addLast(new WebSocketClientProtocolHandler(mProxyUri, WebSocketVersion.V13,
                        WsProxyProtocol.SUB_PROTOCOL, false, null, WsProxyProtocol.MAX_FRAME_PAYLOAD))
                .addLast(new HandshakeCompleteHandler());

        sLogger.trace("Pooled channel pipeline initialized: {}", ch.pipeline().names());
    }

    /**
     * Handler to process WebSocket handshake completion for pooled connections
     */
    private class HandshakeCompleteHandler extends SimpleUserEventChannelHandler<WebSocketClientProtocolHandler.ClientHandshakeStateEvent> {

        @Override
        protected void eventReceived(ChannelHandlerContext ctx, WebSocketClientProtocolHandler.ClientHandshakeStateEvent evt) throws Exception {
            sLogger.trace("Pooled channel handshake event: {} for channel: {}", evt, ctx.channel());

            Promise<Channel> ready = ctx.channel().attr(ATTR_READY).get();
            if (WebSocketClientProtocolHandler.ClientHandshakeStateEvent.HANDSHAKE_COMPLETE.equals(evt)) {
                // Add the control codec exactly once, it is the boundary for tunnel level handlers
                if (ctx.pipeline().get(WsProxyControlCodec.class) == null) {
                    ctx.pipeline().addLast(new WsProxyControlCodec());
                }
                // Authorization decides when the connection becomes ready, the codec must be in place
                // before it so a hello sent right after the handshake cannot be lost
                if (ready != null && ctx.pipeline().get(WsChannelAuthenticator.class) == null) {
                    ctx.pipeline().addLast(new WsChannelAuthenticator(ready, mProxyUid));
                }
                sLogger.info("Pooled WebSocket handshake completed, codec added: {}", ctx.channel());
                ctx.pipeline().remove(this);
            } else if (WebSocketClientProtocolHandler.ClientHandshakeStateEvent.HANDSHAKE_TIMEOUT.equals(evt)) {
                if (ready != null) {
                    ready.tryFailure(new ClosedChannelException());
                }
                ctx.pipeline().remove(this);
                ctx.close();
            }
        }
    }
}
