package dev.pumpwatch.api.alerts;

import dev.pumpwatch.common.Json;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;
import org.springframework.stereotype.Component;

/** Posts a message to a webhook. Returns the HTTP status; throws on transport errors (callers must not log the URL). */
interface WebhookSender {
    int post(String url, String message) throws Exception;
}

@Component
class HttpWebhookSender implements WebhookSender {
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    @Override
    public int post(String url, String message) throws Exception {
        // "text" is read by Slack-style webhooks, "content" by Discord-style ones.
        String body = Json.toJson(Map.of("text", message, "content", message));
        var req = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body)).build();
        // The request timeout stops counting once the headers arrive, and the status is all we need. Reading the body
        // would let a receiver that sends headers and then trickles (or never ends) the body hold the alert loop for
        // good, so close it unread. Closing drops the connection rather than waiting for the rest.
        HttpResponse<java.io.InputStream> res = client.send(req, HttpResponse.BodyHandlers.ofInputStream());
        res.body().close();
        return res.statusCode();
    }
}
