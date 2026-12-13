package dev.pumpwatch.common;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** promo-fixture.json is a tiny synthetic model and the scores Python's promo.score() gives for each case. */
class PromoModelTest {
    @TempDir
    Path dir;

    private JsonNode fixture() throws IOException {
        try (var in = getClass().getResourceAsStream("/promo-fixture.json")) {
            return new ObjectMapper().readTree(in);
        }
    }

    @Test
    void scoresMatchPythonForEveryCase() throws IOException {
        JsonNode f = fixture();
        Path model = dir.resolve("model.json");
        Files.writeString(model, f.get("model").toString());
        PromoModel m = PromoModel.load(model);
        for (JsonNode c : f.get("cases")) {
            assertThat(m.score(c.get("text").asText())).as(c.get("text").asText())
                    .isCloseTo(c.get("score").asDouble(), within(1e-9));
        }
        assertThat(m.promotional("BUY NOW buy now BUY NOW")).isTrue();
        assertThat(m.promotional("the company filed its annual report today")).isFalse();
    }

    @Test
    void onlyTheTfidfModelLoads() throws IOException {
        Path model = dir.resolve("model.json");
        Files.writeString(model, "{\"kind\":\"finetuned\"}");
        assertThatThrownBy(() -> PromoModel.load(model)).hasMessageContaining("TF-IDF");
    }

    @Test
    void tokensFollowScikitLearnsDefaultPattern() {
        assertThat(PromoModel.tokens("Buy $XYZ now, a 10x-guaranteed café!")).containsExactly("buy", "xyz", "now", "10x",
                "guaranteed", "café");
    }
}
