package com.rex.proxy.http;

import com.rex.proxy.WslLocal;
import com.rex.proxy.websocket.WsProxyProtocol;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.group.ChannelGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http.HttpServerCodec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Initialize the server channel pipeline
 */
public class HttpServerInitializer extends ChannelInitializer<SocketChannel> {

    private static final Logger sLogger = LoggerFactory.getLogger(HttpServerInitializer.class);

    private final WslLocal.Configuration mConfig;
    private final ChannelGroup mChildGroup;

    public HttpServerInitializer(WslLocal.Configuration config, ChannelGroup childGroup) {
        sLogger.trace("<init>");
        mConfig = config;
        mChildGroup = childGroup;
        sLogger.debug("Config:{}", mConfig);
    }

    @Override // ChannelInitializer
    protected void initChannel(SocketChannel ch) throws Exception {
        sLogger.trace("initChannel");
        if (mChildGroup != null) {
            mChildGroup.add(ch);
        }
        //ch.pipeline().addLast(new LoggingHandler(LogLevel.DEBUG));
        ch.pipeline()
                .addLast(new HttpServerCodec())
                .addLast(new HttpObjectAggregator(WsProxyProtocol.MAX_HTTP_CONTENT_LENGTH))
                .addLast(new HttpServerPathInterceptor(mConfig));
    }
}
