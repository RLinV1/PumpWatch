package dev.pumpwatch.connectors.rss;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class FeedHttpTest {
    HttpServer server;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/small", ex -> {
            byte[] body = "<rss/>".getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("ETag", "\"v1\"");
            ex.sendResponseHeaders(200, body.length);
            try (var out = ex.getResponseBody()) {
                out.write(body);
            }
        });
        server.createContext("/huge", ex -> {
            ex.sendResponseHeaders(200, 0); // chunked, no length to refuse up front
            byte[] chunk = new byte[64 * 1024];
            try (var out = ex.getResponseBody()) {
                for (int written = 0; written <= FeedHttp.MAX_BODY_BYTES; written += chunk.length) out.write(chunk);
            } catch (IOException clientClosed) {
                // the client stops reading at the cap
            }
        });
        server.start();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    URI uri(String path) {
        return URI.create("http://127.0.0.1:" + server.getAddress().getPort() + path);
    }

    @Test
    void readsANormalFeedWithItsValidators() throws Exception {
        var r = FeedHttp.jdk(HttpClient.newHttpClient()).get(uri("/small"), null, null);
        assertThat(r.status()).isEqualTo(200);
        assertThat(new String(r.body(), StandardCharsets.UTF_8)).isEqualTo("<rss/>");
        assertThat(r.etag()).isEqualTo("\"v1\"");
    }

    @Test
    void refusesAFeedLargerThanTheCap() {
        assertThatThrownBy(() -> FeedHttp.jdk(HttpClient.newHttpClient()).get(uri("/huge"), null, null))
                .isInstanceOf(IOException.class).hasMessageContaining("larger than");
    }
}
