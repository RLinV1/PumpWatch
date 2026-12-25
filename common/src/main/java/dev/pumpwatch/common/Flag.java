package dev.pumpwatch.common;

import java.time.Instant;
import java.util.List;
import java.util.Set;

/** eventTime is raisedAt. */
public record Flag(int schemaVersion, Instant eventTime, Instant ingestTime, String ticker, Instant raisedAt,
                   Evidence evidence) {
    public record Evidence(double score, String modelVersion, List<Contributor> topContributors, long postCount,
                           long tradeCount, CatalystCheck catalyst, List<Rule> rules, Timing timing) {
        public Evidence {
            topContributors = topContributors == null ? List.of() : List.copyOf(topContributors);
            rules = rules == null ? List.of() : List.copyOf(rules);
        }

        public Evidence(double score, String modelVersion, List<Contributor> topContributors, long postCount,
                        long tradeCount, CatalystCheck catalyst, List<Rule> rules) {
            this(score, modelVersion, topContributors, postCount, tradeCount, catalyst, rules, null);
        }

        public Evidence(double score, String modelVersion, List<Contributor> topContributors, long postCount,
                        long tradeCount, CatalystCheck catalyst) {
            this(score, modelVersion, topContributors, postCount, tradeCount, catalyst, List.of());
        }
    }

    /** Bounded, aggregate evidence. No text, identifiers or raw prices. */
    public record Observation(Instant at, Instant receivedAt) {}

    public record Timing(Instant windowStart, Observation firstPost, Observation firstTrade,
                         Observation latestCatalyst, Double estimatedOrganicPosts, Set<String> staleSources) {
        public Timing {
            staleSources = staleSources == null ? Set.of() : Set.copyOf(staleSources);
        }
    }

    public record Rule(String name, String feature, double value, double threshold, double points) {}

    public record Contributor(String featureGroup, double delta) {}

    public record CatalystCheck(boolean found, Instant lookbackStart, Instant lookbackEnd, List<String> items) {
        public CatalystCheck {
            items = items == null ? List.of() : List.copyOf(items);
        }
    }
}
