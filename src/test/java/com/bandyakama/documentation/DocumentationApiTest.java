package com.bandyakama.documentation;

import com.bandyakama.security.UserTokenValidator;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.web.server.ResponseStatusException;

import java.time.LocalDate;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
class DocumentationApiTest {
    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private JdbcTemplate jdbcTemplate;
    @Autowired
    private ObjectMapper mapper;
    @Autowired
    private DocumentationService documentation;
    @Value("${bandy.tools.registration-key}")
    private String registrationKey;
    @MockBean
    private TextEmbedder embedder;
    @MockBean
    private UserTokenValidator tokens;

    @BeforeEach
    void wordsOnly() {
        when(embedder.model()).thenReturn("essai");
        when(embedder.question(anyString())).thenReturn(Optional.empty());
        when(embedder.passages(anyString(), any())).thenAnswer(call ->
                Collections.nCopies(((List<?>) call.getArgument(1)).size(), null));
    }

    @AfterEach
    void clean() {
        jdbcTemplate.update("DELETE FROM bandy_document");
    }

    @Test
    void publishesThenFindsTheRightSection() throws Exception {
        publish("grades", document("1", "# Grades\n\n## Durée\n\nLe grade 3C2E dure 2 ans.\n\n"
                + "## Voir aussi\n\nLe [guide](guide.md) des congés.", Map.of()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.passages").value(2))
                .andExpect(jsonPath("$.withoutVector").value(2));

        search("Combien de temps dure le 3c2e ?")
                .andExpect(jsonPath("$.passages.length()").value(1))
                .andExpect(jsonPath("$.passages[0].section").value("Durée"))
                .andExpect(jsonPath("$.passages[0].texte").value("Le grade 3C2E dure 2 ans."));
        search("congé").andExpect(jsonPath("$.passages[0].texte").value("Le guide des congés."));
        search("météo").andExpect(jsonPath("$.passages.length()").value(0));
    }

    @Test
    void readsOnlyTheVersionInForce() throws Exception {
        LocalDate today = LocalDate.now();
        publish("regle", document("1", "## Durée\n\nAncienne durée",
                Map.of("validFrom", today.minusYears(2).toString())));
        publish("regle", document("2", "## Durée\n\nBonne durée",
                Map.of("validFrom", today.minusYears(1).toString())));
        publish("regle", document("3", "## Durée\n\nFuture durée",
                Map.of("validFrom", today.plusDays(1).toString())));
        publish("perime", document("1", "## Durée\n\nDurée périmée",
                Map.of("validTo", today.minusDays(1).toString())));

        search("durée")
                .andExpect(jsonPath("$.passages.length()").value(1))
                .andExpect(jsonPath("$.passages[0].texte").value("Bonne durée"));

        mockMvc.perform(delete("/api/documentation/regle").header("X-Bandy-Registration-Key", registrationKey))
                .andExpect(status().isOk());
        search("durée").andExpect(jsonPath("$.passages.length()").value(0));
    }

    @Test
    void computesOnlyTheVectorsOfChangedSections() {
        doAnswer(call -> ((List<?>) call.getArgument(1)).stream().map(section -> new float[]{1, 0}).toList())
                .when(embedder).passages(anyString(), any());
        documentation.publish("guide", imported("1", "## Un\n\nTexte un\n\n## Deux\n\nTexte deux"));
        var second = documentation.publish("guide", imported("2", "## Un\n\nTexte un\n\n## Deux\n\nTexte changé"));

        assertEquals(1, second.computedVectors());
        assertEquals(0, second.withoutVector());
        verify(embedder).passages(anyString(), argThat(sections ->
                sections.size() == 1 && sections.get(0).content().equals("Texte changé")));
    }

    @Test
    void findsByMeaningWhenNoWordIsShared() {
        doReturn(List.of(new float[]{1, 0}, new float[]{0, 1})).when(embedder).passages(anyString(), any());
        when(embedder.question("vacances")).thenReturn(Optional.of(new float[]{0.1f, 0.9f}));
        documentation.publish("guide", imported("1", "## Grades\n\nÉchelons\n\n## Congés\n\nJours acquis"));

        var found = documentation.search("vacances", null);
        assertEquals(List.of("Congés"), found.stream().map(DocumentationService.FoundPassage::section).toList());

        // Un mot en commun ne suffit pas quand rien n'est proche par le sens.
        when(embedder.question("jours de pluie")).thenReturn(Optional.of(new float[]{-1, -1}));
        assertEquals(List.of(), documentation.search("jours de pluie", null));
    }

    @Test
    void protectsImportAndSearchAndChecksOfficialTexts() throws Exception {
        mockMvc.perform(put("/api/documentation/guide").contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsBytes(document("1", "## A\n\nB", Map.of()))))
                .andExpect(status().isUnauthorized());
        publish("loi", document("1", "## Article 1\n\nTexte", Map.of("nature", "TEXTE_OFFICIEL")))
                .andExpect(status().isBadRequest());

        doThrow(new ResponseStatusException(HttpStatus.UNAUTHORIZED)).when(tokens).requireValid(any());
        mockMvc.perform(get("/api/documentation/recherche").param("question", "durée"))
                .andExpect(status().isUnauthorized());
    }

    private ResultActions publish(String code, Map<String, Object> document) throws Exception {
        return mockMvc.perform(put("/api/documentation/" + code)
                .header("X-Bandy-Registration-Key", registrationKey)
                .contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsBytes(document)));
    }

    private ResultActions search(String question) throws Exception {
        return mockMvc.perform(get("/api/documentation/recherche").param("question", question))
                .andExpect(status().isOk());
    }

    private static Map<String, Object> document(String version, String content, Map<String, Object> others) {
        Map<String, Object> document = new HashMap<>(Map.of("version", version, "title", "Document d'essai",
                "nature", "GUIDE", "domain", "essai", "content", content));
        document.putAll(others);
        return document;
    }

    private static DocumentImport imported(String version, String content) {
        return new DocumentImport(version, "Document d'essai", "GUIDE", "essai", null, null, null, null, content);
    }
}
