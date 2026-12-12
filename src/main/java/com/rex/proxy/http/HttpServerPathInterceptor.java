package com.rex.proxy.http;

import com.rex.proxy.WslLocal;
import com.rex.proxy.common.BridgeChannelInitializer;
import com.rex.proxy.websocket.PooledWebSocketConnector;
import io.netty.bootstrap.Bootstrap;
import io.netty.channel.*;
import io.netty.channel.socket.nio.NioSocketChannel;
import io.netty.handler.codec.http.*;
import io.netty.handler.timeout.ReadTimeoutHandler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Handle received http requests
 * Connect target host with websocket protocol
 */
public class HttpServerPathInterceptor extends SimpleChannelInboundHandler<FullHttpRequest> {

    private static final Logger sLogger = LoggerFactory.getLogger(HttpServerPathInterceptor.class);

    public static final String REGEX_CONNECT = "(.+):([0-9]+)"; // server.example.com:443 or 127.0.0.1:443
    private static final Pattern PATTERN_CONNECT = Pattern.compile(REGEX_CONNECT);

    private static final int MIN_PORT = 1;
    private static final int MAX_PORT = 65535;

    private static final String AUTH_SCHEME = "Basic";
    private static final String AUTH_REALM = "wsl-socks";

    private final WslLocal.Configuration mConfig;
    private EventLoopGroup mGroup;

    public HttpServerPathInterceptor(WslLocal.Configuration config) {
        sLogger.trace("<init>");
        mConfig = config;
    }

    // Test will use EmbeddedChannel to simulate I/O, which may not provide
    // but we can not get EventLoop from EmbeddedChannel to setup Bootstrap
    // so provide a optional function to set eventLoop
    public HttpServerPathInterceptor group(EventLoopGroup group) {
        mGroup = group;
        return this;
    }

