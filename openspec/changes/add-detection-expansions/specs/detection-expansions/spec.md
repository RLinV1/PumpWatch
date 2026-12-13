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
rules-v1 SHALL take 65 points off when the last hour holds 5 or more organic mentions (established account, own words, not promotional, not a multi-ticker pusher) and at most 10% of that hour's mentions carry one of those pump markers.

#### Scenario: Meme rally
- **WHEN** a small cap rallies 30% on heavy volume while only established accounts post about it in their own words
- **THEN** no flag is raised

#### Scenario: Marked chatter
- **WHEN** the same rally's chatter includes more than 10% posts from new accounts, copied text, promotional posts or multi-ticker pushers
- **THEN** the organic crowd row does not fire

### Requirement: Cross-ticker campaigns
Each mention SHALL carry how many other watchlist tickers the same author mentioned in the 24 hours before, and `campaignShare` SHALL be the share of mentions whose author pushed at least 2 others.

### Requirement: Flag outcomes
For every flag, the pipeline SHALL publish to `flag-outcomes` the price at 1 hour, 1 day and 5 days, the return, the post-flag high and whether the price fell 25% or more from that high.

### Requirement: Owner-run data tools
`pumpml bars-fetch` SHALL read Alpaca keys from the environment only, SHALL never print or write them, and SHALL record which episodes returned no bars.
