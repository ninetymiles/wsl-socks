package com.rex.proxy.websocket;

import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Resume reading from the source channel once the destination channel becomes writable again.
 * One instance is added to the destination pipeline for each data direction.
 */
public class WritabilityRelayHandler extends ChannelInboundHandlerAdapter {

    private static final Logger sLogger = LoggerFactory.getLogger(WritabilityRelayHandler.class);

    private final Channel mSource;

    public WritabilityRelayHandler(Channel source) {
        mSource = source;
    }

    @Override // ChannelInboundHandlerAdapter
    public void handlerAdded(ChannelHandlerContext ctx) throws Exception {
        // The destination may already be writable, in which case no writability event will follow
        if (ctx.channel().isWritable()) {
            resume();
        }
        super.handlerAdded(ctx);
    }

    @Override // ChannelInboundHandlerAdapter
    public void channelWritabilityChanged(ChannelHandlerContext ctx) throws Exception {
        if (ctx.channel().isWritable()) {
            resume();
        }
        super.channelWritabilityChanged(ctx);
    }

    @Override // ChannelInboundHandlerAdapter
    public void channelInactive(ChannelHandlerContext ctx) throws Exception {
        // The destination is gone, never leave the source paused forever
        resume();
        super.channelInactive(ctx);
    }

    private void resume() {
        if (mSource.isActive() && !mSource.config().isAutoRead()) {
            sLogger.trace("Destination writable again, resume reading {}", mSource);
            mSource.config().setAutoRead(true);
        }
    }
}
