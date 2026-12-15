# Spec Delta

## Purpose

Adds an opt-in rule: news stops lowering the score of a view that began well after the story.

## ADDED Requirements

### Requirement: Opt-in stale news

With `pipeline.stale-news: true` (default false), rules-v1 SHALL drop the news coverage, 8-K filing and
catalyst-before-the-move rows from a table when `minutesSinceCatalyst` is at least the table's span plus 20 minutes
(25 for the 5 minute table, 50 for the 30 minute table, 80 for the 60 minute table), and SHALL list the rule "move
started after the news" with 0 points when that drops a row that would have fired. The organic crowd row SHALL still
count. A window without `minutesSinceCatalyst` SHALL keep its news rows.

#### Scenario: Setting off

- **WHEN** `pipeline.stale-news` is false, the default
- **THEN** scores are the same as before

#### Scenario: A slow climb after a press release

- **WHEN** the setting is on, the 30 minute view scores 75 from market terms, the window has news coverage and the
  latest story is 50 minutes old
- **THEN** the score is 75 and the flag lists "move started after the news"

#### Scenario: Story still fresh for the view

- **WHEN** the same window's latest story is 49 minutes old
- **THEN** the 30 minute table still takes the news rows off and the score is 40
