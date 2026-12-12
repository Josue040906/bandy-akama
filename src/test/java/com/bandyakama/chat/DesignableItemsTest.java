package com.bandyakama.chat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Ce que la mémoire garde d'un résultat sensible pour que « ces agents »,
 * « la deuxième » ou « leur profil » restent compréhensibles : l'identifiant
 * de chaque élément et la liste qui le contient, dans l'ordre, et rien d'autre.
 */
class DesignableItemsTest {
    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void gardeLesIdentifiantsDansLOrdreSansAucuneDonneePersonnelle() {
        Map<String, Object> resultat = Map.of("departs", List.of(
                Map.of("id", 278, "prenom", "Herinjaka", "nom", "RABEARIVELO", "poste", "Directeur",
                        "telephone", "0340000000", "cin", "101002003004"),
                Map.of("id", 12, "prenom", "Ravaka", "nom", "RAZAFIMAHEFA")));

        JsonNode elements = DesignableItems.of(resultat, objectMapper);

        assertEquals(2, elements.size());
        assertEquals(278, elements.get(0).get("id").asInt());
        assertEquals("departs", elements.get(0).get("liste").asText());
        assertEquals(12, elements.get(1).get("id").asInt());
        String garde = elements.toString();
        for (String personnel : List.of("RABEARIVELO", "Ravaka", "Directeur", "0340000000", "101002003004")) {
            assertFalse(garde.contains(personnel), personnel);
        }
    }

    @Test
    void unMemeElementCiteDeuxFoisNEstGardeQuUneFoisAuPremierRang() {
        Map<String, Object> resultat = new LinkedHashMap<>();
        resultat.put("departs", List.of(Map.of("id", 278, "nom", "RABEARIVELO")));
        resultat.put("postes", List.of(Map.of("poste_id", 67,
                "titulaires_partants", List.of(Map.of("id", 278), Map.of("id", 301)))));

        JsonNode elements = DesignableItems.of(resultat, objectMapper);

        assertEquals(2, elements.size());
        assertEquals("departs", elements.get(0).get("liste").asText());
        assertEquals(301, elements.get(1).get("id").asInt());
        assertEquals("titulaires_partants", elements.get(1).get("liste").asText());
    }

    @Test
    void unResultatSansIdentifiantNeGardeRien() {
        assertTrue(DesignableItems.of(Map.of("total", 4, "groupes", List.of(Map.of("nombre", 4))),
                objectMapper).isEmpty());
        assertTrue(DesignableItems.of(null, objectMapper).isEmpty());
    }

    @Test
    void auPlusDixElementsSontGardes() {
        List<Map<String, Object>> agents = new ArrayList<>();
        for (int i = 1; i <= 25; i++) {
            agents.add(Map.of("id", i));
        }
        JsonNode elements = DesignableItems.of(Map.of("agents", agents), objectMapper);

        assertEquals(DesignableItems.MAX_ITEMS, elements.size());
        assertEquals(1, elements.get(0).get("id").asInt());
    }
}
