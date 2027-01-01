package dev.pumpwatch.connectors.bluesky;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;

/** JDK java.net.http WebSocket. Not unit tested: it needs a live Jetstream. */
public final class JdkJetstreamClient implements JetstreamClient {
    static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(30);
    /** The firehose sends many events a second; this long without a frame means the connection died silently. */
    static final Duration MAX_SILENCE = Duration.ofMinutes(2);
    /** One Jetstream event is a few kilobytes; a message past this is a broken or hostile peer, not a post. */
    static final int MAX_MESSAGE_CHARS = 4 * 1024 * 1024;

    /**
     * Dead when no frame came for {@link #MAX_SILENCE} and the handler is not running. A handler blocked on a full
     * outbox (broker down) is backpressure, not a dead connection: reconnecting then would start a second handler.
     */
    static boolean silent(boolean handlerBusy, long lastFrameNanos, long nowNanos) {
        return !handlerBusy && nowNanos - lastFrameNanos > MAX_SILENCE.toNanos();
    }

    @Override
    public void connect(URI uri, Consumer<String> onMessage) throws Exception {
        var closed = new CompletableFuture<Void>();
        var buf = new StringBuilder();
        var lastFrameNanos = new java.util.concurrent.atomic.AtomicLong(System.nanoTime());
        var busy = new java.util.concurrent.atomic.AtomicBoolean();
        var listener = new WebSocket.Listener() {
            @Override public CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean last) {
                lastFrameNanos.set(System.nanoTime());
                if (buf.length() + data.length() > MAX_MESSAGE_CHARS) {
                    buf.setLength(0);
                    closed.completeExceptionally(new java.io.IOException("Jetstream message over " + MAX_MESSAGE_CHARS + " characters"));
                    ws.abort();
                    return null;
                }
                buf.append(data);
                if (last) {
                    var msg = buf.toString();
                    buf.setLength(0);
                    busy.set(true);
                    try {
                        onMessage.accept(msg);
                    } catch (RuntimeException e) {
                        closed.completeExceptionally(e);
                        ws.abort();
                        return null;
                    } finally {
                        busy.set(false);
                        lastFrameNanos.set(System.nanoTime()); // the silence clock starts when the handler returns
                    }
                }
                ws.request(1);
                return null;
            }

            @Override public CompletionStage<?> onClose(WebSocket ws, int code, String reason) {
                closed.complete(null);
                return null;
            }

            @Override public void onError(WebSocket ws, Throwable error) {
                closed.completeExceptionally(error);
            }
        };
        var http = HttpClient.newBuilder().connectTimeout(CONNECT_TIMEOUT).build();
        try {
            run(http, uri, listener, closed, lastFrameNanos, busy);
        } finally {
            http.shutdownNow();
        }
    }

    private static void run(HttpClient http, URI uri, WebSocket.Listener listener, CompletableFuture<Void> closed,
                            java.util.concurrent.atomic.AtomicLong lastFrameNanos,
                            java.util.concurrent.atomic.AtomicBoolean busy) throws Exception {
        WebSocket ws = http.newWebSocketBuilder().connectTimeout(CONNECT_TIMEOUT).buildAsync(uri, listener)
                .get(CONNECT_TIMEOUT.toSeconds() + 5, TimeUnit.SECONDS);
        try {
            while (true) {
                try {
                    closed.get(10, TimeUnit.SECONDS);
                    return;
                } catch (TimeoutException stillOpen) {
                    if (silent(busy.get(), lastFrameNanos.get(), System.nanoTime()))
                        throw new java.io.IOException("no Jetstream frame for " + MAX_SILENCE.toMinutes() + " minutes");
                }
            }
        } finally {
            ws.abort(); // also on interrupt (stop), so no frame is handled after the connector stopped
        }
    }
}
