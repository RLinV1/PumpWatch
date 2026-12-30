package dev.pumpwatch.connectors.rss;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import org.junit.jupiter.api.Test;

class RssDatesTest {
    private static final Instant T = Instant.parse("2026-03-04T21:05:00Z");

    @Test
    void readsTheDateFormsFeedsReallyUse() {
        assertThat(RssSource.parseDate("Wed, 04 Mar 2026 21:05:00 GMT")).isEqualTo(T);
        assertThat(RssSource.parseDate("Wed, 04 Mar 2026 21:05:00 +0000")).isEqualTo(T);
        assertThat(RssSource.parseDate("Wed, 04 Mar 2026 21:05:00 UTC")).isEqualTo(T);
        assertThat(RssSource.parseDate("Wed, 04 Mar 2026 21:05:00 Z")).isEqualTo(T);
        assertThat(RssSource.parseDate("Wed, 4 Mar 2026 16:05:00 -0500")).isEqualTo(T);
        assertThat(RssSource.parseDate("Wed, 04 Mar 2026 16:05 EST")).isEqualTo(T);
        assertThat(RssSource.parseDate("Mon, 04 Mar 2026 21:05:00 GMT")).as("wrong weekday").isEqualTo(T);
        assertThat(RssSource.parseDate("04 Mar 2026 21:05:00 GMT")).as("no weekday").isEqualTo(T);
        assertThat(RssSource.parseDate("wed,  04 mar 2026 21:05:00 gmt")).isEqualTo(T);
        assertThat(RssSource.parseDate("2026-03-04T16:05:00-05:00")).as("ISO 8601").isEqualTo(T);
        assertThat(RssSource.parseDate("2026-03-04T21:05:00Z")).isEqualTo(T);
    }

    @Test
    void rejectsWhatIsNotADate() {
        assertThat(RssSource.parseDate(null)).isNull();
        assertThat(RssSource.parseDate(" ")).isNull();
        assertThat(RssSource.parseDate("yesterday")).isNull();
        assertThat(RssSource.parseDate("Wed, 31 Feb 2026 21:05:00 GMT")).isNull();
    }
}
