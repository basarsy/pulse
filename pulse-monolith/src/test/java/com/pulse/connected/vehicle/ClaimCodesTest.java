package com.pulse.connected.vehicle;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class ClaimCodesTest {

    @Test
    void generatedCodeUsesCrockfordAlphabetInTwoGroupsOfFour() {
        for (int i = 0; i < 200; i++) {
            assertThat(ClaimCodes.generate()).matches("^[0-9A-HJKMNP-TV-Z]{4}-[0-9A-HJKMNP-TV-Z]{4}$");
        }
    }

    @Test
    void normaliseUppercasesAndDropsDashesAndWhitespace() {
        assertThat(ClaimCodes.normalise(" 7k2q m9xd ")).isEqualTo("7K2QM9XD");
        assertThat(ClaimCodes.normalise("7K2Q-M9XD")).isEqualTo("7K2QM9XD");
    }

    @Test
    void normaliseDropsTabsNewlinesAndNonBreakingSpaces() {
        assertThat(ClaimCodes.normalise("\t7k2q-\nm9xd")).isEqualTo("7K2QM9XD");
        assertThat(ClaimCodes.normalise("7K2Q M9XD\r\n")).isEqualTo("7K2QM9XD");
    }

    @Test
    void hashIsLowercaseSha256HexAndDeterministic() {
        String hash = ClaimCodes.hash("7K2QM9XD");
        assertThat(hash).matches("^[0-9a-f]{64}$");
        assertThat(ClaimCodes.hash("7K2QM9XD")).isEqualTo(hash);
        assertThat(ClaimCodes.hash("7K2QM9XE")).isNotEqualTo(hash);
    }
}
