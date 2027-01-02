package dev.pumpwatch.connectors.bluesky;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;

class PostFilterTest {
    private final PostFilter filter = new PostFilter(List.of("BRK.B", "gme"), List.of("shares", "stock"));

    @Test
    void aCashtagWithAShareClassIsKept() {
        assertThat(filter.keep("$BRK.B ripping today")).isTrue();
        assertThat(filter.keep("loading up on $brk.b")).isTrue();
        assertThat(filter.keep("$BRK alone is not on the watchlist")).isFalse();
    }

    @Test
    void aSymbolInsideAnAccentedWordIsNotAMention() {
        assertThat(filter.keep("GME\u00d1 stock rally")).isFalse();
        assertThat(filter.keep("\u00c0GME stock rally")).isFalse();
        assertThat(filter.keep("GME\u0301 stock rally")).isFalse();
        assertThat(filter.keep("GME stock rally")).isTrue();
        assertThat(filter.keep("\u26a1\ufe0f$GME to the moon")).isTrue(); // an emoji's variation selector is a mark
        assertThat(filter.keep("\u26a0\ufe0fGME stock")).isTrue();
    }

    @Test
    void ordinaryCashtagsStillMatchAtTheEndOfASentence() {
        assertThat(filter.keep("Bought more $GME.")).isTrue();
        assertThat(filter.keep("$GME.Wow")).isTrue();
        assertThat(filter.keep("$GME1 is not a ticker")).isFalse();
        assertThat(filter.keep("x$GME is part of a word")).isFalse();
    }

    @Test
    void bareTickersNeedAFinanceTerm() {
        assertThat(filter.keep("BRK.B shares are up")).isTrue();
        assertThat(filter.keep("GME stock")).isTrue();
        assertThat(filter.keep("GME is a game shop")).isFalse();
        assertThat(filter.keep("GME1 stock")).isFalse();
    }
}
