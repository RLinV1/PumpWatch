package dev.pumpwatch.api.alerts;

import dev.pumpwatch.api.Views.FlagView;
import java.time.Instant;
import java.util.List;
import java.util.Map;

interface AlertStore {
    record Due(long id, String channel, String payload, int attempts) {}

    /**
     * Runs one channel's planning while no other API instance plans that channel, so two instances never both pass the
     * same ticker's cooldown. False, without running it, when another instance holds the channel; it plans next tick.
     */
    default boolean planExclusively(String channel, Runnable work) {
        work.run();
        return true;
    }

    /** Live-run flags newer than since that this channel has not decided yet, oldest first. */
    List<FlagView> pendingFlags(String channel, Instant since, int limit);

    Map<String, Instant> lastAlerted(String channel);

    /** Score of the newest alert per ticker at or after since (suppressed flags do not count). */
    default Map<String, Double> lastAlertedScores(String channel, Instant since) {
        return Map.of();
    }

    /** As {@link #lastAlerted(String)}, reading only alerts at or after since: older ones cannot affect a cooldown. */
    default Map<String, Instant> lastAlerted(String channel, Instant since) {
        return lastAlerted(channel);
    }

    int singlesSince(String channel, Instant since);

    /** Digest messages created on this channel at or after since. */
    int digestsSince(String channel, Instant since);

    /** Records the flag and queues one message, atomically. False if the flag was already decided on this channel. */
    boolean enqueueSingle(String channel, FlagView flag, String payload, Instant now);

    /** Records all flags and queues one digest. Flags already decided are skipped. */
    void enqueueDigest(String channel, List<FlagView> flags, String payload, Instant now);

    void suppress(String channel, List<FlagView> flags);

    /**
     * Due messages, oldest first, at most {@code perChannel} from each channel: a dead webhook with a long queue must
     * not fill the batch and hold back the healthy channels behind it.
     */
    List<Due> due(Instant now, int perChannel);

    /**
     * Marks a due message as being sent, before the send. False if another run or instance has already taken it, so
     * two schedulers never post the same message.
     */
    boolean claim(long id, Instant now);

    /**
     * Messages taken before staleBefore and never marked sent or failed: the process stopped mid-send, so the outcome
     * is unknown. With resend they become due again, their text opened by {@code note}; without it they are marked
     * failed and never sent again. Returns how many were found.
     */
    int recoverInterrupted(Instant staleBefore, Instant now, boolean resend, String note);

    void markSent(long id, Instant now);

    /** nextAttempt null means give up; otherwise the message is due again then. */
    void markFailed(long id, String error, Instant nextAttempt);
}
