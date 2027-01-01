package dev.pumpwatch.pipeline.signals;

import dev.pumpwatch.common.DailyBar;
import dev.pumpwatch.common.Features;
import dev.pumpwatch.common.OptionsActivity;
import dev.pumpwatch.common.SchemaVersions;
import dev.pumpwatch.common.Signal;
import dev.pumpwatch.common.TickRecord;
import dev.pumpwatch.pipeline.features.LongView;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * The signal rules as plain functions over one ticker's {@link State}, so they can be tested without Kafka. Each call
 * returns the new state and the signals that fired.
 */
public final class SignalRules {
    /** Past days kept per ticker: enough for a 21 session month plus gaps. */
    static final int KEEP_DAYS = 40;
    /** Past days needed before a normal day's dollar volume is trusted. */
    static final int MIN_HISTORY_DAYS = 5;
    static final long HOUR_SECONDS = 3600;
    static final long FEATURE_SECONDS = LongView.WINDOW_MINUTES * 60L;

    private SignalRules() {}

    /** One ticker's memory: past days (oldest first), the last hour's 5 minute dollar volumes, and when each kind fired. */
    public record State(List<Day> days, List<Win> hour, Map<String, Fired> fired) {
        public static final State EMPTY = new State(List.of(), List.of(), Map.of());

        public State {
            days = days == null ? List.of() : days;
            hour = hour == null ? List.of() : hour;
            fired = fired == null ? Map.of() : fired;
        }
    }

    /**
     * A trading day. {@code bar} is true once a provider bar set it; then trades no longer change it. {@code high} is 0
     * in state written before it was kept, which reads as unknown.
     */
    public record Day(String day, double close, double dollars, boolean bar, double high) {}

    public record Win(long endSecond, double dollars) {}

    public record Fired(long atMs, String day) {}

    public record Step(State state, List<Signal> signals) {}

    static String day(Instant at, SignalConfig c) {
        return LocalDate.ofInstant(at, ZoneId.of(c.marketZone())).toString();
    }

    public static Step onFeatures(SignalConfig c, State s, Features f) {
        Map<String, Double> v = f.values();
        long end = f.windowEnd().getEpochSecond();
        List<Win> hour = new ArrayList<>();
        for (Win w : s.hour()) if (w.endSecond() > end - HOUR_SECONDS && w.endSecond() < end) hour.add(w);
        hour.add(new Win(end, val(v, "dollarVolume", 0)));
        // Pipeline features hop every 15 seconds. Only back-to-back windows can be summed.
        double hourDollars = hour.stream().filter(w -> (end - w.endSecond()) % FEATURE_SECONDS == 0)
                .mapToDouble(Win::dollars).sum();
        State next = new State(s.days(), hour, s.fired());
        List<Signal> out = new ArrayList<>();
        Instant at = f.windowEnd();

        double crowd = val(v, "organicCrowd", 0), ret60 = val(v, "return60", 0);
        if (crowd >= c.hypeCrowd() && ret60 >= c.hypeReturn() && allowed(c, next, Signal.HYPE, at, false)) {
            next = fire(c, next, Signal.HYPE, at);
            out.add(signal(f.ticker(), at, Signal.HYPE, String.format(Locale.ROOT,
                    "About %.0f organic posts and a %.0f%% rise in the last hour", crowd, 100 * ret60),
                    measures("organicCrowd", crowd, "return60", ret60, "mentions60", val(v, "mentions60", 0),
                            "newAccountShare", val(v, "newAccountShare", 0), "duplicateShare", val(v, "duplicateShare", 0))));
        }

        double ratio = val(v, "volumeRatio60", 1);
        if (ratio >= c.volumeRatio() && hourDollars >= c.volumeDollars()
                && allowed(c, next, Signal.UNUSUAL_VOLUME, at, false)) {
            next = fire(c, next, Signal.UNUSUAL_VOLUME, at);
            out.add(signal(f.ticker(), at, Signal.UNUSUAL_VOLUME, String.format(Locale.ROOT,
                    "Trading at %.1fx its usual pace over the last hour (%s traded), price %s%.0f%%", ratio,
                    dollars(hourDollars), ret60 >= 0 ? "+" : "", 100 * ret60),
                    measures("volumeRatio60", ratio, "dollarVolume60", hourDollars, "return60", ret60)));
        }
        return new Step(next, out);
    }

