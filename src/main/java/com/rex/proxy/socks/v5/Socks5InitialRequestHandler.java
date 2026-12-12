package com.rex.proxy.socks.v5;

import com.rex.proxy.WslLocal;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.handler.codec.socksx.v5.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.NoSuchElementException;

@ChannelHandler.Sharable
public final class Socks5InitialRequestHandler extends SimpleChannelInboundHandler<Socks5InitialRequest> {

    private static final Logger sLogger = LoggerFactory.getLogger(Socks5InitialRequestHandler.class);

    private final WslLocal.Configuration mConfig;

    public Socks5InitialRequestHandler(WslLocal.Configuration config) {
        mConfig = config;
    }

    @Override
    public void channelRead0(ChannelHandlerContext ctx, Socks5InitialRequest request) throws Exception {
        sLogger.debug("InitialRequest methods={}", request.authMethods());

        final boolean auth = mConfig.authUser != null && mConfig.authPassword != null;
        final Socks5AuthMethod method = auth ? Socks5AuthMethod.PASSWORD : Socks5AuthMethod.NO_AUTH;

        // RFC 1928 §3: choose a method offered by the client, never reply with one it did not declare
        if (!request.authMethods().contains(method)) {
            sLogger.warn("No acceptable auth method from {} - offered {}", ctx.channel().remoteAddress(), request.authMethods());
            ctx.writeAndFlush(new DefaultSocks5InitialResponse(Socks5AuthMethod.UNACCEPTED))
                    .addListener(ChannelFutureListener.CLOSE);
            return;
        }

        if (auth) {
            ctx.pipeline()
                    .addLast(new Socks5PasswordAuthRequestDecoder())
                    .addLast(new Socks5PasswordAuthRequestHandler(mConfig));
        } else {
            ctx.pipeline()
                    .addLast(new Socks5CommandRequestDecoder())
                    .addLast(new Socks5CommandRequestHandler(mConfig));
        }
        ctx.writeAndFlush(new DefaultSocks5InitialResponse(method));

        sLogger.trace("Remove initial request decoder");
        try {
            ctx.pipeline().remove(Socks5InitialRequestDecoder.class);
        } catch (NoSuchElementException ex) {
            // test case will assemble without decoder
        }

        sLogger.trace("Remove initial request handler");
        ctx.pipeline().remove(this);
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
        //sLogger.warn("Socks5InitialRequestHandler caught exception\n", cause);
        sLogger.debug("{}", cause.toString());
        if (ctx.channel().isActive()) {
            ctx.writeAndFlush(Unpooled.EMPTY_BUFFER)
                    .addListener(ChannelFutureListener.CLOSE);
        }
    }
}
