package com.rex.proxy.socks.v5;

import com.rex.proxy.WslLocal;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.socksx.v5.DefaultSocks5InitialRequest;
import io.netty.handler.codec.socksx.v5.DefaultSocks5InitialResponse;
import io.netty.handler.codec.socksx.v5.Socks5AuthMethod;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;

public class Socks5InitialRequestHandlerTest {

    @Test
    public void testPasswordAuth() throws Exception {
        EmbeddedChannel channel = new EmbeddedChannel();

        WslLocal.Configuration config = new WslLocal.Configuration();
        config.authUser = "user";
        config.authPassword = "password";
        channel.pipeline().addLast(new Socks5InitialRequestHandler(config));
        channel.writeInbound(new DefaultSocks5InitialRequest(Socks5AuthMethod.PASSWORD));

        DefaultSocks5InitialResponse response = channel.readOutbound();
        assertEquals(Socks5AuthMethod.PASSWORD, response.authMethod());
    }

    @Test
    public void testNoAuth() throws Exception {
        EmbeddedChannel channel = new EmbeddedChannel();

        WslLocal.Configuration config = new WslLocal.Configuration();
        channel.pipeline().addLast(new Socks5InitialRequestHandler(config));
        channel.writeInbound(new DefaultSocks5InitialRequest(Socks5AuthMethod.NO_AUTH));

        DefaultSocks5InitialResponse response = channel.readOutbound();
        assertEquals(Socks5AuthMethod.NO_AUTH, response.authMethod());
    }

    @Test
    public void testSelectsConfiguredMethodFromOfferedList() throws Exception {
        EmbeddedChannel channel = new EmbeddedChannel();

        WslLocal.Configuration config = new WslLocal.Configuration();
        config.authUser = "user";
        config.authPassword = "password";
        channel.pipeline().addLast(new Socks5InitialRequestHandler(config));
        channel.writeInbound(new DefaultSocks5InitialRequest(
                Socks5AuthMethod.NO_AUTH, Socks5AuthMethod.PASSWORD));

        DefaultSocks5InitialResponse response = channel.readOutbound();
        assertEquals(Socks5AuthMethod.PASSWORD, response.authMethod());
    }

    @Test
    public void testRejectsWhenConfiguredMethodNotOffered() throws Exception {
        EmbeddedChannel channel = new EmbeddedChannel();

        WslLocal.Configuration config = new WslLocal.Configuration();
        config.authUser = "user";
        config.authPassword = "password";
        channel.pipeline().addLast(new Socks5InitialRequestHandler(config));
        // The client only offers NO_AUTH while the server requires the password method
        channel.writeInbound(new DefaultSocks5InitialRequest(Socks5AuthMethod.NO_AUTH));

        DefaultSocks5InitialResponse response = channel.readOutbound();
        assertEquals(Socks5AuthMethod.UNACCEPTED, response.authMethod());
        channel.runPendingTasks();
        assertFalse("No acceptable method must close the connection", channel.isActive());
    }
}
