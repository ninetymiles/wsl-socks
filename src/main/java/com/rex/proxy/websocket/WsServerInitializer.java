package com.rex.proxy.websocket;

import com.rex.proxy.WslServer;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.group.ChannelGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http.HttpServerCodec;
import io.netty.handler.ssl.SslContext;
import io.netty.handler.timeout.IdleStateEvent;
import io.netty.handler.timeout.IdleStateHandler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Initialize the server channel pipeline
 */
public class WsServerInitializer extends ChannelInitializer<SocketChannel> {

    private static final Logger sLogger = LoggerFactory.getLogger(WsServerInitializer.class);

    private final SslContext mSslContext;
    private final EventLoopGroup mWorkerGroup;
    private final WslServer.Configuration mConfig;
    private final ChannelGroup mChildGroup;

    public WsServerInitializer(EventLoopGroup group, WslServer.Configuration config , SslContext sslContext, ChannelGroup childGroup) {
        sLogger.trace("<init>");
        mWorkerGroup = group;
        mConfig = config;
        mSslContext = sslContext;
        mChildGroup = childGroup;
    }

    @Override // ChannelInitializer
    protected void initChannel(SocketChannel ch) throws Exception {
        sLogger.trace("initChannel");
        if (mChildGroup != null) {
            mChildGroup.add(ch);
        }
        if (mSslContext != null) {
            sLogger.debug("Init SSL");
            ch.pipeline().addLast(mSslContext.newHandler(ch.alloc()));
        }

        // Close inactive WebSocket connections, 0 disables the idle timeout
        if (mConfig.serverIdleSeconds > 0) {
            ch.pipeline().addLast(new IdleStateHandler(0, 0, mConfig.serverIdleSeconds) { // Neither read nor write
                @Override
                protected void channelIdle(ChannelHandlerContext ctx, IdleStateEvent evt) throws Exception {
                    sLogger.info("WebSocket connection idle timeout {}, closing", ctx.channel().remoteAddress());
                    ctx.close();
                }
            });
        }

        //ch.pipeline().addLast(new LoggingHandler(LogLevel.DEBUG));
        ch.pipeline()
                .addLast(new HttpServerCodec())
                .addLast(new HttpObjectAggregator(WsProxyProtocol.MAX_HTTP_CONTENT_LENGTH))
                .addLast(new WsServerPathInterceptor(mWorkerGroup, mConfig));
    }
}
