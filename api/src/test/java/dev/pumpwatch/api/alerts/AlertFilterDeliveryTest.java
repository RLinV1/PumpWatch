package dev.pumpwatch.api.alerts;

import static dev.pumpwatch.api.alerts.AlertServiceTest.T;
import static dev.pumpwatch.api.alerts.AlertServiceTest.flag;
import static dev.pumpwatch.api.alerts.AlertServiceTest.props;
import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.pumpwatch.api.alerts.AlertServiceTest.FakeStore;
import dev.pumpwatch.api.alerts.AlertServiceTest.MutableClock;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;

class AlertFilterDeliveryTest {

    private static void record(HttpExchange ex, List<String> sink) throws IOException {
        sink.add(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
        ex.sendResponseHeaders(204, -1);
        ex.close();
    }

    @Test
    void realWebhookPostsReachOnlyMatchingChannels() throws Exception {
        var one = new CopyOnWriteArrayList<String>();
        var two = new CopyOnWriteArrayList<String>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/one", ex -> record(ex, one));
        server.createContext("/two", ex -> record(ex, two));
        server.start();
        try {
            var base = "http://127.0.0.1:" + server.getAddress().getPort();
            var store = new FakeStore();
            store.flags.add(flag(1, "GME", T, 80));
            store.flags.add(flag(2, "TSLA", T, 90));
            store.flags.add(flag(3, "AMC", T, 70));
            var filters = List.of(new AlertProperties.ChannelFilter(List.of("GME"), "75"));
            var svc = new AlertService(store, new HttpWebhookSender(),
                    props(5, List.of(base + "/one", base + "/two"), filters), new MutableClock());
            svc.tick();
            assertThat(one).hasSize(1);
            assertThat(one.get(0)).contains("GME").doesNotContain("TSLA").doesNotContain("AMC");
            assertThat(two).hasSize(3);
            svc.tick();
            assertThat(one).hasSize(1);
            assertThat(two).hasSize(3);
        } finally {
            server.stop(0);
        }
    }
}