    @Override // SimpleChannelInboundHandler
    protected void channelRead0(ChannelHandlerContext ctx, FullHttpRequest request) throws Exception {
        sLogger.trace("method:<{}> uri:<{}>", request.method(), request.uri());

        if (!HttpMethod.CONNECT.equals(request.method())) {
            sLogger.warn("Method-not-allowed <{}> from {}", request.method(),  ctx.channel().remoteAddress());
            ctx.writeAndFlush(errorResponse(request.protocolVersion(), HttpResponseStatus.METHOD_NOT_ALLOWED))
                    .addListener(ChannelFutureListener.CLOSE);
            return;
        }

        String addr = null;
        int port = -1;
        Matcher matcher = PATTERN_CONNECT.matcher(request.uri());
        if (matcher.matches()) {
            addr = normalizeHost(matcher.group(1));
            port = parsePort(matcher.group(2));
        }
        if (addr == null || port < MIN_PORT || port > MAX_PORT) {
            sLogger.warn("Bad-request <{}> from {}", request.uri(), ctx.channel().remoteAddress());
            ctx.writeAndFlush(errorResponse(request.protocolVersion(), HttpResponseStatus.BAD_REQUEST))
                    .addListener(ChannelFutureListener.CLOSE);
            return;
        }

        if (!authorize(request)) {
            sLogger.warn("Proxy Authentication Failed or Required <{}:{}> from {}", addr, port, ctx.channel().remoteAddress());
            writeAuthenticationRequired(ctx, request.protocolVersion());
            return;
        }

        sLogger.info("CONNECT {}:{} from {}", addr, port, ctx.channel().remoteAddress());

        // Capture immutable values before the async connect. The request itself is
        // released by SimpleChannelInboundHandler as soon as this method returns.
        final HttpVersion protocolVersion = request.protocolVersion();
        final String uri = request.uri();

        try {
            Supplier<SimpleUserEventChannelHandler<WslLocal.RemoteStateEvent>> handlerFactory = () -> new SimpleUserEventChannelHandler<WslLocal.RemoteStateEvent>() {
                @Override
                protected void eventReceived(ChannelHandlerContext remoteCtx, WslLocal.RemoteStateEvent evt) throws Exception {
                    sLogger.trace("evt:{} remoteCtx:{}", evt, remoteCtx);
                    switch (evt) {
                    case REMOTE_READY:
                        sLogger.info("Tunnel established {}", uri);
                        remoteCtx.pipeline().remove(this);
                        completeTunnel(ctx, protocolVersion);
                        break;
                    case REMOTE_FAILED:
                        ctx.writeAndFlush(errorResponse(protocolVersion, HttpResponseStatus.NOT_ACCEPTABLE))
                                .addListener(ChannelFutureListener.CLOSE);
                        break;
                    default:
                        break;
                    }
                }
            };

            if (mConfig.proxyUri != null) {
                // Use connection pool for WebSocket connections
                sLogger.debug("Tunnel {}:{} via {}", addr, port, mConfig.proxyUri);
                PooledWebSocketConnector.connect(addr, port, ctx, handlerFactory);
            } else {
                // Direct connection without proxy
                sLogger.debug("Connect <{}:{}>", addr, port);
                InetSocketAddress address = InetSocketAddress.createUnresolved(addr, port);
                EventLoop eventLoop = (mGroup != null) ? mGroup.next() : ctx.channel().eventLoop();
                if (eventLoop == null) {
                    sLogger.error("No event loop available");
                }
                new Bootstrap()
                        .group(eventLoop)
                        .channel(NioSocketChannel.class)
                        .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, 15000)
                        .option(ChannelOption.SO_KEEPALIVE, true)
                        .handler(new BridgeChannelInitializer(mConfig, ctx))
                        .connect(address)
                        .addListener(new ChannelFutureListener() {
                            @Override
                            public void operationComplete(ChannelFuture future) throws Exception {
                                sLogger.trace("future:{}", future);
                                if (future.isSuccess()) {
                                    sLogger.info("Tunnel established {}", address);
                                    completeTunnel(ctx, protocolVersion);
                                } else {
                                    sLogger.warn("Connect failed {} - {}", address, future.cause() == null ? "null" : future.cause().getClass().getSimpleName());
                                    sLogger.debug("Connect failed {}", address, future.cause());
                                    ctx.writeAndFlush(errorResponse(protocolVersion, HttpResponseStatus.NOT_ACCEPTABLE))
                                            .addListener(ChannelFutureListener.CLOSE);
                                }
                            }
                        });
            }
        } catch (Exception ex) {
            sLogger.warn("Not-acceptable <{}:{}> from {} - {}", addr, port, ctx.channel().remoteAddress(), ex.getMessage());
            ctx.writeAndFlush(errorResponse(request.protocolVersion(), HttpResponseStatus.NOT_ACCEPTABLE))
                    .addListener(ChannelFutureListener.CLOSE);
        }
    }

    /**
     * Reply 200 and convert the accepted socket into a tunnel once the target is connected.
     * Called either from the direct connect future or from the WebSocket REMOTE_READY event,
     * both of which may run on an event loop other than the accepted socket's. The response and
     * the pipeline conversion must run on the socket event loop: a client that sends its first
     * bytes right after the 200 would otherwise be read concurrently with the conversion and
     * decoded by the HTTP handlers that are being removed, losing the tunnelled data.
     */
    private void completeTunnel(ChannelHandlerContext ctx, HttpVersion protocolVersion) {
        Runnable established = () -> {
            if (!ctx.channel().isActive()) {
                return;
            }
            ctx.writeAndFlush(new DefaultFullHttpResponse(protocolVersion, HttpResponseStatus.OK));
            // The handshake timeout must stop with the HTTP decoders, it never applies to the tunnel
            removeIfPresent(ctx, ReadTimeoutHandler.class);
            removeIfPresent(ctx, HttpServerCodec.class);
            removeIfPresent(ctx, HttpObjectAggregator.class);
            removeIfPresent(ctx, HttpServerPathInterceptor.class);
        };
        if (ctx.channel().eventLoop().inEventLoop()) {
            established.run();
        } else {
            ctx.channel().eventLoop().execute(established);
        }
    }

    /**
     * Parse the CONNECT authority, an IPv6 literal is wrapped in brackets and must be unwrapped.
     *
     * @return the bare host, or null when the authority is malformed
     */
    private static String normalizeHost(String host) {
        if (host.isEmpty()) {
            return null;
        }
        if (!host.startsWith("[")) {
            return host;
        }
        if (host.length() < 3 || !host.endsWith("]")) {
            return null;
        }
        return host.substring(1, host.length() - 1);
    }

    private static int parsePort(String value) {
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException ex) {
            return -1;
        }
    }

    /**
     * Validate the Basic proxy credential. The scheme is case insensitive, the Base64 token is not.
     */
    private boolean authorize(FullHttpRequest request) {
        // Authentication is enabled only when both credential fields are configured, same as SOCKS
        if (mConfig.authUser == null || mConfig.authPassword == null) {
            return true;
        }

        String header = request.headers().get(HttpHeaderNames.PROXY_AUTHORIZATION);
        if (header == null) {
            return false;
        }
        int separator = header.indexOf(' ');
        if (separator <= 0 || separator == header.length() - 1) {
            return false;
        }
        if (!AUTH_SCHEME.equalsIgnoreCase(header.substring(0, separator))) {
            return false;
        }
        String token = header.substring(separator + 1).trim();
        return MessageDigest.isEqual(
                basicCredential(mConfig.authUser, mConfig.authPassword).getBytes(StandardCharsets.UTF_8),
                token.getBytes(StandardCharsets.UTF_8));
    }

    private static String basicCredential(String user, String password) {
        String credential = user + ":" + password;
        return Base64.getEncoder().encodeToString(credential.getBytes(StandardCharsets.UTF_8));
    }

    private void writeAuthenticationRequired(ChannelHandlerContext ctx, HttpVersion version) {
        FullHttpResponse response = errorResponse(version, HttpResponseStatus.PROXY_AUTHENTICATION_REQUIRED);
        response.headers().set(HttpHeaderNames.PROXY_AUTHENTICATE, AUTH_SCHEME + " realm=\"" + AUTH_REALM + "\"");
        ctx.writeAndFlush(response).addListener(ChannelFutureListener.CLOSE);
    }

    /**
     * Error responses carry no body, the length is still explicit so the peer does not
     * have to wait for the connection close to know the response ended.
     */
    private static DefaultFullHttpResponse errorResponse(HttpVersion version, HttpResponseStatus status) {
        DefaultFullHttpResponse response = new DefaultFullHttpResponse(version, status);
        HttpUtil.setContentLength(response, 0);
        return response;
    }

    private static void removeIfPresent(ChannelHandlerContext ctx, Class<? extends ChannelHandler> type) {
        if (ctx.pipeline().get(type) != null) {
            ctx.pipeline().remove(type);
        }
    }

    @Override // SimpleChannelInboundHandler
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) throws Exception {
        //sLogger.warn("HttpServerPathInterceptor caught exception\n", cause);
        sLogger.debug("{}", cause.toString());
        ctx.close();
    }
}
