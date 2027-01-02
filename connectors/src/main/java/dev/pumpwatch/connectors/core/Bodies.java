package dev.pumpwatch.connectors.core;

import java.io.IOException;
import java.io.InputStream;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Reading an HTTP body with a deadline. The JDK client's request timeout only covers the wait for the headers: a
 * server that sends headers and then stalls would block the reading thread (the one RSS or SEC thread) for good.
 * Closing the body stream from another thread ends a blocked read, so the deadline closes it.
 */
public final class Bodies {
    private static final ScheduledExecutorService TIMER = timer();

    private static ScheduledExecutorService timer() {
        var t = new java.util.concurrent.ScheduledThreadPoolExecutor(1, r -> {
            Thread th = new Thread(r, "http-body-deadline");
            th.setDaemon(true);
            return th;
        });
        t.setRemoveOnCancelPolicy(true); // a finished read's deadline must not hold its stream for a minute
        return t;
    }

    private Bodies() {}

    /**
     * The whole body as UTF-8 text, read within the deadline; an IOException when it is over maxBytes. For the REST
     * clients, where a body that trickles would hold the caller (a Finnhub poll, an Alpaca gap fill, a Bluesky
     * profile lookup inside the firehose handler).
     */
    public static String text(InputStream in, int maxBytes, Duration deadline) throws IOException {
        byte[] b = read(in, maxBytes, deadline);
        if (b.length > maxBytes) throw new IOException("body over " + maxBytes + " bytes");
        return new String(b, java.nio.charset.StandardCharsets.UTF_8);
    }

    /** Up to maxBytes + 1 bytes (so a caller can tell an oversized body), or an HttpTimeoutException past the deadline. */
    public static byte[] read(InputStream in, int maxBytes, Duration deadline) throws IOException {
        var expired = new AtomicBoolean();
        var close = TIMER.schedule(() -> {
            expired.set(true);
            try {
                in.close();
            } catch (IOException ignored) {
                // closing is all that is needed
            }
        }, deadline.toMillis(), TimeUnit.MILLISECONDS);
        try (in) {
            return in.readNBytes(maxBytes + 1);
        } catch (IOException e) {
            if (expired.get()) throw new HttpTimeoutException("body not read within " + deadline.toSeconds() + " s");
            throw e;
        } finally {
            close.cancel(false);
        }
    }
}
