package dev.pumpwatch.api.alerts;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class HttpWebhookSenderTest {
    @Test
    void aReceiverThatStallsAfterTheHeadersDoesNotHoldTheSender() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/hook", ex -> {
            ex.getRequestBody().readAllBytes();
            ex.sendResponseHeaders(200, 0); // chunked: headers now, a body that never ends
            ex.getResponseBody().write('o');
            ex.getResponseBody().flush();
            try {
                release.await(60, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            ex.close();
        });
        server.setExecutor(java.util.concurrent.Executors.newCachedThreadPool());
        server.start();
        try {
            long t0 = System.nanoTime();
            int status = new HttpWebhookSender().post(
                    "http://127.0.0.1:" + server.getAddress().getPort() + "/hook", "GME flag");
            assertThat(status).isEqualTo(200);
            assertThat(TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - t0)).isLessThan(5);
        } finally {
            release.countDown();
            server.stop(0);
        }
    }
}