    public static Step onTick(SignalConfig c, State s, TickRecord t) {
        String today = day(t.eventTime(), c);
        double price = t.price().doubleValue(), notional = price * t.size();
        List<Day> prior = new ArrayList<>(); // newest first, before today
        for (int i = s.days().size() - 1; i >= 0; i--) if (s.days().get(i).day().compareTo(today) < 0) prior.add(s.days().get(i));
        boolean setsClose = !dev.pumpwatch.pipeline.features.Session.afterClose(t.eventTime().toEpochMilli());
        State next = new State(addTrade(s.days(), today, price, notional, setsClose), s.hour(), s.fired());
        List<Signal> out = new ArrayList<>();
        Instant at = t.eventTime();

        if (notional >= c.runUpMinTradeDollars()) {
            Object[][] horizons = {{Signal.RUN_UP_DAY, 0, c.runUpDay(), "since the last close"},
                    {Signal.RUN_UP_WEEK, 4, c.runUpWeek(), "in a week"}, {Signal.RUN_UP_MONTH, 20, c.runUpMonth(), "in a month"}};
            for (Object[] h : horizons) {
                String kind = (String) h[0];
                int back = (int) h[1];
                if (prior.size() <= back) continue;
                Day ref = prior.get(back);
                if (!(ref.close() > 0)) continue; // close unknown
                double ret = price / ref.close() - 1;
                if (ret < (double) h[2] || !allowed(c, next, kind, at, true)) continue;
                next = fire(c, next, kind, at);
                out.add(signal(t.ticker(), at, kind, String.format(Locale.ROOT, "Up %.0f%% %s (%s close %s, now %s)",
                        100 * ret, h[3], ref.day(), price(ref.close()), price(price)),
                        measures("return", ret, "price", price, "referenceClose", ref.close(), "sessionsBack", back + 1.0)));
            }
        }

        if (c.dumpEnabled() && notional >= c.runUpMinTradeDollars() && !prior.isEmpty() && prior.get(0).close() > 0) {
            Day now = next.days().stream().filter(d -> d.day().equals(today)).findFirst().orElse(null);
            double high = now == null ? 0 : now.high();
            double ref = prior.get(0).close();
            double rose = high / ref - 1, fell = price / high - 1;
            if (high > 0 && rose >= c.dumpRunUp() && fell <= -c.dumpDrawdown() && allowed(c, next, Signal.DUMP, at, true)) {
                next = fire(c, next, Signal.DUMP, at);
                out.add(signal(t.ticker(), at, Signal.DUMP, String.format(Locale.ROOT,
                        "Down %.0f%% from today's high of %s after rising %.0f%% from the last close (%s %s, now %s)",
                        -100 * fell, price(high), 100 * rose, prior.get(0).day(), price(ref), price(price)),
                        measures("fromHigh", fell, "highOverClose", rose, "high", high, "price", price, "referenceClose", ref)));
            }
        }

        if (notional >= c.blockDollars()) {
            double normalDay = normalDay(prior);
            boolean big = normalDay > 0 ? notional >= c.blockShareOfDay() * normalDay : notional >= c.blockDollarsNoHistory();
            if (big && allowed(c, next, Signal.BLOCK_TRADE, at, false)) {
                next = fire(c, next, Signal.BLOCK_TRADE, at);
                String share = normalDay > 0
                        ? String.format(Locale.ROOT, ", %.1f%% of a normal day", 100 * notional / normalDay) : "";
                out.add(signal(t.ticker(), at, Signal.BLOCK_TRADE, String.format(Locale.ROOT,
                        "One trade of %,d shares at %s (%s)%s", t.size(), price(price), dollars(notional), share),
                        normalDay > 0
                                ? measures("dollars", notional, "shares", (double) t.size(), "price", price,
                                        "normalDayDollars", normalDay, "shareOfDay", notional / normalDay)
                                : measures("dollars", notional, "shares", (double) t.size(), "price", price)));
            }
        }
        return new Step(next, out);
    }

    public static Step onBar(State s, DailyBar b) {
        List<Day> days = new ArrayList<>();
        for (Day d : s.days()) if (!d.day().equals(b.day())) days.add(d);
        days.add(new Day(b.day(), b.close(), b.close() * b.volume(), true, b.high()));
        return new Step(new State(trim(days), s.hour(), s.fired()), List.of());
    }

