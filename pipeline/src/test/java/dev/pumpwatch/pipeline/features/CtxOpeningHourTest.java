package dev.pumpwatch.pipeline.features;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;

class CtxOpeningHourTest {
    static long ms(String iso) {
        return Instant.parse(iso).toEpochMilli();
    }

    /** A mention early in the day, so the hour data began in is not the opening hour. */
    static Ctx startedEarly(String day) {
        return Ctx.EMPTY.add(Agg.mention(ms(day + "T05:00:00Z"), "a", false, 1L));
    }

    @Test
    void anOpeningHourWithNoPreMarketTradesCountsAsHalfAnHourOfVolume() {
        // Jan 2: New York is UTC-5, so 9:30 is 14:30 UTC. 10 shares a minute all session.
        Ctx c = startedEarly("2026-01-02")
                .add(Agg.trade(ms("2026-01-02T14:30:00Z"), 10, 300))
                .add(Agg.trade(ms("2026-01-02T15:00:00Z"), 10, 600));
        // (300 + 600) / (0.5 + 1) hours / 60 = 10 a minute; as two full hours it read 7.5
        assertThat(c.baseline(ms("2026-01-02T16:00:00Z")).volumePerMinute()).isCloseTo(10.0, within(1e-9));
    }

    @Test
    void summerTimeMovesTheOpeningHour() {
        // Jul 1: New York is UTC-4, so 9:30 is 13:30 UTC and 14:00 UTC is an ordinary full hour
        Ctx c = startedEarly("2026-07-01")
                .add(Agg.trade(ms("2026-07-01T13:30:00Z"), 10, 300))
                .add(Agg.trade(ms("2026-07-01T14:40:00Z"), 10, 600));
        assertThat(c.baseline(ms("2026-07-01T15:00:00Z")).volumePerMinute()).isCloseTo(10.0, within(1e-9));
    }

    @Test
    void preMarketAndAfterHoursTradesStayOutOfTheBaseline() {
        Ctx c = startedEarly("2026-01-02")
                .add(Agg.trade(ms("2026-01-02T12:00:00Z"), 10, 50_000)) // 7:00 pre-market
                .add(Agg.trade(ms("2026-01-02T14:10:00Z"), 10, 100)) // 9:10 pre-market
                .add(Agg.trade(ms("2026-01-02T14:31:00Z"), 10, 300))
                .add(Agg.trade(ms("2026-01-02T15:00:00Z"), 10, 600))
                .add(Agg.trade(ms("2026-01-02T21:30:00Z"), 10, 9_000)); // 16:30 after hours
        assertThat(c.hours().get(ms("2026-01-02T14:00:00Z") / Ctx.HOUR_MS).volFromMin()).isEqualTo(31);
        assertThat(c.hours()).doesNotContainKey(ms("2026-01-02T12:00:00Z") / Ctx.HOUR_MS);
        // (300 + 600) over the half-hour opening and one full hour: 10 a minute, the session's rate
        assertThat(c.baseline(ms("2026-01-02T22:00:00Z")).volumePerMinute()).isCloseTo(10.0, within(1e-9));
    }

    @Test
    void sessionBoundsAreNewYorkTimeOnWeekdays() {
        assertThat(Session.regular(ms("2026-01-02T14:29:59Z"))).isFalse();
        assertThat(Session.regular(ms("2026-01-02T14:30:00Z"))).isTrue();
        assertThat(Session.regular(ms("2026-01-02T20:59:59Z"))).isTrue();
        assertThat(Session.regular(ms("2026-01-02T21:00:00Z"))).isFalse();
        assertThat(Session.regular(ms("2026-07-01T13:30:00Z"))).isTrue(); // summer time
        assertThat(Session.regular(ms("2026-01-03T15:00:00Z"))).isFalse(); // Saturday
        assertThat(Session.afterClose(ms("2026-01-02T21:00:00Z"))).isTrue();
        assertThat(Session.afterClose(ms("2026-01-02T20:59:00Z"))).isFalse();
    }

