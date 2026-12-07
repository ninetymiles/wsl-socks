package com.rex.proxy.websocket;

import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.handler.codec.http.websocketx.BinaryWebSocketFrame;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Receive ByteBuf from raw socket channel, write to websocket as BinaryWebSocketFrame
 */
@ChannelHandler.Sharable
public class WsProxyRawToWs extends SimpleChannelInboundHandler<ByteBuf> {

    private static final Logger sLogger = LoggerFactory.getLogger(WsProxyRawToWs.class);

    private final Channel mOutput; // WebSocket channel

    public WsProxyRawToWs(Channel outbound) {
        //sLogger.trace("<init>");
        mOutput = outbound;
    }

    @Override // SimpleChannelInboundHandler
    protected void channelRead0(ChannelHandlerContext ctx, ByteBuf data) throws Exception {
        sLogger.trace("RawToWs read data:{}", data.readableBytes());
        int start = 0;
        do {
            int length = Math.min(WsProxyProtocol.FRAME_LIMIT, data.readableBytes() - start);
            sLogger.trace("RawToWs write {}-{}/{}", start, (start + length - 1), data.readableBytes());
            mOutput.writeAndFlush(new BinaryWebSocketFrame(data.retainedSlice(start, length)));
            start += length;
        } while (start < data.readableBytes());

        if (!mOutput.isWritable()) {
            sLogger.trace("WebSocket not writable, pause reading {}", ctx.channel());
            ctx.channel().config().setAutoRead(false);

            // The destination may become writable between the check and the pause, and the
            // writability event would then be lost. Re-check to close the race.
            if (mOutput.isWritable()) {
                ctx.channel().config().setAutoRead(true);
            }
        }
    }

    @Override // SimpleChannelInboundHandler
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) throws Exception {
        //sLogger.warn("RawToWs caught exception\n", cause);
        sLogger.debug("{}", cause.toString());

        // Don't close the WebSocket when remote socket has exception
        // Just remove this handler from the pipeline to allow connection reuse
        sLogger.debug("Remote socket exception, removing handler from pipeline");
        ctx.pipeline().remove(this);

        // Also remove the corresponding WsProxyWsToRaw handler from WebSocket pipeline
        if (mOutput.pipeline().get(WsProxyWsToRaw.class) != null) {
            mOutput.pipeline().remove(WsProxyWsToRaw.class);
        }
    }
}
