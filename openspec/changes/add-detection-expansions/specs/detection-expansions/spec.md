# Spec Delta

## Purpose

Widens what the detector looks at (longer price moves, post content, accounts pushing many tickers) and gives the owner ways to check flags against what happened next and against real data.

## ADDED Requirements

### Requirement: 60 minute view
rules-v1 SHALL score each 5 minute window against its own market terms, a 30 minute view and a 60 minute view, and SHALL use the highest.

#### Scenario: Hour-long climb
- **WHEN** a price climbs 15% over an hour without 5% in any 5 or 30 minute stretch
- **THEN** the 60 minute price jump row fires

### Requirement: Promo score
When a promo model path is set, the Bluesky connector SHALL attach the model's probability to each kept post without keeping its text, and the pipeline SHALL report the share of scored posts at 0.5 or more as `promoShare`.

#### Scenario: No model
- **WHEN** no promo model is set
- **THEN** posts carry no promo field and `promoShare` is 0

#### Scenario: Unreadable model
- **WHEN** the promo model path is set but cannot be read
- **THEN** the connector fails to start

### Requirement: Organic crowd
rules-v1 SHALL take 65 points off when the last hour holds 5 or more organic mentions (established account, own words, not promotional, not a multi-ticker pusher), whatever share of the hour's mentions they are. The new-account and copied-post rows SHALL start at a share of 0.5 (5 points) and 0.8 (10 points).

#### Scenario: Meme rally
- **WHEN** a small cap rallies 30% on heavy volume while established accounts post about it in their own words
- **THEN** no flag is raised

#### Scenario: Messy meme rally
- **WHEN** the same rally's chatter also includes posts from new accounts with copied text, but 5 or more organic mentions in the hour
- **THEN** the organic crowd row still fires

#### Scenario: Coordinated push
- **WHEN** nearly all of a ticker's posts come from new accounts with copied text
- **THEN** the organic crowd row does not fire and the new-account and copied-post rows add their points

### Requirement: Pump-and-dump shape
With `pipeline.dump-shape: true` (default false), rules-v1 SHALL stop counting the news coverage, 8-K filing and catalyst-before-the-move rows on a window whose last hour ran up at least 20% (`runUp60`, lowest close to the highest close after it, over 12 back-to-back 5 minute windows) and has given back at least half of that run-up (`giveBack60`), and SHALL list the rule "gave back the run-up" with 0 points on that window. The organic crowd row SHALL still count.

#### Scenario: Pump with a press release
- **WHEN** a wire story lands minutes before a small cap triples on heavy volume, and the price falls back by more than half of the gain within the hour
- **THEN** the windows after the fall score without the news deductions and are flagged

#### Scenario: Setting off
- **WHEN** `pipeline.dump-shape` is false, the default
- **THEN** the news deductions count whatever the price did, and anomaly-v1 never drops them

#### Scenario: News move that holds
- **WHEN** a filing or news story comes before a move and the price holds its gain
- **THEN** the news deductions count

### Requirement: Cross-ticker campaigns
Each mention SHALL carry how many other watchlist tickers the same author mentioned in the 24 hours before, and `campaignShare` SHALL be the share of mentions whose author pushed at least 2 others.

### Requirement: Flag outcomes
For every flag, the pipeline SHALL publish to `flag-outcomes` the price at 1 hour, 1 day and 5 days, the return, the post-flag high and whether the price fell 25% or more from that high.

### Requirement: Owner-run data tools
`pumpml bars-fetch` SHALL read Alpaca keys from the environment only, SHALL never print or write them, and SHALL record which episodes returned no bars.