    public static Step onOptions(SignalConfig c, State s, OptionsActivity o) {
        List<String> why = new ArrayList<>();
        Map<String, Double> m = new LinkedHashMap<>();
        m.put("callVolume", (double) o.callVolume());
        m.put("putVolume", (double) o.putVolume());
        m.put("prevCallVolume", (double) o.prevCallVolume());
        m.put("callPremium", o.callPremium());
        m.put("putPremium", o.putPremium());
        if (o.callVolume() >= c.minCallVolume() && o.prevCallVolume() > 0
                && o.callVolume() >= c.callVolumeJump() * o.prevCallVolume()) {
            double jump = (double) o.callVolume() / o.prevCallVolume();
            m.put("callVolumeJump", jump);
            why.add(String.format(Locale.ROOT, "%,d calls traded, %.1fx the last session", o.callVolume(), jump));
        }
        OptionsActivity.Contract hot = o.top().stream()
                .filter(k -> k.volume() >= c.minContractVolume() && k.openInterest() > 0
                        && k.volume() >= c.contractVolumeOverOi() * k.openInterest())
                .max(Comparator.comparingDouble(k -> (double) k.volume() / k.openInterest())).orElse(null);
        if (hot != null) {
            m.put("contractVolume", (double) hot.volume());
            m.put("contractOpenInterest", (double) hot.openInterest());
            m.put("contractVolumeOverOi", (double) hot.volume() / hot.openInterest());
            why.add(String.format(Locale.ROOT, "%s %s %s traded %,d against open interest of %,d", hot.expiration(),
                    price(hot.strike()), hot.type(), hot.volume(), hot.openInterest()));
        }
        if (o.callVolume() >= c.minCallsForRatio() && o.callVolume() >= c.callPutRatio() * Math.max(1, o.putVolume())) {
            double ratio = (double) o.callVolume() / Math.max(1, o.putVolume());
            m.put("callPutRatio", ratio);
            why.add(String.format(Locale.ROOT, "calls outnumber puts %.1f to 1", ratio));
        }
        if (why.isEmpty() || !allowed(c, s, Signal.UNUSUAL_OPTIONS, o.eventTime(), true)) return new Step(s, List.of());
        String delayed = "indicative".equals(o.feed()) ? " (free feed, 15 minutes delayed)" : "";
        String summary = "Unusual options: " + String.join("; ", why) + delayed;
        return new Step(fire(c, s, Signal.UNUSUAL_OPTIONS, o.eventTime()),
                List.of(signal(o.ticker(), o.eventTime(), Signal.UNUSUAL_OPTIONS, summary, m)));
    }

    /** Average dollar volume of the last 20 known days, or 0 when fewer than {@link #MIN_HISTORY_DAYS} are known. */
    static double normalDay(List<Day> priorNewestFirst) {
        var known = priorNewestFirst.stream().filter(d -> d.dollars() > 0).limit(20).toList();
        return known.size() < MIN_HISTORY_DAYS ? 0 : known.stream().mapToDouble(Day::dollars).average().orElse(0);
    }

    /**
     * An after-hours print (setsClose false) adds its dollars and can set the high, but keeps the close at the last
     * session price: "since the last close" run-ups compared today's price with a thin evening print. A day whose
     * first print is after hours gets close 0 (unknown).
     */
    private static List<Day> addTrade(List<Day> days, String today, double price, double notional, boolean setsClose) {
        List<Day> out = new ArrayList<>(days);
        for (int i = 0; i < out.size(); i++) {
            Day d = out.get(i);
            if (!d.day().equals(today)) continue;
            if (!d.bar()) out.set(i, new Day(today, setsClose ? price : d.close(), d.dollars() + notional, false,
                    Math.max(d.high(), price)));
            return out;
        }
        // a day first seen after the close (the stage started in the evening) has no known close: 0, and the
        // run-up and dump checks skip a reference day without one
        out.add(new Day(today, setsClose ? price : 0, notional, false, price));
        return trim(out);
    }

    private static List<Day> trim(List<Day> days) {
        List<Day> sorted = new ArrayList<>(days);
        sorted.sort(Comparator.comparing(Day::day));
        return sorted.size() <= KEEP_DAYS ? sorted : List.copyOf(sorted.subList(sorted.size() - KEEP_DAYS, sorted.size()));
    }

    /** Run-ups and options: once per trading day. The rest: once per cooldown. */
    static boolean allowed(SignalConfig c, State s, String kind, Instant at, boolean oncePerDay) {
        Fired f = s.fired().get(kind);
        if (f == null) return true;
        return oncePerDay ? !f.day().equals(day(at, c)) : at.toEpochMilli() - f.atMs() >= c.cooldown().toMillis();
    }

    private static State fire(SignalConfig c, State s, String kind, Instant at) {
        Map<String, Fired> fired = new HashMap<>(s.fired());
        fired.put(kind, new Fired(at.toEpochMilli(), day(at, c)));
        return new State(s.days(), s.hour(), fired);
    }

    private static Signal signal(String ticker, Instant at, String kind, String summary, Map<String, Double> measures) {
        return new Signal(SchemaVersions.SIGNAL, at, Instant.now(), ticker, kind, summary, measures);
    }

    private static Map<String, Double> measures(Object... kv) {
        Map<String, Double> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) m.put((String) kv[i], ((Number) kv[i + 1]).doubleValue());
        return m;
    }

    private static double val(Map<String, Double> v, String k, double fallback) {
        Double d = v.get(k);
        return d == null || !Double.isFinite(d) ? fallback : d;
    }

    static String dollars(double d) {
        if (d >= 1e9) return String.format(Locale.ROOT, "$%.1fB", d / 1e9);
        if (d >= 1e6) return String.format(Locale.ROOT, "$%.1fM", d / 1e6);
        if (d >= 1e3) return String.format(Locale.ROOT, "$%.0fK", d / 1e3);
        return String.format(Locale.ROOT, "$%.0f", d);
    }

    static String price(double p) {
        return String.format(Locale.ROOT, p < 1 ? "$%.4f" : "$%.2f", p);
    }
}
