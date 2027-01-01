package dev.pumpwatch.connectors.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import org.junit.jupiter.api.Test;

class BodiesTest {
    @Test
    void aBodyThatStallsAfterTheHeadersEndsAtTheDeadline() throws Exception {
        try (var server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            var stalling = new Thread(() -> {
                try (var s = server.accept()) {
                    OutputStream o = s.getOutputStream();
                    o.write("HTTP/1.1 200 OK\r\nContent-Length: 100000\r\n\r\nabc".getBytes());
                    o.flush();
                    Thread.sleep(30_000);
                } catch (Exception ignored) {
                    // test over
                }
            });
            stalling.setDaemon(true);
            stalling.start();
            HttpClient client = HttpClient.newHttpClient();
            var req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.getLocalPort() + "/"))
                    .timeout(Duration.ofSeconds(5)).build();
            var r = client.send(req, HttpResponse.BodyHandlers.ofInputStream());
            long start = System.nanoTime();
            assertThatThrownBy(() -> Bodies.read(r.body(), 1_000_000, Duration.ofMillis(500)))
                    .isInstanceOf(HttpTimeoutException.class);
            assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(5));
        }
    }

    @Test
    void aNormalBodyIsReadWhole() throws Exception {
        assertThat(Bodies.read(new ByteArrayInputStream("hello".getBytes()), 10, Duration.ofSeconds(5))).hasSize(5);
        assertThat(Bodies.read(new ByteArrayInputStream(new byte[20]), 10, Duration.ofSeconds(5))).hasSize(11);
    }
}
