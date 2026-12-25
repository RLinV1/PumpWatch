-- What each flagged ticker's price did 1 hour, 1 day and 5 days after the flag (the pipeline's flag-outcomes topic).
-- Read back per score band so the live hit rate of the flags can be measured. Deduped by the data, like V5 and V6.
CREATE TABLE api_flag_outcomes (
    id                  bigserial PRIMARY KEY,
    run_id              text             NOT NULL,
    topic               text             NOT NULL,
    kafka_partition     int              NOT NULL,
    kafka_offset        bigint           NOT NULL,
    ticker              text             NOT NULL,
    raised_at           timestamptz      NOT NULL,
    horizon_minutes     int              NOT NULL,
    measured_at         timestamptz      NOT NULL,
    score               double precision NOT NULL,
    model_version       text             NOT NULL,
    price_at_flag       double precision NOT NULL,
    price_at_horizon    double precision NOT NULL,
    return_at_horizon   double precision NOT NULL,
    peak_return         double precision NOT NULL,
    drawdown_from_peak  double precision NOT NULL,
    dumped              boolean          NOT NULL,
    no_trade_at_horizon boolean          NOT NULL,
    CONSTRAINT api_flag_outcomes_dedupe UNIQUE (run_id, ticker, raised_at, horizon_minutes)
);
CREATE INDEX api_flag_outcomes_recent ON api_flag_outcomes (run_id, raised_at DESC, id DESC);
