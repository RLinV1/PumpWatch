package dev.pumpwatch.common;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.StringReader;
import java.util.Set;
import org.junit.jupiter.api.Test;

class TickerLinkerTest {
    static final SymbolList SYMS = SymbolList.load();
    static final Set<String> WATCH = Set.of("GME", "ON", "IT", "ALL");

    Set<String> link(String text) {
        return TickerLinker.link(text, SYMS, WATCH);
    }

    @Test
    void loaderSkipsCommentsAndBlankLinesAndUpperCases() throws IOException {
        assertThat(SymbolList.parse(new BufferedReader(new StringReader("# c\n\n gme \nOn\n")))).containsExactly("GME", "ON");
    }

    @Test
    void shippedListsAreConsistent() {
        assertThat(SYMS.known()).contains("GME", "AMC", "SNDL");
        assertThat(SYMS.known()).containsAll(SYMS.commonWords());
    }

    @Test
    void cashtagLinksAnyKnownSymbolIncludingCommonWords() {
        assertThat(link("$gme and $ON and $IT")).containsExactly("GME", "IT", "ON");
    }

    @Test
    void aCashtagRunIntoTheNextSentenceKeepsItsTicker() {
        assertThat(link("Bought $GME.I think it runs")).containsExactly("GME");
        assertThat(link("$gme.So what")).containsExactly("GME");
    }

    @Test
    void bareNonCommonUppercaseSymbolLinks() {
        assertThat(link("GME is up")).containsExactly("GME");
        assertThat(link("gme is up")).isEmpty();
    }

    @Test
    void aSymbolInsideAnAccentedWordDoesNotLink() {
        assertThat(link("GME\u00d1 is up")).isEmpty();
        assertThat(link("\u00c0GME is up")).isEmpty();
        assertThat(link("GME\u0301 is up")).isEmpty();
        assertThat(link("$GME\u00d1 is up")).isEmpty();
        assertThat(link("caf\u00e9 GME is up")).containsExactly("GME");
        assertThat(link("\u26a0\ufe0fGME is up")).containsExactly("GME");
        assertThat(link("\u26a1\ufe0f$GME to the moon")).containsExactly("GME");
    }

    @Test
    void commonWordWithoutCashtagOrContextDoesNotLink() {
        assertThat(link("IT is ON and ALL is well")).isEmpty();
    }

    @Test
    void commonWordLinksWithConfirmingContext() {
        assertThat(link("long ON stock")).containsExactly("ON");
        assertThat(link("NASDAQ: IT to the moon")).containsExactly("IT");
        assertThat(link("the ticker ALL looks cheap")).containsExactly("ALL");
        assertThat(link("buying IT calls")).containsExactly("IT");
    }

    @Test
    void aTickerAtTheEndOfASentenceStillLinks() {
        assertThat(link("buying $GME.")).containsExactly("GME");
        assertThat(link("buying $GME...")).containsExactly("GME");
        assertThat(link("I like GME.")).containsExactly("GME");
        assertThat(link("GME. Then AMC")).containsExactly("GME");
        assertThat(link("$gme.and more")).containsExactly("GME");
    }

    @Test
    void aShareClassSuffixStaysPartOfTheSymbol() {
        assertThat(TickerLinker.link("long $BRK.B and $brk.b", SYMS, Set.of("BRK.B")))
                .allMatch(s -> s.equals("BRK.B"));
        assertThat(link("GME.X is not GME")).containsExactly("GME");
    }

    @Test
    void unknownOrOffWatchlistSymbolsAreIgnored() {
        assertThat(link("$ZZZZ $AMC AMC")).isEmpty();
    }
}
