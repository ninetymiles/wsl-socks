package com.rex.proxy.websocket;

import io.netty.channel.embedded.EmbeddedChannel;
import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Test the destination writability relay used for data plane backpressure
 */
public class WritabilityRelayHandlerTest {

    @Test
    public void testResumesSourceWhenDestinationWritable() throws Exception {
        EmbeddedChannel source = new EmbeddedChannel();
        ControlledWritableChannel destination = new ControlledWritableChannel();
        source.config().setAutoRead(false);

        destination.pipeline().addLast(new WritabilityRelayHandler(source));
        assertTrue("An already writable destination must resume the source on attach",
                source.config().isAutoRead());

        source.config().setAutoRead(false);
        destination.writable = false;
        destination.pipeline().fireChannelWritabilityChanged();
        assertFalse("An unwritable destination must keep the source paused",
                source.config().isAutoRead());

        destination.writable = true;
        destination.pipeline().fireChannelWritabilityChanged();
        assertTrue("A writable destination must resume the source",
                source.config().isAutoRead());

        source.finishAndReleaseAll();
        destination.finishAndReleaseAll();
    }

    @Test
    public void testDestinationCloseResumesSourceWithoutClosingIt() throws Exception {
        EmbeddedChannel source = new EmbeddedChannel();
        EmbeddedChannel destination = new EmbeddedChannel();
        destination.pipeline().addLast(new WritabilityRelayHandler(source));
        source.config().setAutoRead(false);

        destination.close();
        destination.runPendingTasks();

        assertTrue("Destination close must resume the source", source.config().isAutoRead());
        assertTrue("Destination close must not close the source", source.isActive());

        source.finishAndReleaseAll();
    }

    /**
     * Destination channel that reports writability independently of its outbound buffer.
     */
    private static final class ControlledWritableChannel extends EmbeddedChannel {
        private boolean writable = true;

        @Override
        public boolean isWritable() {
            return writable;
        }
    }
}
