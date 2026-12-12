package com.rex.proxy.common;

import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.util.ReferenceCountUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Bridge all data to target channel
 */
public final class BridgeChannelHandler extends ChannelInboundHandlerAdapter {

    private static final Logger sLogger = LoggerFactory.getLogger(BridgeChannelHandler.class);

    private final Channel mOutput;

    public BridgeChannelHandler(Channel ch) {
        sLogger.trace("<init> ch=<{}>", ch);
        mOutput = ch;
    }

    @Override
    public void channelRead(ChannelHandlerContext ctx, Object msg) {
        //sLogger.trace("ctx={} msg={}", ctx, msg);
        // This handler owns the inbound message, the write path takes over the reference.
        // A dead output never consumes it, so release it here instead of leaking.
        if (mOutput.isActive()) {
            mOutput.writeAndFlush(msg);
        } else {
            ReferenceCountUtil.release(msg);
        }
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
        // ctx: [id: 0x0182c0ea, L:/127.0.0.1:1080 - R:/127.0.0.1:54536]
        // cause: java.io.IOException: Connection reset by peer
        sLogger.debug("{} - {}", ctx.channel(), cause.getMessage());
        if (mOutput.isActive()) {
            mOutput.writeAndFlush(Unpooled.EMPTY_BUFFER)
                    .addListener(ChannelFutureListener.CLOSE);
        }
    }
}
