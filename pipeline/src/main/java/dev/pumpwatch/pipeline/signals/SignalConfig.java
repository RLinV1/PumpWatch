package dev.pumpwatch.pipeline.signals;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * {@code pipeline.signals.*}: when each market signal fires. Every threshold compares a stock with its own history
 * (its usual trading pace, its usual day, its own past closes) or with plain dollar and contract counts.
 *
 * <ul>
 *   <li>Hype: at least {@code hypeCrowd} ordinary accounts (organicCrowd) talk about it and it rose {@code hypeReturn}
 *       in the last hour.</li>
 *   <li>Unusual volume: the last hour traded {@code volumeRatio} times the stock's usual pace and at least
 *       {@code volumeDollars} changed hands.</li>
 *   <li>Block trade: one trade of {@code blockDollars} or more that is also {@code blockShareOfDay} of a normal day's
 *       dollar volume ({@code blockDollarsNoHistory} when fewer than 5 past days are known).</li>
 *   <li>Run-ups: price against the close one, 5 and 21 sessions back; a trade smaller than
 *       {@code runUpMinTradeDollars} never sets one off, so a single odd-lot print cannot.</li>
 *   <li>Unusual options: calls traded {@code callVolumeJump} times the previous session (and {@code minCallVolume}
 *       or more), one contract traded {@code contractVolumeOverOi} times its open interest ({@code minContractVolume}
 *       or more), or calls outnumber puts {@code callPutRatio} to 1 ({@code minCallsForRatio} calls or more).</li>
 *   <li>Dump (opt-in, {@code dumpEnabled}): today's high was {@code dumpRunUp} or more above the last close, and a trade
 *       of {@code runUpMinTradeDollars} or more is now {@code dumpDrawdown} or more below that high. It is the second half of
 *       a pump and dump, the moment holders are left with the loss. Off until real data shows how often normal stocks
 *       do this.</li>
 * </ul>
 * Hype, unusual volume and block trades wait {@code cooldown} before firing again for a ticker; run-ups, options and
 * dumps fire at most once per kind per New York trading day.
 */
@ConfigurationProperties("pipeline.signals")
public record SignalConfig(@DefaultValue("true") boolean enabled,
                           @DefaultValue("5") double hypeCrowd,
                           @DefaultValue("0.10") double hypeReturn,
                           @DefaultValue("5") double volumeRatio,
                           @DefaultValue("100000") double volumeDollars,
                           @DefaultValue("500000") double blockDollars,
                           @DefaultValue("0.01") double blockShareOfDay,
                           @DefaultValue("1000000") double blockDollarsNoHistory,
                           @DefaultValue("0.15") double runUpDay,
                           @DefaultValue("0.30") double runUpWeek,
                           @DefaultValue("0.50") double runUpMonth,
                           @DefaultValue("2000") double runUpMinTradeDollars,
                           @DefaultValue("3") double callVolumeJump,
                           @DefaultValue("1000") double minCallVolume,
                           @DefaultValue("2") double contractVolumeOverOi,
                           @DefaultValue("500") double minContractVolume,
                           @DefaultValue("4") double callPutRatio,
                           @DefaultValue("2000") double minCallsForRatio,
                           @DefaultValue("PT1H") Duration cooldown,
                           @DefaultValue("America/New_York") String marketZone,
                           @DefaultValue("false") boolean dumpEnabled,
                           @DefaultValue("0.30") double dumpRunUp,
                           @DefaultValue("0.25") double dumpDrawdown) {

    /** The same values as the {@code @DefaultValue}s, for tests and callers without Spring. */
    public static SignalConfig defaults() {
        return new SignalConfig(true, 5, 0.10, 5, 100_000, 500_000, 0.01, 1_000_000, 0.15, 0.30, 0.50, 2000, 3, 1000,
                2, 500, 4, 2000, Duration.ofHours(1), "America/New_York", false, 0.30, 0.25);
    }

    public static SignalConfig off() {
        var d = defaults();
        return new SignalConfig(false, d.hypeCrowd, d.hypeReturn, d.volumeRatio, d.volumeDollars, d.blockDollars,
                d.blockShareOfDay, d.blockDollarsNoHistory, d.runUpDay, d.runUpWeek, d.runUpMonth,
                d.runUpMinTradeDollars, d.callVolumeJump, d.minCallVolume, d.contractVolumeOverOi,
                d.minContractVolume, d.callPutRatio, d.minCallsForRatio, d.cooldown, d.marketZone, d.dumpEnabled,
                d.dumpRunUp, d.dumpDrawdown);
    }

    /** This configuration with the opt-in dump signal switched on. */
    public SignalConfig withDump() {
        return new SignalConfig(enabled, hypeCrowd, hypeReturn, volumeRatio, volumeDollars, blockDollars, blockShareOfDay,
                blockDollarsNoHistory, runUpDay, runUpWeek, runUpMonth, runUpMinTradeDollars, callVolumeJump,
                minCallVolume, contractVolumeOverOi, minContractVolume, callPutRatio, minCallsForRatio, cooldown,
                marketZone, true, dumpRunUp, dumpDrawdown);
    }
}
