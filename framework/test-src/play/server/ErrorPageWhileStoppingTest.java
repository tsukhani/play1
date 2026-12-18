package play.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.util.concurrent.EventExecutor;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Configurator;
import org.apache.logging.log4j.core.config.Property;
import org.junit.jupiter.api.Test;

import play.Logger;
import play.exceptions.UnexpectedException;
import play.mvc.Http;
import play.mvc.results.NotFound;

/**
 * PF-273: a 500 or 404 for a request whose connection's event loop is shutting down is not
 * written, and is logged at DEBUG. That loop closes its channels, and once it has terminated
 * Netty can run no write's listener, for each of which it logged an ERROR: a long-poll that
 * {@code Invoker.stop()} interrupted logged two at every stop, the rejected listener and the 500.
 * A client that left while the server runs is another case: that request's 500 still logs at
 * ERROR, since the application's failure is no less one (the user's choice, 2026-12-18).
 */
public class ErrorPageWhileStoppingTest {

    private static final HttpRequest GET = new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "/poll");

    @Test
    void a500OnAStoppingEventLoopIsNotWrittenAndLogsNoError() {
        ChannelHandlerContext ctx = stopping();
        Exception interrupted = new UnexpectedException(new InterruptedException());

        List<LogEvent> events = capture(() -> PlayHandler.serve500(interrupted, ctx, GET, request(), new Http.Response()));

        verify(ctx, never()).channel();
        assertThat(events).noneMatch(e -> e.getLevel().isMoreSpecificThan(Level.WARN));
        assertThat(events).singleElement().satisfies(e -> {
            assertThat(e.getLevel()).isEqualTo(Level.DEBUG);
            // Play's Logger puts a PlayException's id and summary around the message.
            assertThat(e.getMessage().getFormattedMessage()).contains("No 500 for request GET /poll: the server is stopping");
            assertThat(e.getThrown()).isSameAs(interrupted);
        });
    }

    @Test
    void a404OnAStoppingEventLoopIsNotWrittenAndLogsNoError() {
        ChannelHandlerContext ctx = stopping();

        List<LogEvent> events = capture(() -> PlayHandler.serve404(new NotFound("/poll"), ctx, request(), GET));

        verify(ctx, never()).channel();
        assertThat(events).extracting(e -> e.getLevel() + " " + e.getMessage().getFormattedMessage())
                .containsExactly("DEBUG No 404 for request GET /poll: the server is stopping");
    }

    /** A connection the client closed, on a loop that still runs: the 500 is written, and logged at ERROR. */
    @Test
    void a500ForAClientThatLeftWhileTheServerRunsStillLogsAnError() {
        EmbeddedChannel channel = new EmbeddedChannel(new ChannelInboundHandlerAdapter());
        ChannelHandlerContext ctx = channel.pipeline().firstContext();
        channel.close();
        Http.Response response = new Http.Response();
        response.encoding = "UTF-8";

        List<LogEvent> events = capture(() -> PlayHandler.serve500(new RuntimeException("boom"), ctx, GET, request(), response));

        assertThat(events).anySatisfy(e -> {
            assertThat(e.getLevel()).isEqualTo(Level.ERROR);
            assertThat(e.getMessage().getFormattedMessage()).contains("Internal Server Error (500) for request GET /poll");
        });
    }

    private static ChannelHandlerContext stopping() {
        EventExecutor loop = mock(EventExecutor.class);
        when(loop.isShuttingDown()).thenReturn(true);
        ChannelHandlerContext ctx = mock(ChannelHandlerContext.class);
        when(ctx.executor()).thenReturn(loop);
        return ctx;
    }

    private static Http.Request request() {
        Http.Request request = new Http.Request();
        request.method = "GET";
        request.url = "/poll";
        return request;
    }

    /** Every event the {@code play} logger takes while {@code work} runs, at DEBUG and above. */
    private static List<LogEvent> capture(Runnable work) {
        List<LogEvent> events = new CopyOnWriteArrayList<>();
        AbstractAppender appender = new AbstractAppender("PF-273", null, null, true, Property.EMPTY_ARRAY) {
            @Override
            public void append(LogEvent event) {
                events.add(event.toImmutable());
            }
        };
        appender.start();
        org.apache.logging.log4j.Logger previousLog4j = Logger.log4j;
        boolean previousRecordCaller = Logger.recordCaller;
        boolean previousForceJuli = Logger.forceJuli;
        Level previousLevel = LogManager.getLogger("play").getLevel();
        org.apache.logging.log4j.core.Logger play = (org.apache.logging.log4j.core.Logger) LogManager.getLogger("play");
        try {
            Logger.log4j = play;
            Logger.recordCaller = false;
            Logger.forceJuli = false;
            Configurator.setLevel("play", Level.DEBUG);
            play.addAppender(appender);
            work.run();
        } catch (RuntimeException ignored) {
            // serve500's last resort rethrows what made it fail; the events are what is checked
        } finally {
            play.removeAppender(appender);
            Configurator.setLevel("play", previousLevel);
            Logger.log4j = previousLog4j;
            Logger.recordCaller = previousRecordCaller;
            Logger.forceJuli = previousForceJuli;
            appender.stop();
        }
        return events;
    }
}
