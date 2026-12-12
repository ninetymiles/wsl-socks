package com.rex.proxy.common;

import com.rex.proxy.WslLocal;
import io.netty.buffer.Unpooled;
import io.netty.channel.*;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioSocketChannel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.channels.SelectableChannel;

/**
 * Initialize a bridge pipeline, forward all the data between local and remote channel
 */
public class BridgeChannelInitializer extends ChannelInitializer<SocketChannel> {

    private static final Logger sLogger = LoggerFactory.getLogger(BridgeChannelInitializer.class);

    private final WslLocal.Configuration mConfig;
    private final ChannelHandlerContext mContext; // Accepted local client channel

    public BridgeChannelInitializer(final WslLocal.Configuration config, final ChannelHandlerContext ctx) {
        sLogger.trace("<init>");
        mConfig = config;
        mContext = ctx;
    }

    @Override // ChannelInitializer
    protected void initChannel(final SocketChannel ch) throws Exception {
        sLogger.trace("initChannel ch={}", ch);
        if (ch instanceof NioSocketChannel) {
            SelectableChannel sc = ((NioSocketChannel) ch).unsafe().ch();
            //sLogger.trace("NioSocketChannel selectableChannel:{}", sc.getClass());
            if (sc instanceof java.nio.channels.SocketChannel) {
                //sLogger.trace("java.nio.channels.SocketChannel socket:{}", ((java.nio.channels.SocketChannel) sc).socket());
                if (mConfig.callback != null) {
                    mConfig.callback.onConnect(((java.nio.channels.SocketChannel) sc).socket());
                }
            }
        }

        // XXX: SocketChannel is like [id: 0xa8246527], no address and port info
        // The address info will be available in bootstrap connect future
        sLogger.debug("Bridge {} with {}", mContext.channel(), ch);
        ch.pipeline()
                //.addLast(new LoggingHandler(LogLevel.DEBUG)) // Print relayed data
                .addLast(new BridgeChannelHandler(mContext.channel()));
        //sLogger.trace("Remote pipeline:{}", ch.pipeline());

        ch.closeFuture().addListener(new ChannelFutureListener() {
            @Override
            public void operationComplete(ChannelFuture future) throws Exception {
                sLogger.debug("Local peer closed {}", future.channel());
                sLogger.debug("Socks force close {}", mContext.channel());
                if (mContext.channel().isActive()) {
                    mContext.channel().writeAndFlush(Unpooled.EMPTY_BUFFER)
                            .addListener(ChannelFutureListener.CLOSE);
                }
            }
        });

        //mContext.pipeline().addLast(new LoggingHandler(LogLevel.DEBUG)); // Print relayed data
        mContext.pipeline().addLast(new BridgeChannelHandler(ch));
        //sLogger.trace("Local pipeline:{}", mContext.pipeline());

        mContext.channel().closeFuture().addListener(new ChannelFutureListener() {
            @Override
            public void operationComplete(ChannelFuture future) throws Exception {
                sLogger.debug("Socks local closed {}", future.channel());
                sLogger.debug("Socks force close {}", ch);
                if (ch.isActive()) {
                    ch.writeAndFlush(Unpooled.EMPTY_BUFFER)
                            .addListener(ChannelFutureListener.CLOSE);
                }
            }
        });
    }
}
