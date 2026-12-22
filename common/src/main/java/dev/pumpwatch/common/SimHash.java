package dev.pumpwatch.common;

import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.regex.Pattern;

/** 64-bit SimHash over lower-cased word tokens. Only the hash leaves the extractor, never the text. */
public final class SimHash {
    /** Posts within this many differing bits count as near-duplicates. */
    public static final int NEAR = 3;
    /** Letters and digits in any script, so posts in Chinese or Cyrillic hash on their words too, not only the cashtag. */
    private static final Pattern SEPARATORS = Pattern.compile("[^\\p{L}\\p{N}$]+", Pattern.UNICODE_CHARACTER_CLASS);

    private SimHash() {}

    public static long of(String text) {
        int[] v = new int[64];
        boolean any = false;
        for (String tok : SEPARATORS.split(text.toLowerCase(Locale.ROOT))) {
            if (tok.isEmpty()) continue;
            any = true;
            long h = fnv(tok);
            for (int i = 0; i < 64; i++) v[i] += ((h >>> i) & 1) == 1 ? 1 : -1;
        }
        long out = 0;
        if (any) for (int i = 0; i < 64; i++) if (v[i] > 0) out |= 1L << i;
        return out;
    }

    public static boolean near(long a, long b) {
        return Long.bitCount(a ^ b) <= NEAR;
    }

    private static long fnv(String s) {
        long h = 0xcbf29ce484222325L;
        for (byte b : s.getBytes(StandardCharsets.UTF_8)) {
            h ^= b & 0xff;
            h *= 0x100000001b3L;
        }
        return h;
    }
}
