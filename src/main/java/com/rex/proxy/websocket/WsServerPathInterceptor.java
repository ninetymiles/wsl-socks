package com.rex.proxy.websocket;

import com.rex.proxy.WslServer;
import com.rex.proxy.websocket.control.WsProxyControlCodec;
import io.netty.channel.*;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpUtil;
import io.netty.handler.codec.http.websocketx.WebSocketServerProtocolHandler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;

/**
 * Handle received http requests
 * Filter the specified path, upgrade to websocket handler
 */
@ChannelHandler.Sharable
public class WsServerPathInterceptor extends SimpleChannelInboundHandler<FullHttpRequest> {

    private static final Logger sLogger = LoggerFactory.getLogger(WsServerPathInterceptor.class);

    private final EventLoopGroup mWorkerGroup;
    private final WslServer.Configuration mConfig;

    public WsServerPathInterceptor(EventLoopGroup group, WslServer.Configuration config) {
        sLogger.trace("<init>");
        mWorkerGroup = group;
        mConfig = config;
    }

    @Override // SimpleChannelInboundHandler
    protected void channelRead0(ChannelHandlerContext ctx, FullHttpRequest request) throws Exception {
        sLogger.trace("uri:<{}> proxyPath:<{}>", request.uri(), mConfig.proxyPath);
        if (mConfig.proxyPath == null || request.uri().startsWith(mConfig.proxyPath)) {
            sLogger.debug("channel {} handshaker websocket", ctx.channel().remoteAddress());

            if (!hasProxySubProtocol(request)) {
                sLogger.warn("Missing subprotocol {} from {}", WsProxyProtocol.SUB_PROTOCOL, ctx.channel().remoteAddress());
                ctx.writeAndFlush(errorResponse(request.protocolVersion(), HttpResponseStatus.BAD_REQUEST))
                    .addListener(ChannelFutureListener.CLOSE);
                return;
            }

            ctx.pipeline()
                    .addLast(new WebSocketServerProtocolHandler(request.uri(), WsProxyProtocol.SUB_PROTOCOL, true))
                    .addLast(new SimpleUserEventChannelHandler<WebSocketServerProtocolHandler.HandshakeComplete>() {
                        @Override
                        protected void eventReceived(ChannelHandlerContext ctx, WebSocketServerProtocolHandler.HandshakeComplete evt) throws Exception {
                            sLogger.info("channel {} handshake <{}> complete", ctx.channel().remoteAddress(), evt.selectedSubprotocol());
                            ctx.pipeline()
                                    .addLast(new WsProxyControlCodec())
                                    .addLast(new WsProxyControlHandler(mWorkerGroup, mConfig))
                                    .remove(WsServerPathInterceptor.this)
                                    .remove(this);
                            sLogger.trace("pipeline:{}", ctx.pipeline());
                        }
                    });
            sLogger.trace("pipeline:{}", ctx.pipeline());

            ctx.fireChannelRead(request.retain());
            return;
        }

        sLogger.warn("invalid path {} from {}", request.uri(), ctx.channel().remoteAddress());
        ctx.writeAndFlush(errorResponse(request.protocolVersion(), HttpResponseStatus.NOT_FOUND))
            .addListener(ChannelFutureListener.CLOSE);
    }

    /**
     * Error responses carry no body, the length is still explicit so the peer does not
     * have to wait for the connection close to know the response ended.
     */
    private static DefaultFullHttpResponse errorResponse(io.netty.handler.codec.http.HttpVersion version,
            HttpResponseStatus status) {
        DefaultFullHttpResponse response = new DefaultFullHttpResponse(version, status);
        HttpUtil.setContentLength(response, 0);
        return response;
    }

    /**
     * The client must offer the proxy subprotocol. The header may appear multiple
     * times and each value may contain a comma separated list.
     */
    private static boolean hasProxySubProtocol(FullHttpRequest request) {
        List<String> values = request.headers().getAll(HttpHeaderNames.SEC_WEBSOCKET_PROTOCOL);
        for (String value : values) {
            for (String token : value.split(",")) {
                if (WsProxyProtocol.SUB_PROTOCOL.equals(token.trim())) {
                    return true;
                }
            }
        }
        return false;
    }

    @Override // SimpleChannelInboundHandler
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) throws Exception {
        //sLogger.warn("WsServerPathInterceptor caught exception\n", cause);
        sLogger.debug("{}", cause.toString());
        ctx.close();
    }
}
