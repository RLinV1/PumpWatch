# Spec Delta

## Purpose

Alerts for unusual market activity that sit beside the pump flags: meme rallies, unusual stock and options flow, block trades and fast run-ups.

## ADDED Requirements

### Requirement: Signals are separate from flags
The pipeline SHALL publish market signals to the `signals` topic only, and SHALL NOT change any score or flag because of them.

#### Scenario: Signals off
- **WHEN** `pipeline.signals.enabled` is false
- **THEN** the signal stage is not built and nothing is published to `signals`

### Requirement: Hype
The pipeline SHALL raise `hype` when the last hour has at least `hype-crowd` (5) organic mentions and the price rose at least `hype-return` (10%) over that hour, at most once per `cooldown` (1 hour) per ticker.

#### Scenario: Meme rally
- **WHEN** 8 ordinary accounts talk about a ticker and it is up 14% in the hour
- **THEN** a `hype` signal names both numbers

#### Scenario: Pushed move
- **WHEN** a ticker is up 40% in the hour but only 2 ordinary accounts talk about it
- **THEN** no `hype` signal is raised

### Requirement: Unusual volume
The pipeline SHALL raise `unusual-volume` when the last hour traded at least `volume-ratio` (5) times the stock's own usual pace and at least `volume-dollars` ($100K) changed hands in it.

#### Scenario: Thin stock
- **WHEN** a stock trades 40 times its usual pace but only $5K changes hands
- **THEN** no signal is raised

### Requirement: Block trade
The pipeline SHALL raise `block-trade` for one trade of at least `block-dollars` ($500K) that is also at least `block-share-of-day` (1%) of the average dollar volume of the last 20 known days, or at least `block-dollars-no-history` ($1M) when fewer than 5 days are known.

#### Scenario: Liquid stock
- **WHEN** a $600K trade prints in a stock that trades $2B a day
- **THEN** no signal is raised

### Requirement: Run-ups
The pipeline SHALL compare each trade of at least `run-up-min-trade-dollars` ($2,000) with the close 1, 5 and 21 sessions before the trade's New York date and raise `run-up-day` (15%), `run-up-week` (30%) and `run-up-month` (50%) at most once per kind per day. Closes come from daily bars when present and otherwise from the last trade the stage saw that day.

#### Scenario: Odd lot
- **WHEN** a $150 trade prints 50% above the last close
- **THEN** no run-up is raised

#### Scenario: Short history
- **WHEN** only 3 past sessions are known
- **THEN** only `run-up-day` can fire

### Requirement: Unusual options
The pipeline SHALL raise `unusual-options` once per day when calls traded at least `call-volume-jump` (3) times the previous session and at least `min-call-volume` (1,000), when one contract traded at least `contract-volume-over-oi` (2) times its open interest and at least `min-contract-volume` (500), or when calls outnumber puts `call-put-ratio` (4) to 1 with at least `min-calls-for-ratio` (2,000) calls. The summary SHALL name each reason and say when the feed is delayed.

#### Scenario: Ordinary chain
- **WHEN** 2,500 calls and 2,000 puts trade against 2,200 calls the session before
- **THEN** no signal is raised

### Requirement: Alpaca signals source
When `pumpwatch.sources.alpaca-signals.enabled` is true, the connectors SHALL publish the last 45 finished daily bars of each watchlist ticker once per New York day, and during market hours (weekdays 09:35 to 16:15 New York) one options summary per ticker every 15 minutes. It SHALL refuse to start without keys or with a feed other than `indicative` or `opra`, and SHALL never log credentials.

#### Scenario: Weekend
- **WHEN** the source polls on a Saturday
- **THEN** it reads daily bars only

### Requirement: Signals endpoint
The API SHALL store each signal once per run, ticker, kind and time, and SHALL serve them newest first at `GET /api/v1/signals`, live unless a `runId` is given, filtered by optional `ticker` and `kind`.

#### Scenario: Unknown kind
- **WHEN** `kind=moon` is requested
- **THEN** the API answers 400
