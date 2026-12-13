# Proposal

## Why

The replay benchmark showed where detection is weak: slow pumps that never jump 5% inside one 5 minute window, and social signals that count posts but not what they say or who is posting across tickers. There was also no way to see what a flagged ticker did afterwards, and no tool to bring real minute bars or new SEC suspension cases into the evaluation.

## What Changes

- Score a 60 minute view next to the 30 minute view in rules-v1.
- Optional promo score on Bluesky posts from a local TF-IDF promo model, turned into a `promoShare` feature and a "promotional language" rule (+10).
- Track each author's watchlist tickers over 24 hours and add a `campaignShare` feature and a "multi-ticker pushers" rule (+5 / +10).
- "Organic crowd" rule (-65): a move that only ordinary accounts are talking about, with no pump markers in the hour's chatter, stays under the flag level. This removes the meme-rally false flags in the replay.
- New `flag-outcomes` topic: the price 1 hour, 1 day and 5 days after each flag, the post-flag high and whether the price gave back 25% or more.
- `pumpml bars-fetch` / `bars-bench`: record Alpaca minute bars for the labeled episodes on the owner's machine and score them with the market rules.
- `pumpml suspensions`: list SEC trading suspensions that are not in the label set, for review.
- Out of scope: OTC price data (needs a paid feed), changing the flag level or the shipped LightGBM decision.

## Capabilities

### New Capabilities
- `detection-expansions`: The features, outcome topic and data tools above.

### Modified Capabilities
<!-- rules-v1 gains rows; the docs table and RuleScorerTest stay in sync. -->

## Impact

- Pipeline: a repartition topic for posts by author (`posts-by-author`), two new state stores (`author-tickers`, `flag-outcome-state`), a new output topic `flag-outcomes` (added to docker-compose).
- Mention and post records gain optional fields; older stored windows still read.
- No new services, keys or paid APIs. Alpaca keys and the promo model stay on the owner's machine.
