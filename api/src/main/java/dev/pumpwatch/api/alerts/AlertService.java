package dev.pumpwatch.api.alerts;

import dev.pumpwatch.api.Views.FlagView;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Plans (cooldown, digest, dedupe) then delivers from the durable outbox. Log lines carry channel names and ids only:
 * a webhook URL is never logged, stored, or put in an error string.
 */
@Component
@ConditionalOnProperty(prefix = "alerts", name = "enabled", havingValue = "true")
public class AlertService {
    private static final Logger log = LoggerFactory.getLogger(AlertService.class);
    private static final int BATCH = 200;
    private static final int PER_CHANNEL = 50;
    static final String RESENT_NOTE = "Resent after a restart: this alert may have arrived already.\n\n";

    private final AlertStore store;
    private final WebhookSender sender;
    private final AlertProperties props;
    private final Clock clock;

    @Autowired
    AlertService(AlertStore store, WebhookSender sender, AlertProperties props) {
        this(store, sender, props, Clock.systemUTC(), System.getenv().keySet());
    }

    AlertService(AlertStore store, WebhookSender sender, AlertProperties props, Clock clock) {
        this(store, sender, props, clock, Set.of());
    }

    AlertService(AlertStore store, WebhookSender sender, AlertProperties props, Clock clock, Set<String> envNames) {
        this.store = store;
        this.sender = sender;
        this.props = props;
        this.clock = clock;
        AlertProperties.checkFilterNames(envNames, props.channelFilters().size());
        log.info("alerts enabled with {} webhook(s)", props.webhookUrls().size());
    }

    @Scheduled(fixedDelayString = "${alerts.interval:PT5S}")
    public void tick() {
        try {
            plan();
            deliver();
        } catch (RuntimeException e) { // database trouble: try again next tick
            log.warn("alert tick failed: {}", e.getClass().getSimpleName());
        }
    }

    void plan() {
        Instant now = clock.instant();
        for (int i = 0; i < props.webhookUrls().size(); i++) {
            String ch = AlertProperties.channel(i);
            int index = i;
            store.planExclusively(ch, () -> planChannel(index, ch, now));
        }
    }

    private void planChannel(int i, String ch, Instant now) {
        List<FlagView> pending = store.pendingFlags(ch, now.minus(props.maxFlagAge()), BATCH);
        if (pending.isEmpty()) return;
        Instant since = now.minus(props.maxFlagAge()).minus(props.cooldown());
        var plan = AlertPlanner.plan(pending, props.filter(i), store.lastAlerted(ch, since),
                store.lastAlertedScores(ch, since), props.escalationMargin(), store.singlesSince(ch, now.minusSeconds(60)),
                props.cooldown(), props.maxPerMinute());
        plan.singles().forEach(f -> store.enqueueSingle(ch, f, AlertMessages.single(f, props.linkBase()), now));
        // One digest a minute per channel: the flags past max-per-minute wait undecided and go out together in
        // the next digest, rather than as a digest every tick (every 5 seconds) through a long burst.
        if (!plan.digest().isEmpty() && store.digestsSince(ch, now.minusSeconds(60)) == 0)
            store.enqueueDigest(ch, plan.digest(), AlertMessages.digest(plan.digest(), props.linkBase()), now);
        store.suppress(ch, plan.suppressed());
    }

    void deliver() {
        Instant now = clock.instant();
        int cut = store.recoverInterrupted(now.minus(props.claimLease()), now, props.resendAfterCrash(), RESENT_NOTE);
        if (cut > 0) {
            log.warn("{} alert(s) were cut off mid-send by a stop; {}", cut,
                    props.resendAfterCrash() ? "sending again marked as a possible repeat" : "marked failed, not resent");
        }
        var unreachable = new java.util.HashSet<String>();
        for (var d : store.due(now, PER_CHANNEL)) {
            // After a transport error (connect or read timeout) the channel's other messages wait for the next run
            // with no attempt counted, so one dead host does not hold every channel for minutes.
            if (unreachable.contains(d.channel())) continue;
            String url = urlOf(d.channel());
            if (url == null) {
                store.markFailed(d.id(), "channel no longer configured", null);
                continue;
            }
            // Taken before the send: a crash from here until markSent leaves it 'sending', and recoverInterrupted
            // decides it once instead of the next run posting it again. Another instance may have taken it first.
            if (!store.claim(d.id(), clock.instant())) continue;
            String error;
            boolean permanent = false;
            try {
                int status = sender.post(url, d.payload());
                error = status / 100 == 2 ? null : "HTTP " + status;
                // a 4xx other than a timeout or rate limit (a deleted or malformed webhook) will not pass on a retry
                permanent = status / 100 == 4 && status != 408 && status != 429;
            } catch (InterruptedException e) { // shutting down: leave this and the rest due for the next run
                Thread.currentThread().interrupt();
                return;
            } catch (Exception e) {
                error = e.getClass().getSimpleName(); // messages of URI/IO errors can contain the URL
                if (e instanceof java.io.IOException) unreachable.add(d.channel());
                // A read timeout means the request went out and the receiver may have posted it. Like a send cut off
                // by a stop, it is not sent again unless resend-after-crash allows a possible repeat.
                if (e instanceof java.net.http.HttpTimeoutException && !(e instanceof java.net.http.HttpConnectTimeoutException)
                        && !props.resendAfterCrash()) {
                    error = "read timeout, may have been delivered";
                    permanent = true;
                }
            }
            if (error == null) {
                store.markSent(d.id(), clock.instant());
            } else {
                boolean last = permanent || d.attempts() + 1 >= props.maxAttempts();
                // from the time of this attempt: earlier sends in this run may have taken a while
                store.markFailed(d.id(), error, last ? null : clock.instant().plus(backoff(d.attempts())));
                log.warn("alert {} on {} failed ({}), attempt {}", d.id(), d.channel(), error, d.attempts() + 1);
            }
        }
    }

    Duration backoff(int attemptsSoFar) {
        long factor = 1L << Math.min(attemptsSoFar, 20);
        Duration d = props.backoffBase().multipliedBy(factor);
        return d.compareTo(props.backoffMax()) > 0 ? props.backoffMax() : d;
    }

    private String urlOf(String channel) {
        for (int i = 0; i < props.webhookUrls().size(); i++)
            if (AlertProperties.channel(i).equals(channel)) return props.webhookUrls().get(i);
        return null;
    }
}
