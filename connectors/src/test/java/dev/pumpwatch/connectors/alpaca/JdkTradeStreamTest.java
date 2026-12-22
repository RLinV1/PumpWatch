package dev.pumpwatch.connectors.alpaca;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class JdkTradeStreamTest {

    /** WebSocket.abort() fires no onClose, so a local close() must end the session itself, exactly once. */
    @Test
    void localCloseNotifiesTheListenerOnce() {
        var ws = mock(WebSocket.class);
        var builder = mock(WebSocket.Builder.class);
        var client = mock(HttpClient.class);
        var jdkListener = new AtomicReference<WebSocket.Listener>();
        when(client.newWebSocketBuilder()).thenReturn(builder);
        when(builder.connectTimeout(any())).thenReturn(builder);
        when(builder.buildAsync(any(), any())).thenAnswer(inv -> {
            jdkListener.set(inv.getArgument(1));
            return CompletableFuture.completedFuture(ws);
        });
        List<String> closes = new ArrayList<>();

        var conn = new JdkTradeStream(client).open(URI.create("wss://example.test"), new TradeStream.Listener() {
            @Override public void onText(TradeStream.Connection c, String text) { }
            @Override public void onClose(String reason) { closes.add(reason); }
        });
        conn.close();
        conn.close();
        jdkListener.get().onClose(ws, 1000, "late close event"); // a real close arriving afterwards is ignored

        verify(ws, org.mockito.Mockito.times(2)).abort();
        assertThat(closes).containsExactly("closed locally");
    }

    record Wired(WebSocket ws, AtomicReference<WebSocket.Listener> jdk, HttpClient client) {}

    static Wired wired() {
        var ws = mock(WebSocket.class);
        var builder = mock(WebSocket.Builder.class);
        var client = mock(HttpClient.class);
        var jdk = new AtomicReference<WebSocket.Listener>();
        when(client.newWebSocketBuilder()).thenReturn(builder);
        when(builder.connectTimeout(any())).thenReturn(builder);
        when(builder.buildAsync(any(), any())).thenAnswer(inv -> {
            jdk.set(inv.getArgument(1));
            return CompletableFuture.completedFuture(ws);
        });
        return new Wired(ws, jdk, client);
    }

    static TradeStream.Listener recording(List<String> closes) {
        return new TradeStream.Listener() {
            @Override public void onText(TradeStream.Connection c, String text) { }
            @Override public void onClose(String reason) { closes.add(reason); }
        };
    }

    @Test
    void aConnectionThatAnswersNothingIsAbortedAndTheListenerToldOnce() throws Exception {
        var w = wired();
        List<String> closes = new java.util.concurrent.CopyOnWriteArrayList<>();
        new JdkTradeStream(w.client(), java.time.Duration.ofMillis(20), java.time.Duration.ofMillis(100))
                .open(URI.create("wss://example.test"), recording(closes));
        org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(5)).until(() -> !closes.isEmpty());
        Thread.sleep(100);
        assertThat(closes).hasSize(1).first().asString().contains("no frame or pong");
        verify(w.ws(), org.mockito.Mockito.atLeastOnce()).sendPing(any());
        verify(w.ws(), org.mockito.Mockito.times(1)).abort();
    }

    @Test
    void pongsKeepAQuietConnectionOpen() throws Exception {
        var w = wired();
        List<String> closes = new java.util.concurrent.CopyOnWriteArrayList<>();
        when(w.ws().sendPing(any())).thenAnswer(inv -> {
            w.jdk().get().onPong(w.ws(), java.nio.ByteBuffer.allocate(0)); // the server answers every ping
            return CompletableFuture.completedFuture(w.ws());
        });
        var conn = new JdkTradeStream(w.client(), java.time.Duration.ofMillis(20), java.time.Duration.ofMillis(100))
                .open(URI.create("wss://example.test"), recording(closes));
        Thread.sleep(500);
        assertThat(closes).isEmpty();
        conn.close();
        assertThat(closes).containsExactly("closed locally");
    }
}
