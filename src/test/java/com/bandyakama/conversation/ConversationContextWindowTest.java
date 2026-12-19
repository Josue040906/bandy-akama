package com.bandyakama.conversation;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Ce que la mémoire garde quand la place manque : toujours la fin de l'échange. */
class ConversationContextWindowTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private final ConversationRepository repository =
            new ConversationRepository(null, mapper, 10, 4000, 18000);

    @Test
    void unHistoriqueQuiTientEstGardeEnEntier() throws Exception {
        JsonNode history = history(80, 1000);
        assertEquals(history, mapper.readTree(repository.latestMessagesJson(history, 9000)));
    }

    @Test
    void sansPlaceLesMessagesLesPlusAnciensPartentEtLesDerniersRestentEntiers() throws Exception {
        for (int[] lengths : new int[][]{{80, 1800}, {600, 1800}, {1800, 1800}}) {
            JsonNode history = history(lengths[0], lengths[1]);

            String serialized = repository.latestMessagesJson(history, 9000);

            JsonNode kept = mapper.readTree(serialized);
            assertTrue(serialized.length() <= 9000);
            assertTrue(kept.size() >= 4, "gardés : " + kept.size());
            assertEquals("user", kept.get(0).path("role").asText());
            for (int i = 1; i <= kept.size(); i++) {
                assertEquals(history.get(history.size() - i), kept.get(kept.size() - i));
            }
        }
    }

    @Test
    void lAgentTrouveResteConnuApresUnLongResultat() throws Exception {
        ArrayNode references = mapper.createArrayNode();
        references.add(reference("organisation", "texte ".repeat(900)));
        references.add(reference("présente MEF002", Map.of("total", 1, "elements",
                List.of(Map.of("id", 42, "liste", "agents")))));

        String serialized = repository.sharedJson(references, 4400);

        JsonNode kept = mapper.readTree(serialized);
        assertTrue(serialized.length() <= 4400);
        assertEquals(references.get(1), kept.get(1));
        assertEquals("outil", kept.get(0).path("toolName").asText());
        assertTrue(kept.get(0).path("result").asText().length() > 3000);
    }

    @Test
    void cinqLongsResultatsGardentChacunLeurPlaceDansLOrdre() throws Exception {
        ArrayNode references = mapper.createArrayNode();
        for (int i = 1; i <= 5; i++) {
            references.add(reference("question " + i, "résultat " + i + " " + "\"é\n".repeat(1000)));
        }

        for (int limit : new int[]{2250, 4400}) {
            String serialized = repository.sharedJson(references, limit);
            JsonNode kept = mapper.readTree(serialized);
            assertTrue(serialized.length() <= limit, "longueur " + serialized.length());
            assertEquals(5, kept.size());
            for (int i = 1; i <= 5; i++) {
                assertTrue(kept.get(i - 1).path("result").asText().startsWith("résultat " + i + " "),
                        kept.get(i - 1).toString());
            }
        }
    }

    @Test
    void uneListeQuiTientNestPasModifiee() throws Exception {
        ArrayNode references = mapper.createArrayNode();
        references.add(reference("question", "court"));
        assertEquals(references, mapper.readTree(repository.sharedJson(references, 4400)));
        assertFalse(repository.sharedJson(mapper.createArrayNode(), 10).isBlank());
    }

    private JsonNode history(int question, int answer) {
        ArrayNode history = mapper.createArrayNode();
        for (int i = 1; i <= 10; i++) {
            boolean user = i % 2 == 1;
            String start = "message " + i + " ";
            history.addObject()
                    .put("role", user ? "user" : "assistant")
                    .put("content", start + "x".repeat((user ? question : answer) - start.length()));
        }
        return history;
    }

    private JsonNode reference(String question, Object result) {
        var reference = mapper.createObjectNode();
        reference.put("question", question);
        reference.put("toolName", "outil");
        reference.set("arguments", mapper.createObjectNode());
        reference.set("result", mapper.valueToTree(result));
        return reference;
    }
}
