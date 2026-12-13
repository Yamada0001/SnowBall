package org.snowballmc.snowball;

import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelPipeline;
import java.nio.channels.ClosedChannelException;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.network.PacketSendListener;
import org.junit.jupiter.api.Test;
import org.junit.platform.suite.api.SelectClasses;
import org.junit.platform.suite.api.Suite;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@Suite
@SelectClasses(PacketFallbackTest.class)
public class PacketFallbackTestSuite {
}

class PacketFallbackTest {
    @Test
    void closedChannelDoesNotBuildAnUndeliverableFallback() throws Exception {
        final var future = mock(ChannelFuture.class);
        final var channel = mock(Channel.class);
        when(future.channel()).thenReturn(channel);
        when(future.cause()).thenReturn(new ClosedChannelException());
        when(channel.isOpen()).thenReturn(false);
        final var calls = new AtomicInteger();
        PacketSendListener.exceptionallySend(() -> {
            calls.incrementAndGet();
            return null;
        }).operationComplete(future);
        assertEquals(0, calls.get());
        verify(channel, never()).pipeline();
    }

    @Test
    void openChannelAndUnrelatedFailuresKeepTheirHandler() throws Exception {
        final var future = mock(ChannelFuture.class);
        final var channel = mock(Channel.class);
        final var pipeline = mock(ChannelPipeline.class);
        when(future.channel()).thenReturn(channel);
        when(channel.pipeline()).thenReturn(pipeline);
        final var calls = new AtomicInteger();
        final var listener = PacketSendListener.exceptionallySend(() -> {
            calls.incrementAndGet();
            return null;
        });
        final var closed = new ClosedChannelException();
        when(future.cause()).thenReturn(closed);
        when(channel.isOpen()).thenReturn(true);
        listener.operationComplete(future);
        verify(pipeline).fireExceptionCaught(closed);
        final var other = new IllegalArgumentException("encoding failure");
        when(future.cause()).thenReturn(other);
        when(channel.isOpen()).thenReturn(false);
        listener.operationComplete(future);
        verify(pipeline).fireExceptionCaught(other);
        assertEquals(2, calls.get());
    }
}
