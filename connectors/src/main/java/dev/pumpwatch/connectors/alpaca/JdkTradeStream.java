package dev.pumpwatch.connectors.alpaca;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * JDK WebSocket for the Alpaca trade and news streams. The market is quiet for hours (nights, weekends, a halted
 * symbol), so silence alone says nothing: every {@link #PING_EVERY} the client sends a WebSocket ping, and a connection
 * with no frame at all (text, ping or pong) for {@link #DEAD_AFTER} is treated as dead and aborted, so the connector
 * reconnects and backfills. A NAT or load balancer that drops the connection without a FIN is otherwise never noticed.
 */
public final class JdkTradeStream implements TradeStream {
    static final Duration PING_EVERY = Duration.ofSeconds(30);
    static final Duration DEAD_AFTER = Duration.ofSeconds(90);
    private static final Logger log = LoggerFactory.getLogger(JdkTradeStream.class);

    private final HttpClient client;
    private final Duration pingEvery;
    private final Duration deadAfter;
    private final ScheduledExecutorService timer;

    public JdkTradeStream(HttpClient client) {
        this(client, PING_EVERY, DEAD_AFTER);
    }

    JdkTradeStream(HttpClient client, Duration pingEvery, Duration deadAfter) {
        this.client = client;
        this.pingEvery = pingEvery;
        this.deadAfter = deadAfter;
        this.timer = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().daemon().name("ws-watchdog").factory());
    }

    private record Conn(WebSocket ws, AtomicBoolean closedOnce, Listener listener,
                        AtomicReference<ScheduledFuture<?>> watchdog) implements Connection {
        @Override
        public void send(String text) {
            ws.sendText(text, true).join();
        }

        @Override
        public void close() {
            end("closed locally");
        }

        void end(String reason) {
            var w = watchdog.get();
            if (w != null) w.cancel(false);
            ws.abort();
            // abort() fires neither onClose nor onError, so tell the listener here or its session waits forever
            if (closedOnce.compareAndSet(false, true)) listener.onClose(reason);
        }
    }

    /** Alpaca messages are small JSON arrays; a text message past this is not one. */
    static final int MAX_MESSAGE_CHARS = 4 * 1024 * 1024;

    @Override
    public Connection open(URI uri, Listener listener) {
        var closedOnce = new AtomicBoolean();
        var watchdog = new AtomicReference<ScheduledFuture<?>>();
        var lastFrameNanos = new AtomicLong(System.nanoTime());
        var busy = new AtomicBoolean(); // a callback that blocks (publisher full) is not a dead connection
        var text = new StringBuilder();
        var ws = client.newWebSocketBuilder().connectTimeout(Duration.ofSeconds(30)).buildAsync(uri, new WebSocket.Listener() {
            @Override
            public CompletionStage<?> onText(WebSocket w, CharSequence data, boolean last) {
                lastFrameNanos.set(System.nanoTime());
                if (text.length() + data.length() > MAX_MESSAGE_CHARS) {
                    // One message that never ends (a broken proxy or endpoint) would fill the heap; drop the
                    // connection and let the session reconnect, as the Jetstream client does.
                    text.setLength(0);
                    new Conn(w, closedOnce, listener, watchdog).end("message over " + MAX_MESSAGE_CHARS + " characters");
                    return null;
                }
                text.append(data);
                if (last) {
                    var msg = text.toString();
                    text.setLength(0);
                    busy.set(true);
                    try {
                        // blocks while the publisher is full: no request(1) until done
                        listener.onText(new Conn(w, closedOnce, listener, watchdog), msg);
                    } finally {
                        busy.set(false);
                        lastFrameNanos.set(System.nanoTime());
                    }
                }
                w.request(1);
                return null;
            }

            @Override
            public CompletionStage<?> onPing(WebSocket w, ByteBuffer message) {
                lastFrameNanos.set(System.nanoTime());
                return WebSocket.Listener.super.onPing(w, message); // answers with a pong and requests the next frame
            }

            @Override
            public CompletionStage<?> onPong(WebSocket w, ByteBuffer message) {
                lastFrameNanos.set(System.nanoTime());
                w.request(1);
                return null;
            }

            @Override
            public CompletionStage<?> onClose(WebSocket w, int code, String reason) {
                cancel(watchdog);
                if (closedOnce.compareAndSet(false, true)) listener.onClose("closed " + code);
                return null;
            }

            @Override
            public void onError(WebSocket w, Throwable error) {
                cancel(watchdog);
                if (closedOnce.compareAndSet(false, true)) listener.onClose("error " + error);
            }
        }).join();
        var conn = new Conn(ws, closedOnce, listener, watchdog);
        long period = pingEvery.toNanos();
        watchdog.set(timer.scheduleAtFixedRate(() -> {
            if (closedOnce.get()) {
                cancel(watchdog);
                return;
            }
            if (!busy.get() && System.nanoTime() - lastFrameNanos.get() > deadAfter.toNanos()) {
                log.warn("no frame or pong on {} for {}s, reconnecting", uri.getHost(), deadAfter.toSeconds());
                conn.end("no frame or pong for " + deadAfter.toSeconds() + "s");
                return;
            }
            try {
                ws.sendPing(ByteBuffer.allocate(0));
            } catch (RuntimeException e) { // a ping still in flight; the next tick tries again
                log.debug("ping not sent: {}", e.toString());
            }
        }, period, period, TimeUnit.NANOSECONDS));
        if (closedOnce.get()) cancel(watchdog); // closed during the handshake
        return conn;
    }

    private static void cancel(AtomicReference<ScheduledFuture<?>> watchdog) {
        var w = watchdog.get();
        if (w != null) w.cancel(false);
    }
}
