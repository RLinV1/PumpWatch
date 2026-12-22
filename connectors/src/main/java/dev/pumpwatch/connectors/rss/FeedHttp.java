package dev.pumpwatch.connectors.rss;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

/** Seam over the conditional GET so tests can fake it. */
interface FeedHttp {
    /** Real feeds are well under 1 MB; a larger body is refused rather than read into the heap. */
    int MAX_BODY_BYTES = 5 * 1024 * 1024;

    record Response(int status, byte[] body, String etag, String lastModified) {}

    Response get(URI uri, String ifNoneMatch, String ifModifiedSince) throws IOException, InterruptedException;

    static FeedHttp jdk(HttpClient client) {
        return (uri, inm, ims) -> {
            var b = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(30))
                    .header("User-Agent", "pumpwatch/0.1 (news ingestion)").GET();
            if (inm != null) b.header("If-None-Match", inm);
            if (ims != null) b.header("If-Modified-Since", ims);
            var r = client.send(b.build(), HttpResponse.BodyHandlers.ofInputStream());
            byte[] body;
            try (var in = r.body()) {
                body = in.readNBytes(MAX_BODY_BYTES + 1);
            }
            if (body.length > MAX_BODY_BYTES) throw new IOException("feed larger than " + MAX_BODY_BYTES + " bytes");
            return new Response(r.statusCode(), body, r.headers().firstValue("ETag").orElse(null),
                    r.headers().firstValue("Last-Modified").orElse(null));
        };
    }
}
