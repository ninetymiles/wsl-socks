/*
 * Copyright 2012 The Netty Project
 *
 * The Netty Project licenses this file to you under the Apache License,
 * version 2.0 (the "License"); you may not use this file except in compliance
 * with the License. You may obtain a copy of the License at:
 *
 *   http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
 * WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. See the
 * License for the specific language governing permissions and limitations
 * under the License.
 */
package com.rex.proxy.utils;

import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandler.Sharable;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.util.ReferenceCountUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

/**
 * Handler implementation for the echo server.
 */
@Sharable
public class EchoServerHandler extends ChannelInboundHandlerAdapter {

    private static final Logger sLogger = LoggerFactory.getLogger(EchoServerHandler.class.getSimpleName());

    private final EchoServer.ChildListener mListener;
    private final long mResponseDelayMillis;
    private final String mCloseMarker;
    private final boolean mCloseAfterRead;

    public EchoServerHandler(EchoServer.ChildListener listener) {
        this(listener, 0, null, false);
    }

    public EchoServerHandler(EchoServer.ChildListener listener, long responseDelayMillis,
                             String closeMarker, boolean closeAfterRead) {
        sLogger.trace("");
        mListener = listener;
        mResponseDelayMillis = responseDelayMillis;
        mCloseMarker = closeMarker;
        mCloseAfterRead = closeAfterRead;
    }

    @Override
    public void channelRead(ChannelHandlerContext ctx, Object msg) {
        //sLogger.debug("Channel {} msg=<{}>", ctx.channel(), msg);
        if (mListener != null) {
            mListener.onRead(ctx.channel(), msg);
        }
        if (mCloseMarker != null) {
            writeMarkerThenClose(ctx);
            ReferenceCountUtil.release(msg);
            return;
        }
        if (mCloseAfterRead) {
            ReferenceCountUtil.release(msg);
            ctx.close();
            return;
        }
        if (mResponseDelayMillis > 0) {
            ctx.executor().schedule(() -> {
                if (!ctx.channel().isActive()) {
                    ReferenceCountUtil.release(msg);
                    return;
                }
                ctx.writeAndFlush(msg);
                if (mListener != null) {
                    mListener.onWrite(ctx.channel(), msg);
                }
            }, mResponseDelayMillis, TimeUnit.MILLISECONDS);
            return;
        }
        ctx.writeAndFlush(msg);
        if (mListener != null) {
            mListener.onWrite(ctx.channel(), msg);
        }
    }

    private void writeMarkerThenClose(ChannelHandlerContext ctx) {
        Object marker = Unpooled.copiedBuffer(mCloseMarker, StandardCharsets.UTF_8);
        ctx.writeAndFlush(marker).addListener(ChannelFutureListener.CLOSE);
        if (mListener != null) {
            mListener.onWrite(ctx.channel(), marker);
        }
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
        // Close the connection when an exception is raised.
        sLogger.warn("Channel caught exception - {}", cause.getMessage());
        ctx.close();
    }
}
