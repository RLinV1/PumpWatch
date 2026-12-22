package dev.pumpwatch.common;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class SimHashTest {
    @Test
    void sameWordsDifferentCaseAndPunctuationAreNear() {
        assertThat(SimHash.near(SimHash.of("Buy $GME now, to the moon"), SimHash.of("buy $gme NOW to the moon!!!"))).isTrue();
    }

    @Test
    void oneWordChangedInALongPostIsNear() {
        String a = "huge squeeze incoming load up on shares before the market opens tomorrow because this stock will explode higher once the shorts are forced to cover their positions and everybody who held will be very rich soon";
        assertThat(SimHash.near(SimHash.of(a), SimHash.of(a.replace("soon", "fast")))).isTrue();
    }

    @Test
    void postsInOtherScriptsHashOnTheirWordsNotOnlyTheCashtag() {
        long chinese = SimHash.of("$GME 今天涨了很多 大家快买");
        long russian = SimHash.of("$GME продаю всё это конец");
        assertThat(chinese).isNotEqualTo(SimHash.of("$GME"));
        assertThat(SimHash.near(chinese, russian)).isFalse();
        assertThat(SimHash.near(russian, SimHash.of("$gme ПРОДАЮ всё, это конец!"))).isTrue();
    }

    @Test
    void asciiHashesAreUnchanged() {
        // pinned from the previous [a-z0-9$] tokenizer, so stored and replayed hashes stay comparable
        assertThat(SimHash.of("Buy $GME now, to the moon")).isEqualTo(18191492969939264L);
        assertThat(SimHash.of("huge squeeze_incoming load-up 42x")).isEqualTo(37189932852318369L);
        assertThat(SimHash.of("")).isZero();
    }

    @Test
    void unrelatedTextIsNotNear() {
        assertThat(SimHash.near(SimHash.of("huge squeeze incoming load up on shares tomorrow"),
                SimHash.of("quarterly results were fine and the guidance is unchanged"))).isFalse();
    }
}
