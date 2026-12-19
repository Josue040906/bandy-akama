package com.bandyakama.documentation;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PassageSplitterTest {
    @Test
    void keepsTheIntroductionAndNeverCutsATable() {
        String row = "| " + "x".repeat(200) + " |\n";
        String table = "| Titre |\n|---|\n" + row.repeat(20);
        var sections = PassageSplitter.split("Doc", "# Doc\n\nIntro\n\n## Long\n\n"
                + "a".repeat(2_000) + "\n\n" + table);

        assertEquals(3, sections.size());
        assertEquals("Doc", sections.get(0).title());
        assertEquals("Intro", sections.get(0).content());
        assertEquals("Long", sections.get(2).title());
        assertTrue(sections.get(2).content().startsWith("| Titre |"));
        assertEquals(22, sections.get(2).content().lines().count());
    }

    @Test
    void bringsTogetherTheFormsOfAWord() {
        assertEquals(PassageRanking.words("avancer"), PassageRanking.words("Avancements"));
        assertEquals(PassageRanking.words("titulariser"), PassageRanking.words("titularisation"));
        assertEquals(List.of("3c2e"), PassageRanking.words("le 3C2E ?"));
    }
}