    @Test
    void halfDaysCloseAtOne() {
        // Dec 24, 2026 (Thursday) and Nov 27, 2026 (day after Thanksgiving) close at 13:00 New York time
        assertThat(Session.regular(ms("2026-12-24T17:59:59Z"))).isTrue();
        assertThat(Session.regular(ms("2026-12-24T18:00:00Z"))).isFalse();
        assertThat(Session.afterClose(ms("2026-12-24T20:45:00Z"))).isTrue();
        assertThat(Session.afterClose(ms("2026-11-27T18:00:00Z"))).isTrue();
        assertThat(Session.afterClose(ms("2026-11-26T18:00:00Z"))).isFalse(); // Thanksgiving itself: no trades, no rule
        assertThat(Session.closeMinute(java.time.LocalDate.parse("2025-07-03"))).isEqualTo(13 * 60); // Thursday
        assertThat(Session.closeMinute(java.time.LocalDate.parse("2026-07-03"))).isEqualTo(16 * 60); // the observed holiday
        assertThat(Session.closeMinute(java.time.LocalDate.parse("2027-12-24"))).isEqualTo(16 * 60); // Friday: holiday
        assertThat(Session.closeMinute(java.time.LocalDate.parse("2027-11-26"))).isEqualTo(13 * 60);
        assertThat(Session.closeMinute(java.time.LocalDate.parse("2026-11-20"))).isEqualTo(16 * 60); // an ordinary Friday
    }

    @Test
    void aLateTradeAtTenPastIsAnOrdinaryHourAnywhereElse() {
        Ctx c = startedEarly("2026-01-02").add(Agg.trade(ms("2026-01-02T16:45:00Z"), 10, 600));
        assertThat(c.baseline(ms("2026-01-02T17:00:00Z")).volumePerMinute()).isCloseTo(10.0, within(1e-9));
    }

    @Test
    void mentionsInTheOpeningHourStillCountItAsAFullHour() {
        Ctx c = startedEarly("2026-01-02")
                .add(Agg.mention(ms("2026-01-02T14:05:00Z"), "b", false, 2L))
                .add(Agg.trade(ms("2026-01-02T14:30:00Z"), 10, 300));
        var b = c.baseline(ms("2026-01-02T15:00:00Z"));
        assertThat(b.volumePerMinute()).isCloseTo(10.0, within(1e-9));
        assertThat(b.mentionsPerMinute()).isCloseTo(1 / 60.0, within(1e-9)); // two mention hours, two mentions
    }

    @Test
    void bucketsStoredBeforeTheFieldKeepTheOldFullHour() {
        Map<Long, Ctx.Bucket> hours = new TreeMap<>();
        hours.put(ms("2026-01-02T14:00:00Z") / Ctx.HOUR_MS, new Ctx.Bucket(0, 300));
        Ctx old = new Ctx(hours, java.util.List.of(), ms("2026-01-02T14:59:00Z"), 0);
        assertThat(old.baseline(ms("2026-01-02T15:00:00Z")).volumePerMinute()).isCloseTo(5.0, within(1e-9));
        var json = CtxSerde.read(("{\"hours\":{\"" + (ms("2026-01-02T14:00:00Z") / Ctx.HOUR_MS)
                + "\":{\"mentions\":0.0,\"volume\":300.0}},\"cats\":[],\"latestMs\":5,\"firstMs\":0}")
                .getBytes(StandardCharsets.UTF_8));
        assertThat(json.hours().values().iterator().next().volFromMin()).isZero();
    }

    @Test
    void versionOneBinaryValuesStillRead() throws Exception {
        var buf = new java.io.ByteArrayOutputStream();
        try (var out = new java.io.DataOutputStream(buf)) {
            out.writeByte(1);
            out.writeLong(99);
            out.writeLong(7);
            out.writeInt(1);
            out.writeLong(5);
            out.writeDouble(1);
            out.writeDouble(2);
            out.writeInt(0);
        }
        Ctx c = CtxSerde.read(buf.toByteArray());
        assertThat(c.hours()).containsEntry(5L, new Ctx.Bucket(1, 2, 0));
        assertThat(c.latestMs()).isEqualTo(99);
        assertThat(c.firstMs()).isEqualTo(7);
        assertThat(CtxSerde.read(CtxSerde.write(c))).isEqualTo(c);
    }
}
