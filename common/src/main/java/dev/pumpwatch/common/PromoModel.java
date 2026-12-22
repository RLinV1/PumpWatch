package dev.pumpwatch.common;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The promotional-language classifier trained by {@code python -m pumpml promo --tfidf}: TF-IDF word 1-2 grams
 * (sublinear tf, l2 norm) and logistic regression, read from its model.json. Same numbers as {@code promo.score()}.
 * The model is trained on crypto pump-group messages and is untested on stock posts (see its model card), and its
 * vocabulary can hold short messages verbatim, so the file stays on the operator's machine and is never committed.
 */
public final class PromoModel {
    private static final Pattern TOKEN = Pattern.compile("\\b\\w\\w+\\b", Pattern.UNICODE_CHARACTER_CLASS);

    private final Map<String, Integer> vocabulary;
    private final double[] idf;
    private final double[] coef;
    private final double intercept;
    private final double threshold;

    PromoModel(Map<String, Integer> vocabulary, double[] idf, double[] coef, double intercept, double threshold) {
        if (idf.length != coef.length) throw new IllegalArgumentException("idf and coef lengths differ");
        this.vocabulary = Map.copyOf(vocabulary);
        this.idf = idf;
        this.coef = coef;
        this.intercept = intercept;
        this.threshold = threshold;
    }

    public static PromoModel load(Path modelJson) throws IOException {
        JsonNode m = new ObjectMapper().readTree(Files.readString(modelJson));
        if (!"tfidf".equals(m.path("kind").asText())) {
            throw new IOException("only the TF-IDF promo model can run in Java (kind=" + m.path("kind").asText() + ")");
        }
        Map<String, Integer> vocab = new HashMap<>();
        for (Iterator<Map.Entry<String, JsonNode>> it = m.path("vocabulary").fields(); it.hasNext(); ) {
            var e = it.next();
            vocab.put(e.getKey(), e.getValue().asInt());
        }
        return new PromoModel(vocab, doubles(m.path("idf")), doubles(m.path("coef")), m.path("intercept").asDouble(),
                m.path("threshold").asDouble(0.5));
    }

    /** Probability that the text is promotional, in [0, 1]. */
    public double score(String text) {
        Map<Integer, Integer> counts = new HashMap<>();
        List<String> tokens = tokens(text == null ? "" : text);
        for (int n = 1; n <= 2; n++) {
            for (int i = 0; i + n <= tokens.size(); i++) {
                String gram = n == 1 ? tokens.get(i) : tokens.get(i) + " " + tokens.get(i + 1);
                Integer col = vocabulary.get(gram);
                if (col != null) counts.merge(col, 1, Integer::sum);
            }
        }
        double dot = 0, norm = 0;
        for (var e : counts.entrySet()) {
            double x = (1 + Math.log(e.getValue())) * idf[e.getKey()];
            dot += x * coef[e.getKey()];
            norm += x * x;
        }
        double z = (norm > 0 ? dot / Math.sqrt(norm) : 0) + intercept;
        return 1 / (1 + Math.exp(-z));
    }

    /** True when the score reaches the threshold chosen on the model's validation period. */
    public boolean promotional(String text) {
        return score(text) >= threshold;
    }

    public double threshold() {
        return threshold;
    }

    static List<String> tokens(String text) {
        Matcher m = TOKEN.matcher(text.toLowerCase(Locale.ROOT));
        List<String> out = new java.util.ArrayList<>();
        while (m.find()) out.add(m.group());
        return out;
    }

    private static double[] doubles(JsonNode a) {
        double[] out = new double[a.size()];
        for (int i = 0; i < out.length; i++) out[i] = a.get(i).asDouble();
        return out;
    }
}
