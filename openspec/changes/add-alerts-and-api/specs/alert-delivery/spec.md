# Spec Delta

## Purpose

Delivers flags to the operator through chat webhooks without spamming, and makes sure every message carries its evidence and the not-advice notice.

## ADDED Requirements

### Requirement: Webhook delivery
The system SHALL send each flag to every configured webhook with the ticker, score, evidence summary and a link to the ticker's timeline.

#### Scenario: Flag emitted
- **WHEN** a flag is emitted and one webhook is configured
- **THEN** one message with the ticker, score, evidence and link is sent to it

### Requirement: Retry with at-least-once delivery
The system SHALL retry a failed delivery with backoff and SHALL queue each flag at most once per webhook. Webhooks take
no idempotency key, so when a send's outcome is unknown after a read timeout (the receiver may have accepted it) the
message is sent again and can arrive twice. The system SHALL mark a message as being sent before it posts it, so two
schedulers never post the same message. A message still marked as being sent after the claim lease (default 2 minutes)
was cut off by a crash or stop: by default it SHALL be marked failed and not sent again, so a crash never makes it
arrive twice; with `ALERTS_RESEND_AFTER_CRASH=true` it SHALL be sent again, opened by a note that it may be a repeat.

#### Scenario: Temporary failure
- **WHEN** a delivery fails once and then succeeds on retry
- **THEN** the webhook receives the message once

#### Scenario: Unknown outcome
- **WHEN** a send times out after the receiver may have accepted it
- **THEN** the message is retried, and the receiver may see it twice

#### Scenario: Crash mid-send
- **WHEN** the process stops after posting a message and before recording it as sent
- **THEN** after the claim lease the message is marked failed and the receiver sees it once
- **AND** with `ALERTS_RESEND_AFTER_CRASH=true` it is sent again, opened by "Resent after a restart"

### Requirement: Cooldown and digest
The system SHALL respect the per-ticker cooldown, and SHALL combine flags beyond a configured rate into one digest message.
A flag whose score is at least the escalation margin (default 10, the pipeline's re-flag margin) above the highest
score already alerted for its ticker SHALL be sent inside the cooldown, because the pipeline raises such a flag inside
its own cooldown only to report the escalation.

#### Scenario: Escalation inside the cooldown
- **WHEN** a ticker alerted at 70 is flagged again at 82 ten minutes later
- **THEN** the second flag is sent; a second flag at 75 would be held back

#### Scenario: Burst of flags
- **WHEN** more flags arrive in a minute than the configured rate
- **THEN** the extra flags are sent as one digest message

### Requirement: Notice on every message
The system SHALL include the not-advice notice and the model version in every alert.

#### Scenario: Any alert
- **WHEN** an alert is sent
- **THEN** it contains the notice and the model version

### Requirement: Secrets stay secret
The system SHALL read webhook URLs from the environment and SHALL NOT write them to logs, flags or responses.

#### Scenario: Startup
- **WHEN** the notifier starts with a webhook configured
- **THEN** the URL appears in no log line or stored record
