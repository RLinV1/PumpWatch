package dev.pumpwatch.connectors.alpacasignals;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.pumpwatch.common.DailyBar;
import dev.pumpwatch.common.OptionsActivity;
import dev.pumpwatch.common.Topics;
import dev.pumpwatch.common.Validator;
import dev.pumpwatch.connectors.alpaca.HttpTradeHistory;
import dev.pumpwatch.connectors.core.RateLimiter;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class AlpacaSignalsConnectorTest {
    /** Wednesday 4 March 2026, 11:00 New York. */
    static final Instant NOW = Instant.parse("2026-03-04T16:00:00Z");

    static final String BARS = """
            {"bars":{"ABC":[{"t":"2026-03-02T05:00:00Z","o":1.0,"h":1.2,"l":0.9,"c":1.1,"v":1000000,"n":10,"vw":1.05},
                            {"t":"2026-03-03T05:00:00Z","o":1.1,"h":1.5,"l":1.1,"c":1.4,"v":3000000,"n":30,"vw":1.3}]},
             "next_page_token":null}""";
    static final String CONTRACTS = """
            {"option_contracts":[
              {"symbol":"ABC260320C00002000","open_interest":"800","type":"call"},
              {"symbol":"ABC260320P00001000","open_interest":"1500","type":"put"},
              {"symbol":"ABC260417C00003000","open_interest":null,"type":"call"}],
             "next_page_token":null}""";
    static final String SNAPS_1 = """
            {"snapshots":{
              "ABC260320C00002000":{"dailyBar":{"t":"2026-03-04T05:00:00Z","o":0.2,"h":0.4,"l":0.2,"c":0.35,"v":4000,"vw":0.3},
                                    "prevDailyBar":{"t":"2026-03-03T05:00:00Z","c":0.2,"v":500},"impliedVolatility":1.4},
              "ABC260320P00001000":{"dailyBar":{"t":"2026-03-04T05:00:00Z","c":0.05,"v":300,"vw":0.06},
                                    "prevDailyBar":{"t":"2026-03-03T05:00:00Z","c":0.05,"v":200}}},
             "next_page_token":"p2"}""";
    static final String SNAPS_2 = """
            {"snapshots":{
              "ABC260417C00003000":{"dailyBar":{"t":"2026-03-03T05:00:00Z","c":0.1,"v":250}},
              "not-an-option":{"dailyBar":{"t":"2026-03-04T05:00:00Z","v":9}}},
             "next_page_token":null}""";

    static AlpacaSignalsProperties props(boolean options) {
        return new AlpacaSignalsProperties(true, 6000, "K", "S", true, "iex", 45, options, "indicative", 60,
                Duration.ofMinutes(15), 30, "https://data.example", "https://trading.example");
    }

    record Sent(String topic, String key, Object record) {}

    @Test
    void publishesBarsOncePerDayAndOneOptionsSummaryPerTickerEachPoll() throws Exception {
        var uris = new ArrayList<URI>();
        HttpTradeHistory.Http http = (uri, key, secret) -> {
            uris.add(uri);
            assertThat(key + "/" + secret).isEqualTo("K/S");
            String p = uri.getPath();
            String body = p.equals("/v2/stocks/bars") ? BARS : p.equals("/v2/options/contracts") ? CONTRACTS
                    : uri.getQuery().contains("page_token=p2") ? SNAPS_2 : SNAPS_1;
            return new HttpTradeHistory.Response(200, body, null);
        };
        var data = new HttpMarketData(http, props(true), new RateLimiter(6000, Clock.systemUTC()), Clock.systemUTC());
        var c = new AlpacaSignalsConnector(props(true), List.of("abc"), data, null, Clock.systemUTC());
        var sent = new ArrayList<Sent>();
        c.poll(NOW, (t, k, r) -> sent.add(new Sent(t, k, r)));

        var bars = sent.stream().filter(s -> s.topic().equals(Topics.DAILY_BARS)).map(s -> (DailyBar) s.record()).toList();
        assertThat(bars).extracting(DailyBar::day).containsExactly("2026-03-02", "2026-03-03");
        bars.forEach(b -> assertThat(Validator.validate(b)).isEmpty());
        assertThat(uris.get(0).toString()).startsWith("https://data.example/v2/stocks/bars?symbols=ABC&timeframe=1Day")
                .contains("start=2026-01-18").contains("end=2026-03-03").contains("feed=iex");

        var options = sent.stream().filter(s -> s.topic().equals(Topics.OPTIONS_ACTIVITY)).toList();
        assertThat(options).hasSize(1);
        assertThat(options.get(0).key()).isEqualTo("ABC");
        var o = (OptionsActivity) options.get(0).record();
        assertThat(Validator.validate(o)).isEmpty();
        assertThat(o.callVolume()).isEqualTo(4000);
        assertThat(o.prevCallVolume()).as("the April call did not trade today: its bar is the last session").isEqualTo(750);
        assertThat(o.putVolume()).isEqualTo(300);
        assertThat(o.callPremium()).isEqualTo(4000 * 0.3 * 100, org.assertj.core.data.Offset.offset(1e-6));
        assertThat(o.callOpenInterest()).isEqualTo(800);
        assertThat(o.contracts()).isEqualTo(3);
        assertThat(o.top()).extracting(OptionsActivity.Contract::symbol)
                .containsExactly("ABC260320C00002000", "ABC260320P00001000");
        assertThat(o.top().get(0).strike()).isEqualTo(2.0);
        assertThat(o.top().get(0).expiration()).isEqualTo("2026-03-20");
        assertThat(o.top().get(0).openInterest()).isEqualTo(800);
        assertThat(o.feed()).isEqualTo("indicative");
        assertThat(uris).anySatisfy(u -> assertThat(u.toString())
                .startsWith("https://trading.example/v2/options/contracts?underlying_symbols=ABC&status=active"));
        assertThat(uris).anySatisfy(u -> assertThat(u.toString())
                .startsWith("https://data.example/v1beta1/options/snapshots/ABC?feed=indicative"));

        uris.clear();
        sent.clear();
        c.poll(NOW.plus(Duration.ofMinutes(15)), (t, k, r) -> sent.add(new Sent(t, k, r)));
        assertThat(sent).extracting(Sent::topic).containsExactly(Topics.OPTIONS_ACTIVITY);
        assertThat(uris).noneSatisfy(u -> assertThat(u.getPath()).isIn("/v2/stocks/bars", "/v2/options/contracts"));
    }

    @Test
    void oneSymbolFailingDoesNotStopOptionsForTheOthers() throws Exception {
        var calls = new ArrayList<String>();
        HttpTradeHistory.Http http = (uri, key, secret) -> {
            calls.add(uri.getPath());
            String q = uri.getQuery() == null ? "" : uri.getQuery();
            boolean bad = q.contains("underlying_symbols=BAD") || uri.getPath().endsWith("/snapshots/BAD");
            if (bad) return new HttpTradeHistory.Response(422, "{}", null);
            String p = uri.getPath();
            String body = p.equals("/v2/stocks/bars") ? BARS : p.equals("/v2/options/contracts") ? CONTRACTS
                    : q.contains("page_token=p2") ? SNAPS_2 : SNAPS_1;
            return new HttpTradeHistory.Response(200, body, null);
        };
        var data = new HttpMarketData(http, props(true), new RateLimiter(6000, Clock.systemUTC()), Clock.systemUTC());
        var c = new AlpacaSignalsConnector(props(true), List.of("BAD", "ABC"), data, null, Clock.systemUTC());
        var sent = new ArrayList<Sent>();
        c.poll(NOW, (t, k, r) -> sent.add(new Sent(t, k, r)));
        assertThat(sent).filteredOn(s -> s.topic().equals(Topics.OPTIONS_ACTIVITY)).extracting(Sent::key)
                .containsExactly("ABC");

        calls.clear();
        c.poll(NOW.plus(Duration.ofMinutes(15)), (t, k, r) -> true);
        assertThat(calls).as("open interest is not reloaded for every symbol each cycle because one failed")
                .doesNotContain("/v2/options/contracts");
    }

    @Test
    void outsideMarketHoursOnlyBarsAreRead() throws Exception {
        var paths = new ArrayList<String>();
        HttpTradeHistory.Http http = (uri, key, secret) -> {
            paths.add(uri.getPath());
            return new HttpTradeHistory.Response(200, BARS, null);
        };
        var data = new HttpMarketData(http, props(true), new RateLimiter(6000, Clock.systemUTC()), Clock.systemUTC());
        var c = new AlpacaSignalsConnector(props(true), List.of("ABC"), data, null, Clock.systemUTC());
        c.poll(Instant.parse("2026-03-07T16:00:00Z"), (t, k, r) -> true); // a Saturday
        assertThat(paths).containsExactly("/v2/stocks/bars");
        assertThat(AlpacaSignalsConnector.marketHours(Instant.parse("2026-03-04T14:00:00Z"))).as("09:00 NY").isFalse();
        assertThat(AlpacaSignalsConnector.marketHours(Instant.parse("2026-03-04T21:00:00Z"))).as("16:00 NY").isTrue();
    }

    @Test
    void aRateLimitIsRetriedAndOtherErrorsFail() throws Exception {
        var calls = new int[1];
        HttpTradeHistory.Http http = (uri, key, secret) -> calls[0]++ == 0
                ? new HttpTradeHistory.Response(429, "", "1") : new HttpTradeHistory.Response(200, BARS, null);
        var data = new HttpMarketData(http, props(false), new RateLimiter(6000, Clock.systemUTC()), Clock.systemUTC());
        assertThat(data.dailyBars(List.of("ABC"), LocalDate.parse("2026-03-01"), LocalDate.parse("2026-03-03"))).hasSize(2);

        HttpTradeHistory.Http down = (uri, key, secret) -> new HttpTradeHistory.Response(403, "{}", null);
        var bad = new HttpMarketData(down, props(false), new RateLimiter(6000, Clock.systemUTC()), Clock.systemUTC());
        assertThatThrownBy(() -> bad.snapshots("ABC", LocalDate.parse("2026-03-04"), LocalDate.parse("2026-05-01")))
                .hasMessageContaining("HTTP 403").hasMessageNotContaining("K");
    }

    @Test
    void refusesToStartWithoutKeysOrWithAnUnknownFeed() {
        var noKeys = new AlpacaSignalsProperties(true, 40, "", "", true, "iex", 45, true, "indicative", 60,
                Duration.ofMinutes(15), 30, "d", "t");
        assertThatThrownBy(() -> AlpacaSignalsConnector.validate(noKeys, List.of("ABC"))).hasMessageContaining("ALPACA_KEY_ID");
        var feed = new AlpacaSignalsProperties(true, 40, "K", "S", true, "iex", 45, true, "sip", 60,
                Duration.ofMinutes(15), 30, "d", "t");
        assertThatThrownBy(() -> AlpacaSignalsConnector.validate(feed, List.of("ABC"))).hasMessageContaining("indicative or opra");
        assertThat(props(true).toString()).doesNotContain("K,").doesNotContain("S,");
    }

    @Test
    void occSymbolsParse() {
        var o = HttpMarketData.Occ.parse("SPY260320P00512500");
        assertThat(o).isEqualTo(new HttpMarketData.Occ("SPY", "2026-03-20", "put", 512.5));
        assertThat(HttpMarketData.Occ.parse("SPY")).isNull();
        assertThat(OptionsAggregator.aggregate("ABC", "opra", List.of(), Map.of(), NOW)).isNull();
    }

    @Test
    void aFailingBarsFeedDoesNotStopOptionsActivity() throws Exception {
        HttpTradeHistory.Http http = (uri, key, secret) -> {
            String p = uri.getPath();
            if (p.equals("/v2/stocks/bars")) return new HttpTradeHistory.Response(403, "{}", null);
            String body = p.equals("/v2/options/contracts") ? CONTRACTS
                    : uri.getQuery().contains("page_token=p2") ? SNAPS_2 : SNAPS_1;
            return new HttpTradeHistory.Response(200, body, null);
        };
        var data = new HttpMarketData(http, props(true), new RateLimiter(6000, Clock.systemUTC()), Clock.systemUTC());
        var c = new AlpacaSignalsConnector(props(true), List.of("abc"), data, null, Clock.systemUTC());
        var sent = new ArrayList<Sent>();
        c.poll(NOW, (t, k, r) -> sent.add(new Sent(t, k, r)));
        assertThat(sent).extracting(Sent::topic).containsExactly(Topics.OPTIONS_ACTIVITY);
    }

    @Test
    void anUnreadableTimeSkipsOneItemNotTheCycle() throws Exception {
        String bars = BARS.replace("\"t\":\"2026-03-02T05:00:00Z\"", "\"t\":\"yesterday\"");
        String snaps = SNAPS_1.replace("\"dailyBar\":{\"t\":\"2026-03-04T05:00:00Z\",\"c\":0.05",
                "\"dailyBar\":{\"c\":0.05").replace("\"next_page_token\":\"p2\"", "\"next_page_token\":null");
        var fetched = new java.util.concurrent.atomic.AtomicInteger();
        HttpTradeHistory.Http http = (uri, key, secret) -> {
            String p = uri.getPath();
            return new HttpTradeHistory.Response(200, p.equals("/v2/stocks/bars") ? bars
                    : p.equals("/v2/options/contracts") ? CONTRACTS : snaps, null);
        };
        var data = new HttpMarketData(http, props(true), new RateLimiter(6000, Clock.systemUTC()), Clock.systemUTC());
        data.onFetched(fetched::incrementAndGet);
        var c = new AlpacaSignalsConnector(props(true), List.of("ABC"), data, null, Clock.systemUTC());
        var sent = new ArrayList<Sent>();
        c.poll(NOW, (t, k, r) -> sent.add(new Sent(t, k, r)));
        assertThat(sent).filteredOn(s -> s.topic().equals(Topics.DAILY_BARS)).extracting(s -> ((DailyBar) s.record()).day())
                .containsExactly("2026-03-03");
        var o = (OptionsActivity) sent.stream().filter(s -> s.topic().equals(Topics.OPTIONS_ACTIVITY)).findFirst()
                .orElseThrow().record();
        assertThat(o.putVolume()).as("a put bar with no time is not today's").isZero();
        assertThat(fetched.get()).as("every response counts as a fetch for health").isEqualTo(3);
    }

    @Test
    void openInterestIsRetriedLaterTheSameDayWhenEverySymbolFailed() throws Exception {
        var contractCalls = new java.util.concurrent.atomic.AtomicInteger();
        HttpTradeHistory.Http http = (uri, key, secret) -> {
            String p = uri.getPath();
            if (p.equals("/v2/options/contracts")) {
                return contractCalls.incrementAndGet() == 1 ? new HttpTradeHistory.Response(503, "", null)
                        : new HttpTradeHistory.Response(200, CONTRACTS, null);
            }
            return new HttpTradeHistory.Response(200, p.equals("/v2/stocks/bars") ? BARS
                    : SNAPS_1.replace("\"next_page_token\":\"p2\"", "\"next_page_token\":null"), null);
        };
        var data = new HttpMarketData(http, props(true), new RateLimiter(6000, Clock.systemUTC()), Clock.systemUTC());
        var c = new AlpacaSignalsConnector(props(true), List.of("ABC"), data, null, Clock.systemUTC());
        c.poll(NOW, (t, k, r) -> true);
        int afterFirst = contractCalls.get();
        c.poll(NOW.plusSeconds(60), (t, k, r) -> true); // inside the retry pause: not asked again
        assertThat(contractCalls.get()).isEqualTo(afterFirst);
        var sent = new ArrayList<Sent>();
        c.poll(NOW.plus(AlpacaSignalsConnector.OPEN_INTEREST_RETRY), (t, k, r) -> sent.add(new Sent(t, k, r)));
        assertThat(contractCalls.get()).isGreaterThan(afterFirst);
        var o = (OptionsActivity) sent.stream().filter(s -> s.topic().equals(Topics.OPTIONS_ACTIVITY)).findFirst()
                .orElseThrow().record();
        assertThat(o.top().get(0).openInterest()).isEqualTo(800);
    }

    @Test
    void timesThatAreNotInstantsReadAsMissing() throws Exception {
        var m = dev.pumpwatch.common.Json.newMapper();
        assertThat(HttpMarketData.time(m.readTree("{\"t\":\"2026-03-04T05:00:00Z\"}"))).isEqualTo(Instant.parse("2026-03-04T05:00:00Z"));
        assertThat(HttpMarketData.time(m.readTree("{\"t\":12}"))).isNull();
        assertThat(HttpMarketData.time(m.readTree("{\"t\":\"soon\"}"))).isNull();
        assertThat(HttpMarketData.time(m.readTree("{}"))).isNull();
    }
}
