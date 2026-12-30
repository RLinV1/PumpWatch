package dev.pumpwatch.pipeline;

import dev.pumpwatch.common.Keys;
import dev.pumpwatch.pipeline.extractor.MentionExtractor;
import dev.pumpwatch.pipeline.features.FeatureStage;
import dev.pumpwatch.pipeline.flagger.FlagStage;
import dev.pumpwatch.pipeline.scorer.OnnxScorer;
import dev.pumpwatch.pipeline.scorer.RuleScorer;
import dev.pumpwatch.pipeline.scorer.Scorer;
import dev.pumpwatch.pipeline.scorer.ScorerHealth;
import dev.pumpwatch.pipeline.scorer.ScorerStage;
import dev.pumpwatch.pipeline.scorer.VolatilityScorer;
import dev.pumpwatch.pipeline.signals.SignalConfig;
import dev.pumpwatch.pipeline.signals.SignalStage;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import org.apache.kafka.streams.StreamsBuilder;
import org.apache.kafka.streams.Topology;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.kafka.annotation.EnableKafkaStreams;
import org.springframework.kafka.config.StreamsBuilderFactoryBeanConfigurer;
import org.springframework.kafka.streams.KafkaStreamsMicrometerListener;

/**
 * Four stages (extractor, features, scorer, flagger), plus flag outcomes and market signals, in one Kafka Streams
 * app. They share no objects at runtime: each reads and writes Kafka topics, so a stage can later move into its own
 * service unchanged.
 */
@SpringBootApplication
@EnableKafkaStreams
@EnableConfigurationProperties({PipelineProperties.class, SignalConfig.class})
public class PipelineApplication {
    public static void main(String[] args) {
        SpringApplication.run(PipelineApplication.class, args);
    }

    @Bean
    Scorer scorer(PipelineProperties p) {
        Scorer pump = "anomaly".equals(p.scorer()) ? RuleScorer.anomaly() : OnnxScorer.orRules(p.modelDir());
        if (!p.longView() && pump instanceof RuleScorer && !"anomaly".equals(p.scorer())) pump = RuleScorer.shortOnly();
        if (p.dumpShape() && pump instanceof RuleScorer rules && !"anomaly".equals(p.scorer())) pump = rules.withDumpShape();
        if (p.buyBursts() && pump instanceof RuleScorer rules && !"anomaly".equals(p.scorer())) pump = rules.withBuyBursts();
        if (p.staleNews() && pump instanceof RuleScorer rules && !"anomaly".equals(p.scorer())) pump = rules.withStaleNews();
        return VolatilityScorer.orBaseline(p.volModelDir()).on(pump);
    }

    @Bean
    ScorerHealth scorerHealth(Scorer scorer, MeterRegistry registry) {
        return new ScorerHealth(scorer.modelVersion(), registry);
    }

    @Bean
    Topology topology(StreamsBuilder builder, PipelineProperties p, SignalConfig signals, Scorer scorer,
                      ScorerHealth health, MeterRegistry registry) {
        build(builder, p, scorer, p.windowMinutes(), registry, health, signals);
        return builder.build();
    }

    @Bean
    StreamHealth streamHealth(@Value("${pipeline.exit-on-stream-error:true}") boolean exitOnError) {
        return new StreamHealth(exitOnError);
    }

    /**
     * Exposes Kafka Streams metrics, including dropped-records (late data beyond grace), to Micrometer, and reports
     * the client's state to {@link StreamHealth}.
     */
    @Bean
    StreamsBuilderFactoryBeanConfigurer metrics(MeterRegistry registry, StreamHealth streamHealth) {
        return fb -> {
            fb.addListener(new KafkaStreamsMicrometerListener(registry));
            fb.setStateListener(streamHealth);
        };
    }

    public static void build(StreamsBuilder b, PipelineProperties p, Scorer scorer) {
        build(b, p, scorer, p.windowMinutes());
    }

    public static void build(StreamsBuilder b, PipelineProperties p, Scorer scorer, List<Integer> windowMinutes) {
        build(b, p, scorer, windowMinutes, new SimpleMeterRegistry(),
                new ScorerHealth(scorer.modelVersion(), new SimpleMeterRegistry()));
    }

    public static void build(StreamsBuilder b, PipelineProperties p, Scorer scorer, List<Integer> windowMinutes,
                             MeterRegistry registry, ScorerHealth health) {
        build(b, p, scorer, windowMinutes, registry, health, SignalConfig.defaults());
    }

    public static void build(StreamsBuilder b, PipelineProperties p, Scorer scorer, List<Integer> windowMinutes,
                             MeterRegistry registry, ScorerHealth health, SignalConfig signals) {
        Set<String> watchlist = p.watchlist().stream().map(Keys::tickerKey).collect(Collectors.toSet());
        MentionExtractor.build(b, watchlist);
        FeatureStage.build(b, p.baselineMentionsPerMinute(), windowMinutes, watchlist, registry);
        ScorerStage.build(b, scorer, p.scoringWindowMinutes(), p.staleAfter(), health);
        FlagStage.build(b, scorer, p.flagConfig(), registry);
        dev.pumpwatch.pipeline.outcome.OutcomeStage.build(b);
        SignalStage.build(b, signals);
    }
}
