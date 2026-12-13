-- Market signals (hype, unusual volume, block trades, run-ups, unusual options). They sit beside the flags and never
-- change them. Deduped by the data, like V5: the same run, ticker, kind and time is stored once.
CREATE TABLE api_signals (
    id              bigserial PRIMARY KEY,
    run_id          text        NOT NULL,
    topic           text        NOT NULL,
    kafka_partition int         NOT NULL,
    kafka_offset    bigint      NOT NULL,
    ticker          text        NOT NULL,
    kind            text        NOT NULL,
    raised_at       timestamptz NOT NULL,
    summary         text        NOT NULL,
    measures        jsonb       NOT NULL,
    CONSTRAINT api_signals_dedupe UNIQUE (run_id, ticker, kind, raised_at)
);
CREATE INDEX api_signals_recent ON api_signals (run_id, raised_at DESC, id DESC);
