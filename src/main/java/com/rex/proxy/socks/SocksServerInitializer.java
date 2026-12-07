package com.rex.proxy.socks;

import com.rex.proxy.WslLocal;
import com.rex.proxy.socks.v5.Socks5InitialRequestHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.group.ChannelGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.handler.codec.socksx.v5.Socks5InitialRequestDecoder;
import io.netty.handler.codec.socksx.v5.Socks5ServerEncoder;
import io.netty.handler.timeout.IdleStateEvent;
import io.netty.handler.timeout.IdleStateHandler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class SocksServerInitializer extends ChannelInitializer<SocketChannel> {

    private static final Logger sLogger = LoggerFactory.getLogger(SocksServerInitializer.class);

    private final WslLocal.Configuration mConfig;
    private final ChannelGroup mChildGroup;

    public SocksServerInitializer(WslLocal.Configuration config, ChannelGroup childGroup) {
        mConfig = config;
        mChildGroup = childGroup;
    }

    @Override
    public void initChannel(SocketChannel ch) throws Exception {
        if (mChildGroup != null) {
            mChildGroup.add(ch);
        }
        //ch.pipeline().addLast(new LoggingHandler(LogLevel.DEBUG)); // Will print all traffic
        ch.pipeline()
                .addLast(new IdleStateHandler(0, 0, 900) { // Neither read nor write for 15min
                    @Override
                    public void userEventTriggered(ChannelHandlerContext ctx, Object evt) throws Exception {
                        if (evt instanceof IdleStateEvent) {
                            sLogger.debug("Idle connection {}, closing", ctx.channel().remoteAddress());
                            ctx.close();
                        }
                    }
                })
                .addLast(Socks5ServerEncoder.DEFAULT)
                .addLast(new Socks5InitialRequestDecoder())
                .addLast(new Socks5InitialRequestHandler(mConfig));
    }
}
