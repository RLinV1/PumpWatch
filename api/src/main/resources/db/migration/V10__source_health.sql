-- The latest health report per connector (source-health topic), for the terminal's coverage view.
CREATE TABLE api_source_health (
    source          text        PRIMARY KEY,
    healthy         boolean     NOT NULL,
    unhealthy_since timestamptz,
    reported_at     timestamptz NOT NULL
);
