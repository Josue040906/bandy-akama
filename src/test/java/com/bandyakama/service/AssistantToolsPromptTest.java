package com.bandyakama.service;

import org.junit.jupiter.api.Test;

import java.time.LocalDate;

import static org.junit.jupiter.api.Assertions.assertTrue;

class AssistantToolsPromptTest {

    @Test
    void givesTheModelTodaysDateBeforeTheRequest() {
        String prompt = AssistantTools.prompt("", "Peut-elle être titularisée aujourd'hui ?", LocalDate.of(2026, 12, 9));

        assertTrue(prompt.startsWith("DATE DU JOUR : mercredi 9 décembre 2026."), prompt);
        assertTrue(prompt.endsWith("Peut-elle être titularisée aujourd'hui ?"), prompt);
    }

    @Test
    void keepsTheContextBetweenTheDateAndTheRequest() {
        String prompt = AssistantTools.prompt("État précédent", "Et son profil ?", LocalDate.of(2026, 12, 9));

        assertTrue(prompt.indexOf("DATE DU JOUR") < prompt.indexOf("État précédent"), prompt);
        assertTrue(prompt.indexOf("État précédent") < prompt.indexOf("Et son profil ?"), prompt);
    }
}
