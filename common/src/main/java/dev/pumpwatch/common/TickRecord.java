package dev.pumpwatch.common;

import com.fasterxml.jackson.annotation.JsonIgnore;
import java.math.BigDecimal;
import java.time.Instant;

/**
 * One trade print. A heartbeat (size 0, exchange {@link #HEARTBEAT}) carries no trade: the connector sends one per
 * ticker while its live stream is current, so the feature windows close when the market goes quiet instead of waiting
 * for the next trade. {@link Validator#validate(TickRecord)} rejects heartbeats, so every consumer that wants trades
 * skips them; the feature stage reads them with {@link Validator#validateHeartbeat(TickRecord)}.
 */
public record TickRecord(int schemaVersion, Instant eventTime, Instant ingestTime, String ticker, BigDecimal price,
                         long size, String exchange) {
    public static final String HEARTBEAT = "heartbeat";

    public static TickRecord heartbeat(Instant at, String ticker) {
        return new TickRecord(SchemaVersions.TICK, at, at, ticker, BigDecimal.ONE, 0, HEARTBEAT);
    }

    @JsonIgnore
    public boolean isHeartbeat() {
        return size == 0 && HEARTBEAT.equals(exchange);
    }
}
