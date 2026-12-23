package com.bandyakama.conversation;

import com.bandyakama.chat.ChatResponse;
import com.bandyakama.service.GeminiAssistant;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.web.server.ResponseStatusException;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.options;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
        "bandy.conversations.allowed-application-ids=client-a,client-b",
        "bandy.conversations.context.recent-messages=10"
})
@AutoConfigureMockMvc
class ConversationApiTest {
    private static final String SECRET =
            "0123456789abcdef0123456789abcdef";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private ConversationRepository conversationRepository;

    @Autowired
    private ObjectMapper objectMapper;

    @MockBean
    private GeminiAssistant assistant;

    @AfterEach
    void resetAssistant() {
        reset(assistant);
    }

    @Test
    void persistsConversationsAndEnforcesOwnerAndApplicationIsolation()
            throws Exception {
        long existingOwnerConversations = conversationRepository
                .list("assistant-rh", "42", 0, 100)
                .total();
        UUID conversationId = createConversation("42");
        Conversation foreignApplicationConversation =
                conversationRepository.create("another-client", "42");
        ConversationRepository restartedRepository =
                new ConversationRepository(jdbcTemplate, objectMapper, 8, 4000, 18000);
        assertNotNull(restartedRepository.findOwned(
                conversationId,
                "assistant-rh",
                "42"
        ).orElse(null));

        mockMvc.perform(get("/api/conversations/{id}", conversationId)
                        .header("Authorization", bearerToken("42")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(conversationId.toString()));

        mockMvc.perform(get("/api/conversations/{id}", conversationId)
                        .header("Authorization", bearerToken("43")))
                .andExpect(status().isNotFound());

        mockMvc.perform(get(
                        "/api/conversations/{id}",
                        foreignApplicationConversation.id()
                )
                        .header("Authorization", bearerToken("42")))
                .andExpect(status().isNotFound());

        mockMvc.perform(get("/api/conversations")
                        .header("Authorization", bearerToken("42"))
                        .param("page", "0")
                        .param("size", "1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.total").value(
                        existingOwnerConversations + 1
                ));
    }

    @Test
    void forwardsGeneratedTokensBeforeTheFinalConversationEvent()
            throws Exception {
        doAnswer(invocation -> {
            Consumer<String> tokenConsumer = invocation.getArgument(4);
            tokenConsumer.accept("Le parcours ");
            tokenConsumer.accept("est stable.");
            return new ChatResponse("Le parcours est stable.", List.of());
        }).when(assistant).respond(
                anyString(),
                anyString(),
                anyString(),
                nullable(UUID.class),
                any(Consumer.class)
        , nullable(com.bandyakama.chat.UserAttachment.class), nullable(String.class));

        UUID conversationId = createConversation("42");
        MvcResult pending = mockMvc.perform(post(
                        "/api/conversations/{id}/messages/stream",
                        conversationId
                )
                        .header("Authorization", bearerToken("42"))
                        .header("Idempotency-Key", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .accept(MediaType.TEXT_EVENT_STREAM)
                        .content("{\"message\":\"Quel est le parcours de Mialy RAKOTO ?\"}"))
                .andExpect(request().asyncStarted())
                .andReturn();

        mockMvc.perform(asyncDispatch(pending))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(
                        MediaType.TEXT_EVENT_STREAM
                ))
                .andExpect(content().string(
                        org.hamcrest.Matchers.containsString("event: token")
                ))
                .andExpect(content().string(
                        org.hamcrest.Matchers.containsString("Le parcours ")
                ))
                .andExpect(content().string(
                        org.hamcrest.Matchers.containsString("event: done")
                ));
    }

    @Test
    void scopesSameUserByTheSignedClientApplicationAudience() throws Exception {
        UUID clientAConversation = createConversation("42", "client-a");

        mockMvc.perform(get(
                        "/api/conversations/{id}",
                        clientAConversation
                )
                        .header("Authorization", bearerToken("42", "client-a")))
                .andExpect(status().isOk());

        mockMvc.perform(get(
                        "/api/conversations/{id}",
                        clientAConversation
                )
                        .header("Authorization", bearerToken("42", "client-b")))
                .andExpect(status().isNotFound());
    }

    @Test
    void allowsConfiguredFrontendCorsPreflightForConversationHistory()
            throws Exception {
        mockMvc.perform(options("/api/conversations")
                        .header("Origin", "http://localhost:5173")
                        .header("Access-Control-Request-Method", "GET")
                        .header("Access-Control-Request-Headers", "authorization"))
                .andExpect(status().isOk())
                .andExpect(header().string(
                        "Access-Control-Allow-Origin",
                        "http://localhost:5173"
                ))
                .andExpect(header().string(
                        "Access-Control-Allow-Methods",
                        org.hamcrest.Matchers.containsString("GET")
                ))
                .andExpect(header().string(
                        "Access-Control-Allow-Headers",
                        org.hamcrest.Matchers.containsString("authorization")
                ));
    }

    @Test
    void allowsDeletePreflightForConversationHistory()
            throws Exception {
        mockMvc.perform(options(
                        "/api/conversations/{id}",
                        UUID.randomUUID()
                )
                        .header("Origin", "http://localhost:5173")
                        .header("Access-Control-Request-Method", "DELETE")
                        .header(
                                "Access-Control-Request-Headers",
                                "authorization"
                        ))
                .andExpect(status().isOk())
                .andExpect(header().string(
                        "Access-Control-Allow-Origin",
                        "http://localhost:5173"
                ))
                .andExpect(header().string(
                        "Access-Control-Allow-Methods",
                        org.hamcrest.Matchers.containsString("DELETE")
                ))
                .andExpect(header().string(
                        "Access-Control-Allow-Headers",
                        org.hamcrest.Matchers.containsString("authorization")
                ));
    }

    @Test
    void allowsIdempotencyHeaderOnConversationMessagePreflight()
            throws Exception {
        mockMvc.perform(options("/api/conversations/{id}/messages", UUID.randomUUID())
                        .header("Origin", "http://localhost:5173")
                        .header("Access-Control-Request-Method", "POST")
                        .header(
                                "Access-Control-Request-Headers",
                                "authorization,content-type,idempotency-key"
                        ))
                .andExpect(status().isOk())
                .andExpect(header().string(
                        "Access-Control-Allow-Origin",
                        "http://localhost:5173"
                ))
                .andExpect(header().string(
                        "Access-Control-Allow-Headers",
                        org.hamcrest.Matchers.containsString("idempotency-key")
                ));
    }

    @Test
    void passesTheRoleOfTheConnectedUserToTheAssistant() throws Exception {
        UUID conversationId = createConversation("42");
        jdbcTemplate.update("UPDATE bandy_conversation_memory SET user_context = ? WHERE conversation_id = ?",
                "{\"prenom\":\"Lova\",\"role\":\"SPERS_CHEF\"}", conversationId);
        when(assistant.respond(anyString(), anyString(), anyString(), any(UUID.class), nullable(Consumer.class),
                nullable(com.bandyakama.chat.UserAttachment.class), nullable(String.class)))
                .thenReturn(new ChatResponse("Voici.", List.of()));

        mockMvc.perform(post("/api/conversations/{id}/messages", conversationId)
                        .header("Authorization", bearerToken("42"))
                        .header("Idempotency-Key", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"Qui est le plus actif ?\"}"))
                .andExpect(status().isOk());

        verify(assistant).respond(anyString(), anyString(), anyString(), any(UUID.class), nullable(Consumer.class),
                nullable(com.bandyakama.chat.UserAttachment.class), org.mockito.ArgumentMatchers.eq("SPERS_CHEF"));
    }

    @Test
    void sendsGreetingsToTheAssistantModel() throws Exception {
        UUID conversationId = createConversation("42");
        when(assistant.respond(
                anyString(),
                anyString(),
                anyString(),
                any(UUID.class),
                nullable(Consumer.class)
        , nullable(com.bandyakama.chat.UserAttachment.class), nullable(String.class))).thenReturn(new ChatResponse("Bonjour, que puis-je faire pour vous ?", List.of()));

        mockMvc.perform(post("/api/conversations/{id}/messages", conversationId)
                        .header("Authorization", bearerToken("42"))
                        .header("Idempotency-Key", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"Bonjour Bandy !\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.message").value(
                        "Bonjour, que puis-je faire pour vous ?"
                ));

        verify(assistant, times(1)).respond(
                anyString(),
                anyString(),
                anyString(),
                any(UUID.class),
                nullable(Consumer.class)
        , nullable(com.bandyakama.chat.UserAttachment.class), nullable(String.class));
        Integer persistedMessages = jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM bandy_conversation_message
                WHERE conversation_id = ?
                """,
                Integer.class,
                conversationId
        );
        assertEquals(2, persistedMessages);
    }

    @Test
    void laPremiereQuestionTitreLaConversationSansRemplacerUnNomChoisi() throws Exception {
        when(assistant.respond(
                anyString(),
                anyString(),
                anyString(),
                any(UUID.class),
                nullable(Consumer.class)
        , nullable(com.bandyakama.chat.UserAttachment.class), nullable(String.class))).thenReturn(new ChatResponse("D’accord.", List.of()));
        UUID titree = createConversation("42");
        UUID nommee = createConversation("42");
        jdbcTemplate.update("UPDATE bandy_conversation SET label = 'Mon suivi' WHERE id = ?", nommee);

        for (String[] envoi : new String[][] {
                {titree.toString(), "combien d’agents contractuels ?"},
                {titree.toString(), "Et les stagiaires ?"},
                {nommee.toString(), "Montre-moi les stagiaires"}}) {
            mockMvc.perform(post("/api/conversations/{id}/messages", envoi[0])
                            .header("Authorization", bearerToken("42"))
                            .header("Idempotency-Key", UUID.randomUUID().toString())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"message\":\"" + envoi[1] + "\"}"))
                    .andExpect(status().isOk());
        }

        String sql = "SELECT label FROM bandy_conversation WHERE id = ?";
        assertEquals("Combien d’agents contractuels",
                jdbcTemplate.queryForObject(sql, String.class, titree));
        assertEquals("Mon suivi", jdbcTemplate.queryForObject(sql, String.class, nommee));
    }

    @Test
    void storesMessagesInOrderAndReplaysAnIdempotentRequest()
            throws Exception {
        UUID conversationId = createConversation("42");
        UUID requestId = UUID.randomUUID();
        when(assistant.respond(
                anyString(),
                anyString(),
                anyString(),
                any(UUID.class),
                nullable(Consumer.class)
        , nullable(com.bandyakama.chat.UserAttachment.class), nullable(String.class))).thenReturn(new ChatResponse(
                "Quatre agents correspondent.",
                List.of(new ChatResponse.ToolResult(
                        "searchEmployees",
                        List.of(Map.of("matricule", "A-1")),
                        Map.of("criteriaJson", "{\"filters\":[]}")))
        ));

        for (int attempt = 0; attempt < 2; attempt++) {
            mockMvc.perform(post("/api/conversations/{id}/messages", conversationId)
                            .header("Authorization", bearerToken("42"))
                            .header("Idempotency-Key", requestId.toString())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"message\":\"Cherche les agents du Service du Personnel\"}"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.message").value("Quatre agents correspondent."))
                    .andExpect(jsonPath("$.conversationId").value(conversationId.toString()));
        }

        mockMvc.perform(post("/api/conversations/{id}/messages", conversationId)
                        .header("Authorization", bearerToken("42"))
                        .header("Idempotency-Key", requestId.toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"Autre demande\"}"))
                .andExpect(status().isConflict());

        mockMvc.perform(get("/api/conversations/{id}/messages", conversationId)
                        .header("Authorization", bearerToken("42")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(3))
                .andExpect(jsonPath("$.items[0].role").value("USER"))
                .andExpect(jsonPath("$.items[1].role").value("TOOL"))
                .andExpect(jsonPath("$.items[2].role").value("ASSISTANT"));

        verify(assistant, times(1)).respond(
                anyString(),
                anyString(),
                anyString(),
                any(UUID.class),
                nullable(Consumer.class)
        , nullable(com.bandyakama.chat.UserAttachment.class), nullable(String.class));
    }

    @Test
    void reusesNonSensitiveToolResultsForIdentityCorrectionAndFollowUps()
            throws Exception {
        UUID conversationId = createConversation("42");
        when(assistant.respond(
                anyString(),
                anyString(),
                anyString(),
                any(UUID.class),
                nullable(Consumer.class)
        , nullable(com.bandyakama.chat.UserAttachment.class), nullable(String.class))).thenReturn(
                new ChatResponse(
                        "Je n’ai pas trouvé cet agent.",
                        List.of(new ChatResponse.ToolResult(
                                "get_agent_profile",
                                Map.of("found", false),
                                Map.of("query", "Josué TSIVOERY")
                        ))
                ),
                new ChatResponse(
                        "Le profil de TSIVOERY Josué Césaire est chargé.",
                        List.of(new ChatResponse.ToolResult(
                                "get_agent_profile",
                                Map.of(
                                        "found", true,
                                        "agent", Map.of(
                                                "nom", "TSIVOERY",
                                                "prenom", "Josué Césaire",
                                                "diplomes", List.of(Map.of(
                                                        "intitule",
                                                        "Licence en Gestion RH",
                                                        "annee", 2025
                                                ))
                                        )
                                ),
                                Map.of(
                                        "query",
                                        "TSIVOERY Josué Césaire"
                                )
                        ))
                ),
                new ChatResponse(
                        "Il appartient à la catégorie III.",
                        List.of()
                ),
                new ChatResponse(
                        "Il assure la gestion des dossiers du personnel.",
                        List.of()
                )
        );

        send(conversationId, "42", "Parle-moi de Josué TSIVOERY.");
        send(
                conversationId,
                "42",
                "Je crois qu’on l’appelle TSIVOERY Josué Césaire."
        );
        MvcResult categoryFollowUp = send(
                conversationId,
                "42",
                "Sait-tu à quelle catégorie il appartient"
        );
        MvcResult unexpectedFollowUp = send(
                conversationId,
                "42",
                "Et quelles responsabilités exerce-t-il au quotidien ?"
        );

        var requestedMessages = org.mockito.ArgumentCaptor.forClass(String.class);
        var contexts = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(assistant, times(4)).respond(
                requestedMessages.capture(),
                anyString(),
                contexts.capture(),
                any(UUID.class),
                nullable(Consumer.class)
        , nullable(com.bandyakama.chat.UserAttachment.class), nullable(String.class));

        String academicContext = contexts.getAllValues().get(2);
        assertTrue(academicContext.contains("Licence en Gestion RH"));
        var parsedHistory = ConversationPromptContext.parse(
                academicContext,
                objectMapper
        ).history();
        assertTrue(parsedHistory.stream().anyMatch(turn ->
                turn.role().equals("user")
                        && turn.content().contains("Parle-moi de Josué")
        ));
        assertTrue(parsedHistory.stream().anyMatch(turn ->
                turn.role().equals("assistant")
                        && turn.content().contains("Je n’ai pas trouvé")
        ));
        assertTrue(parsedHistory.stream().anyMatch(turn ->
                turn.role().equals("user")
                        && turn.content().contains("Je crois qu’on l’appelle")
        ));
        assertTrue(parsedHistory.stream().anyMatch(turn ->
                turn.role().equals("assistant")
                        && turn.content().contains("profil de TSIVOERY")
        ));
        assertEquals(
                "Sait-tu à quelle catégorie il appartient",
                requestedMessages.getAllValues().get(2)
        );
        String unexpectedContext = contexts.getAllValues().get(3);
        assertTrue(unexpectedContext.contains("Licence en Gestion RH"));
        var unexpectedHistory = ConversationPromptContext.parse(
                unexpectedContext,
                objectMapper
        ).history();
        assertTrue(unexpectedHistory.stream().anyMatch(turn ->
                turn.role().equals("user")
                        && turn.content().contains("à quelle catégorie")
        ));
        assertEquals(
                "Et quelles responsabilités exerce-t-il au quotidien ?",
                requestedMessages.getAllValues().get(3)
        );
        for (int turn = 1; turn <= 3; turn++) {
            assertTrue(activeStateBlock(contexts.getAllValues().get(turn))
                    .contains("\"toolName\":\"get_agent_profile\""));
        }
        assertEquals(
                "Il appartient à la catégorie III.",
                objectMapper.readTree(
                        categoryFollowUp.getResponse().getContentAsString()
                ).path("message").asText()
        );
        assertEquals(
                0,
                objectMapper.readTree(
                        categoryFollowUp.getResponse().getContentAsString()
                ).path("toolResults").size()
        );
        assertEquals(
                "Il assure la gestion des dossiers du personnel.",
                objectMapper.readTree(
                        unexpectedFollowUp.getResponse().getContentAsString()
                ).path("message").asText()
        );
    }

    @Test
    void suppliesPriorFiltersAndResultsForFollowUpMessages() throws Exception {
        UUID conversationId = createConversation("42");
        when(assistant.respond(
                anyString(),
                anyString(),
                anyString(),
                any(UUID.class),
                nullable(Consumer.class)
        , nullable(com.bandyakama.chat.UserAttachment.class), nullable(String.class))).thenReturn(
                new ChatResponse(
                        "Quatre agentes trouvées.",
                        List.of(new ChatResponse.ToolResult(
                                "searchEmployees",
                                List.of(Map.of(
                                        "matricule", "A-1",
                                        "direction", "Direction générale"
                                )),
                                Map.of("criteriaJson",
                                        "{\"filters\":[{\"field\":\"direction\","
                                                + "\"operator\":\"EQ\","
                                                + "\"value\":\"Direction générale\"},"
                                                + "{\"field\":\"sexe\","
                                                + "\"operator\":\"EQ\","
                                                + "\"value\":\"F\"},"
                                                + "{\"field\":\"age\","
                                                + "\"operator\":\"LT\","
                                                + "\"value\":20}]}")
                        ))
                ),
                new ChatResponse(
                        "Voici les agentes de moins de 30 ans.",
                        List.of(new ChatResponse.ToolResult(
                                "searchEmployees",
                                List.of(Map.of("matricule", "B-2")),
                                Map.of("criteriaJson",
                                        "{\"filters\":[{\"field\":\"direction\","
                                                + "\"operator\":\"EQ\","
                                                + "\"value\":\"Direction générale\"},"
                                                + "{\"field\":\"sexe\","
                                                + "\"operator\":\"EQ\","
                                                + "\"value\":\"F\"},"
                                                + "{\"field\":\"age\","
                                                + "\"operator\":\"LT\","
                                                + "\"value\":30}]}")
                        ))
                ),
                new ChatResponse("Le résultat précédent contient ces agentes.", List.of())
        );

        send(conversationId, "42", "Cherche des femmes de moins de 20 ans.");
        send(conversationId, "42", "Maintenant celles de moins de 30 ans.");
        send(conversationId, "42", "Montre leurs matricules.");

        var context = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(assistant, times(3)).respond(
                anyString(),
                anyString(),
                context.capture(),
                any(UUID.class),
                nullable(Consumer.class)
        , nullable(com.bandyakama.chat.UserAttachment.class), nullable(String.class));
        String followUpContext = context.getAllValues().get(1);
        assertTrue(followUpContext.contains("Direction générale"));
        assertTrue(followUpContext.contains("\"age\""), followUpContext);
        assertTrue(followUpContext.contains("20"));
        String resultsContext = context.getAllValues().get(2);
        assertTrue(resultsContext.contains("Direction générale"));
        assertTrue(resultsContext.contains("30"));
        assertTrue(resultsContext.contains("\"value\":\"F\""));
        assertTrue(resultsContext.contains("B-2"));
        assertTrue(followUpContext.contains("Quatre agentes trouvées."));
    }

    @Test
    void newQuestionKeepsTheActiveStateForGeminiToJudge()
            throws Exception {
        UUID conversationId = createConversation("42");
        when(assistant.respond(
                anyString(),
                anyString(),
                anyString(),
                any(UUID.class),
                nullable(Consumer.class)
        , nullable(com.bandyakama.chat.UserAttachment.class), nullable(String.class))).thenReturn(
                new ChatResponse(
                        "J’ai trouvé l’agent.",
                        List.of(new ChatResponse.ToolResult(
                                "searchEmployees",
                                List.of(Map.of("matricule", "A-7")),
                                Map.of("criteriaJson",
                                        "{\"filters\":[{\"field\":\"service\","
                                                + "\"operator\":\"EQ\","
                                                + "\"value\":\"Personnel\"}]}")
                        ))
                ),
                new ChatResponse("Je vous écoute.", List.of()),
                new ChatResponse("Voici une réponse indépendante.", List.of())
        );

        send(conversationId, "42", "Cherche les agents du Personnel.");
        var acknowledgement = send(
                conversationId,
                "42",
                "Une nouvelle question"
        );
        send(conversationId, "42", "Combien y a-t-il de directions ?");

        assertEquals(
                "Je vous écoute.",
                objectMapper.readTree(acknowledgement.getResponse().getContentAsString())
                        .path("message").asText()
        );
        var contexts = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(assistant, times(3)).respond(
                anyString(),
                anyString(),
                contexts.capture(),
                any(UUID.class),
                nullable(Consumer.class)
        , nullable(com.bandyakama.chat.UserAttachment.class), nullable(String.class));
        // Le code n'efface plus l'état sur un mot-clé : Gemini le reçoit et juge.
        assertTrue(activeStateBlock(contexts.getAllValues().get(1))
                .contains("\"toolName\":\"searchEmployees\""));
    }

    @Test
    void replacingSexKeepsTheActiveServiceFilter() throws Exception {
        UUID conversationId = createConversation("42");
        when(assistant.respond(
                anyString(),
                anyString(),
                anyString(),
                any(UUID.class),
                nullable(Consumer.class)
        , nullable(com.bandyakama.chat.UserAttachment.class), nullable(String.class))).thenReturn(
                new ChatResponse(
                        "Femmes du Service du Personnel.",
                        List.of(new ChatResponse.ToolResult(
                                "searchEmployees",
                                List.of(),
                                Map.of("criteriaJson",
                                        "{\"filters\":[{\"field\":\"service\","
                                                + "\"operator\":\"EQ\","
                                                + "\"value\":\"Service du Personnel\"},"
                                                + "{\"field\":\"sexe\","
                                                + "\"operator\":\"EQ\","
                                                + "\"value\":\"F\"}]}")
                        ))
                ),
                new ChatResponse(
                        "Hommes du Service du Personnel.",
                        List.of(new ChatResponse.ToolResult(
                                "searchEmployees",
                                List.of(Map.of("matricule", "M-1")),
                                Map.of("criteriaJson",
                                        "{\"filters\":[{\"field\":\"service\","
                                                + "\"operator\":\"EQ\","
                                                + "\"value\":\"Service du Personnel\"},"
                                                + "{\"field\":\"sexe\","
                                                + "\"operator\":\"EQ\","
                                                + "\"value\":\"M\"}]}")
                        ))
                ),
                new ChatResponse("Le filtre de service est conservé.", List.of())
        );

        send(conversationId, "42", "Cherche les femmes du Service du Personnel.");
        send(conversationId, "42", "Et les hommes ?");
        send(conversationId, "42", "Affiche les agents trouvés.");

        var context = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(assistant, times(3)).respond(
                anyString(),
                anyString(),
                context.capture(),
                any(UUID.class),
                nullable(Consumer.class)
        , nullable(com.bandyakama.chat.UserAttachment.class), nullable(String.class));
        String finalContext = context.getAllValues().get(2);
        String stateBlock = finalContext.substring(
                finalContext.indexOf(") :\n") + 4,
                finalContext.indexOf("\nRéférences aux résultats")
        );
        var structuredState = objectMapper.readTree(stateBlock);
        var filters = structuredState.path("criteria").path("filters");
        assertEquals(2, filters.size());
        assertEquals("Service du Personnel", filters.get(0).path("value").asText());
        assertEquals("M", filters.get(1).path("value").asText());
    }

    @Test
    void aNewSearchReplacesTheStoredFiltersWithGeminiArguments()
            throws Exception {
        UUID conversationId = createConversation("42");
        when(assistant.respond(
                anyString(),
                anyString(),
                anyString(),
                any(UUID.class),
                nullable(Consumer.class)
        , nullable(com.bandyakama.chat.UserAttachment.class), nullable(String.class))).thenReturn(
                new ChatResponse(
                        "Recherche dans la Direction générale.",
                        List.of(new ChatResponse.ToolResult(
                                "searchEmployees",
                                List.of(),
                                Map.of("criteriaJson",
                                        "{\"filters\":[{\"field\":\"direction\","
                                                + "\"operator\":\"EQ\","
                                                + "\"value\":\"Direction Générale\"},"
                                                + "{\"field\":\"sexe\","
                                                + "\"operator\":\"EQ\","
                                                + "\"value\":\"F\"}]}")
                        ))
                ),
                new ChatResponse(
                        "Recherche dans le Service du Personnel.",
                        List.of(new ChatResponse.ToolResult(
                                "searchEmployees",
                                List.of(),
                                Map.of("criteriaJson",
                                        "{\"filters\":[{\"field\":\"service\","
                                                + "\"operator\":\"EQ\","
                                                + "\"value\":\"Service du Personnel\"},"
                                                + "{\"field\":\"sexe\","
                                                + "\"operator\":\"EQ\","
                                                + "\"value\":\"M\"}]}")
                        ))
                )
        );

        send(
                conversationId,
                "42",
                "Cherche les femmes dans la Direction Générale."
        );
        send(
                conversationId,
                "42",
                "Cherche les hommes dans le Service du Personnel."
        );

        var contexts = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(assistant, times(2)).respond(
                anyString(),
                anyString(),
                contexts.capture(),
                any(UUID.class),
                nullable(Consumer.class)
        , nullable(com.bandyakama.chat.UserAttachment.class), nullable(String.class));
        // Gemini reçoit les filtres précédents ; ses nouveaux arguments les remplacent.
        assertTrue(activeStateBlock(contexts.getAllValues().get(1)).contains("Direction Générale"));
        JsonNode storedState = readMemoryJson(conversationId, "active_state");
        String stateJson = storedState.toString();
        assertTrue(stateJson.contains("Service du Personnel"), stateJson);
        assertFalse(stateJson.contains("Direction Générale"), stateJson);
        assertFalse(stateJson.contains("\"age\""), stateJson);
    }

    @Test
    void reconstructsMissingMemoryFromSavedToolMessages() throws Exception {
        UUID conversationId = createConversation("42");
        when(assistant.respond(
                anyString(),
                anyString(),
                anyString(),
                any(UUID.class),
                nullable(Consumer.class)
        , nullable(com.bandyakama.chat.UserAttachment.class), nullable(String.class))).thenReturn(
                new ChatResponse(
                        "Agent trouvé.",
                        List.of(new ChatResponse.ToolResult(
                                "searchEmployees",
                                List.of(Map.of("matricule", "R-9")),
                                Map.of("criteriaJson",
                                        "{\"filters\":[{\"field\":\"service\","
                                                + "\"operator\":\"EQ\","
                                                + "\"value\":\"Personnel\"}]}")
                        ))
                ),
                new ChatResponse("Le service est bien le Personnel.", List.of())
        );

        send(conversationId, "42", "Cherche au Personnel.");
        jdbcTemplate.update(
                "DELETE FROM bandy_conversation_memory WHERE conversation_id = ?",
                conversationId
        );
        send(conversationId, "42", "Et les matricules ?");

        var context = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(assistant, times(2)).respond(
                anyString(),
                anyString(),
                context.capture(),
                any(UUID.class),
                nullable(Consumer.class)
        , nullable(com.bandyakama.chat.UserAttachment.class), nullable(String.class));
        String rebuiltContext = context.getAllValues().get(1);
        assertTrue(rebuiltContext.contains("Personnel"));
        assertTrue(rebuiltContext.contains("R-9"));
    }

    @Test
    void rebuildsSummaryAndStateAfterMemoryLoss() throws Exception {
        UUID conversationId = createConversation("42");
        when(assistant.respond(
                anyString(),
                anyString(),
                anyString(),
                any(UUID.class),
                nullable(Consumer.class)
        , nullable(com.bandyakama.chat.UserAttachment.class), nullable(String.class))).thenReturn(
                new ChatResponse(
                        "Un ancien agent a été trouvé.",
                        List.of(new ChatResponse.ToolResult(
                                "searchEmployees",
                                List.of(Map.of("matricule", "OLD-RESULT-123")),
                                Map.of("criteriaJson",
                                        "{\"filters\":[{\"field\":\"direction\","
                                                + "\"operator\":\"EQ\","
                                                + "\"value\":\"Administration\"}]}")
                        ))
                ),
                new ChatResponse("La comptabilité est un nouveau sujet.", List.of()),
                new ChatResponse("Réponse trois.", List.of()),
                new ChatResponse("Réponse quatre.", List.of()),
                new ChatResponse("Réponse cinq.", List.of()),
                new ChatResponse("Réponse six.", List.of()),
                new ChatResponse("Réponse après reconstruction.", List.of())
        );

        send(conversationId, "42", "Recherche initiale de l'Administration.");
        send(conversationId, "42", "Explique la comptabilité.");
        send(conversationId, "42", "Question trois.");
        send(conversationId, "42", "Question quatre.");
        send(conversationId, "42", "Question cinq.");
        send(conversationId, "42", "Question six.");
        jdbcTemplate.update(
                "DELETE FROM bandy_conversation_memory WHERE conversation_id = ?",
                conversationId
        );
        send(conversationId, "42", "Peux-tu préciser ?");

        var context = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(assistant, times(7)).respond(
                anyString(),
                anyString(),
                context.capture(),
                any(UUID.class),
                nullable(Consumer.class)
        , nullable(com.bandyakama.chat.UserAttachment.class), nullable(String.class));
        String rebuiltContext = context.getAllValues().get(6);

        assertTrue(rebuiltContext.contains("Résumé extractif"), rebuiltContext);
        assertTrue(rebuiltContext.contains("comptabilité"), rebuiltContext);
        // L'état est reconstruit à partir du dernier outil exécuté.
        assertTrue(readMemoryJson(conversationId, "active_state")
                .toString().contains("Administration"));
    }

    @Test
    void retriesFailedProviderRequestWithoutDuplicatingUserMessage()
            throws Exception {
        UUID conversationId = createConversation("42");
        UUID requestId = UUID.randomUUID();
        when(assistant.respond(
                anyString(),
                anyString(),
                anyString(),
                any(UUID.class),
                nullable(Consumer.class)
        , nullable(com.bandyakama.chat.UserAttachment.class), nullable(String.class))).thenThrow(new IllegalStateException("provider unavailable"))
                .thenReturn(new ChatResponse("Réponse disponible.", List.of()));

        mockMvc.perform(post("/api/conversations/{id}/messages", conversationId)
                        .header("Authorization", bearerToken("42"))
                        .header("Idempotency-Key", requestId.toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"Recherche RH\"}"))
                .andExpect(status().is5xxServerError());

        mockMvc.perform(post("/api/conversations/{id}/messages", conversationId)
                        .header("Authorization", bearerToken("42"))
                        .header("Idempotency-Key", requestId.toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"Recherche RH\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.message").value("Réponse disponible."));

        Integer userMessages = jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM bandy_conversation_message
                WHERE conversation_id = ? AND role = 'USER'
                """,
                Integer.class,
                conversationId
        );
        assertEquals(1, userMessages);
    }

    @Test
    void returnsBackendToolFailuresWithoutSavingASuccessfulAssistantReply()
            throws Exception {
        UUID conversationId = createConversation("42");
        when(assistant.respond(
                anyString(),
                anyString(),
                anyString(),
                any(UUID.class),
                nullable(Consumer.class)
        , nullable(com.bandyakama.chat.UserAttachment.class), nullable(String.class))).thenThrow(new ResponseStatusException(
                org.springframework.http.HttpStatus.BAD_GATEWAY,
                "Backend indisponible."
        ));

        mockMvc.perform(post("/api/conversations/{id}/messages", conversationId)
                        .header("Authorization", bearerToken("42"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"Recherche RH\"}"))
                .andExpect(status().isBadGateway());

        Integer savedMessages = jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM bandy_conversation_message
                WHERE conversation_id = ?
                """,
                Integer.class,
                conversationId
        );
        assertEquals(1, savedMessages);
    }

    @Test
    void rejectsConcurrentRequestsForTheSameConversation() throws Exception {
        UUID conversationId = createConversation("42");
        CountDownLatch assistantStarted = new CountDownLatch(1);
        CountDownLatch releaseAssistant = new CountDownLatch(1);
        when(assistant.respond(
                anyString(),
                anyString(),
                anyString(),
                any(UUID.class),
                nullable(Consumer.class)
        , nullable(com.bandyakama.chat.UserAttachment.class), nullable(String.class))).thenAnswer(invocation -> {
            assistantStarted.countDown();
            if (!releaseAssistant.await(5, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Timed out waiting for the test.");
            }
            return new ChatResponse("Première réponse.", List.of());
        });

        CompletableFuture<MvcResult> firstRequest = CompletableFuture.supplyAsync(() -> {
            try {
                return mockMvc.perform(post(
                                "/api/conversations/{id}/messages",
                                conversationId
                        )
                                .header("Authorization", bearerToken("42"))
                                .header("Idempotency-Key", UUID.randomUUID().toString())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"message\":\"Première demande\"}"))
                        .andReturn();
            } catch (Exception exception) {
                throw new IllegalStateException(exception);
            }
        });

        try {
            assertTrue(assistantStarted.await(5, TimeUnit.SECONDS));
            mockMvc.perform(post("/api/conversations/{id}/messages", conversationId)
                            .header("Authorization", bearerToken("42"))
                            .header("Idempotency-Key", UUID.randomUUID().toString())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"message\":\"Demande simultanée\"}"))
                    .andExpect(status().isConflict());
        } finally {
            releaseAssistant.countDown();
        }

        assertEquals(200, firstRequest.get(5, TimeUnit.SECONDS)
                .getResponse()
                .getStatus());
    }

    @Test
    void processesDifferentConversationsConcurrently() throws Exception {
        UUID firstConversation = createConversation("42");
        UUID secondConversation = createConversation("42");
        CountDownLatch bothRequestsStarted = new CountDownLatch(2);
        CountDownLatch releaseAssistant = new CountDownLatch(1);
        when(assistant.respond(
                anyString(),
                anyString(),
                anyString(),
                any(UUID.class),
                nullable(Consumer.class)
        , nullable(com.bandyakama.chat.UserAttachment.class), nullable(String.class))).thenAnswer(invocation -> {
            bothRequestsStarted.countDown();
            if (!releaseAssistant.await(5, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Timed out waiting for the test.");
            }
            return new ChatResponse(
                    "Réponse à " + invocation.getArgument(0),
                    List.of()
            );
        });

        CompletableFuture<MvcResult> firstRequest = sendAsync(
                firstConversation,
                "Première demande"
        );
        CompletableFuture<MvcResult> secondRequest = sendAsync(
                secondConversation,
                "Deuxième demande"
        );

        try {
            assertTrue(bothRequestsStarted.await(5, TimeUnit.SECONDS));
        } finally {
            releaseAssistant.countDown();
        }

        assertEquals(
                200,
                firstRequest.get(5, TimeUnit.SECONDS).getResponse().getStatus()
        );
        assertEquals(
                200,
                secondRequest.get(5, TimeUnit.SECONDS).getResponse().getStatus()
        );
    }

    private CompletableFuture<MvcResult> sendAsync(
            UUID conversationId,
            String message
    ) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                return mockMvc.perform(post(
                                "/api/conversations/{id}/messages",
                                conversationId
                        )
                                .header("Authorization", bearerToken("42"))
                                .header("Idempotency-Key", UUID.randomUUID().toString())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"message\":\"" + message + "\"}"))
                        .andReturn();
            } catch (Exception exception) {
                throw new IllegalStateException(exception);
            }
        });
    }

    @Test
    void buildsAnIncrementalSummaryAndRejectsInvalidPaging() throws Exception {
        UUID conversationId = createConversation("42");
        when(assistant.respond(
                anyString(),
                anyString(),
                anyString(),
                any(UUID.class),
                nullable(Consumer.class)
        , nullable(com.bandyakama.chat.UserAttachment.class), nullable(String.class))).thenAnswer(invocation -> new ChatResponse(
                "Réponse " + invocation.getArgument(0),
                List.of()
        ));

        for (int index = 0; index < 10; index++) {
            String message = index == 0
                    ? "Ancien sujet 0 contact admin@example.org, matricule "
                            + "RH1234567, téléphone 0341234567"
                    : "Ancien sujet " + index;
            send(conversationId, "42", message);
        }
        send(conversationId, "42", "Dernière demande de suite");

        var context = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(assistant, times(11)).respond(
                anyString(),
                anyString(),
                context.capture(),
                any(UUID.class),
                nullable(Consumer.class)
        , nullable(com.bandyakama.chat.UserAttachment.class), nullable(String.class));
        String finalContext = context.getAllValues().get(10);
        assertTrue(finalContext
                .contains("Résumé extractif des échanges plus anciens"));
        assertTrue(finalContext.contains("Ancien sujet 0"));
        assertTrue(finalContext.contains("Ancien sujet 4"));
        assertTrue(finalContext.contains("Ancien sujet 5"));
        assertTrue(finalContext.contains("Ancien sujet 9"));
        assertTrue(finalContext.contains("[email]"));
        assertTrue(finalContext.contains("[identifiant]"));
        assertTrue(finalContext.contains("[numero]"));
        assertFalse(finalContext.contains("admin@example.org"));
        assertFalse(finalContext.contains("RH1234567"));
        assertFalse(finalContext.contains("0341234567"));
        var recentHistory = ConversationPromptContext.parse(
                finalContext,
                objectMapper
        ).history();
        assertEquals(10, recentHistory.size());
        assertEquals("user", recentHistory.get(0).role());
        assertEquals("assistant", recentHistory.get(1).role());
        assertTrue(recentHistory.stream().anyMatch(turn ->
                turn.content().equals("Ancien sujet 5")
        ));
        assertTrue(recentHistory.stream().anyMatch(turn ->
                turn.content().equals("Ancien sujet 9")
        ));
        assertFalse(recentHistory.stream().anyMatch(turn ->
                turn.content().equals("Ancien sujet 4")
        ));

        mockMvc.perform(get("/api/conversations")
                        .header("Authorization", bearerToken("42"))
                        .param("page", "-1"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void keepsStructuredStateAndResultIdentifiersWithinContextLimit()
            throws Exception {
        UUID conversationId = createConversation("42");
        when(assistant.respond(
                anyString(),
                anyString(),
                anyString(),
                any(UUID.class),
                nullable(Consumer.class)
        , nullable(com.bandyakama.chat.UserAttachment.class), nullable(String.class))).thenReturn(new ChatResponse(
                "J’ai trouvé un agent.",
                List.of(new ChatResponse.ToolResult(
                        "searchEmployees",
                        List.of(Map.of(
                                "matricule", "KEEP-001",
                                "details", "d".repeat(7000)
                        )),
                        Map.of("criteriaJson",
                                "{\"filters\":[{\"field\":\"service\","
                                        + "\"operator\":\"EQ\","
                                        + "\"value\":\"Service du Personnel\"}]}")
                ))
        ));

        send(conversationId, "42", "Cherche un agent du Personnel.");

        JsonNode activeState = objectMapper.readTree(jdbcTemplate.queryForObject("""
                SELECT active_state::text FROM bandy_conversation_memory
                WHERE conversation_id = ?
                """,
                String.class,
                conversationId
        ));
        ConversationRepository constrainedRepository =
                new ConversationRepository(
                        jdbcTemplate,
                        objectMapper,
                        8,
                        4000,
                        1800
                );
        String context = constrainedRepository.contextForModelRequest(
                conversationId,
                UUID.randomUUID(),
                activeState
        );

        assertTrue(context.length() <= 1800);
        assertTrue(context.contains("Service du Personnel"), context);
        assertTrue(context.contains("KEEP-001"), context);
    }

    @Test
    void rejectsConversationWindowsOutsideEightToTenMessages() {
        assertThrows(
                IllegalArgumentException.class,
                () -> new ConversationRepository(
                        jdbcTemplate,
                        objectMapper,
                        7,
                        4000,
                        18000
                )
        );
        assertThrows(
                IllegalArgumentException.class,
                () -> new ConversationRepository(
                        jdbcTemplate,
                        objectMapper,
                        11,
                        4000,
                        18000
                )
        );
    }

    @Test
    void doesNotPersistSensitiveToolPayloadsInConversationMemoryOrReplay()
            throws Exception {
        jdbcTemplate.update(
                "DELETE FROM bandy_tool WHERE name = 'getMyProfile'"
        );
        jdbcTemplate.update("""
                INSERT INTO bandy_tool (
                    name, description, when_to_use, http_method, endpoint_url,
                    enabled, sensitive
                ) VALUES (
                    'getMyProfile', 'Self profile', 'Only for profile questions',
                    'GET', 'http://localhost/profile', TRUE, TRUE
                )
                """);
        UUID conversationId = createConversation("42");
        UUID requestId = UUID.randomUUID();
        when(assistant.respond(
                anyString(),
                anyString(),
                anyString(),
                any(UUID.class),
                nullable(Consumer.class)
        , nullable(com.bandyakama.chat.UserAttachment.class), nullable(String.class))).thenReturn(new ChatResponse(
                "Votre profil est chargé.",
                List.of(new ChatResponse.ToolResult(
                        "getMyProfile",
                        Map.of("email", "private@example.test"),
                        Map.of()
                ))
        ));

        mockMvc.perform(post("/api/conversations/{id}/messages", conversationId)
                        .header("Authorization", bearerToken("42"))
                        .header("Idempotency-Key", requestId.toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"Que sais-tu sur moi ?\"}"))
                .andExpect(status().isOk());
        mockMvc.perform(post("/api/conversations/{id}/messages", conversationId)
                        .header("Authorization", bearerToken("42"))
                        .header("Idempotency-Key", requestId.toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"Que sais-tu sur moi ?\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.toolResults.length()").value(0));

        assertEquals(2, jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM bandy_conversation_message
                WHERE conversation_id = ?
                """,
                Integer.class,
                conversationId
        ));
        assertEquals(0, jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM bandy_conversation_message
                WHERE conversation_id = ? AND content LIKE '%private@example.test%'
                """,
                Integer.class,
                conversationId
        ));
        // Seule la trace de l'appel reste, sans le contenu sensible.
        JsonNode references = readMemoryJson(conversationId, "result_references");
        assertEquals(1, references.size());
        assertFalse(references.toString().contains("private@example.test"), references.toString());
        String savedResponse = jdbcTemplate.queryForObject("""
                SELECT response_json FROM bandy_conversation_request
                WHERE conversation_id = ? AND idempotency_key = ?
                """,
                String.class,
                conversationId,
                requestId
        );
        assertFalse(savedResponse.contains("private@example.test"));
    }

    @Test
    void recordsEveryCalledToolNameIncludingSensitiveOnesAndActions() throws Exception {
        UUID conversationId = createConversation("42");
        when(assistant.respond(
                anyString(), anyString(), anyString(), any(UUID.class), nullable(Consumer.class)
        , nullable(com.bandyakama.chat.UserAttachment.class), nullable(String.class))).thenReturn(new ChatResponse(
                "Je propose le formulaire prérempli.",
                List.of(),
                null,
                List.of(new ChatResponse.Action(
                        "PREPARE", "prepare_agent_update", "/agents/3", Map.of("telephone", "034")
                )),
                List.of(new ChatResponse.ToolState("get_agent_profile", Map.of("query", "DEMO-010")))
        ));

        send(conversationId, "42", "change le téléphone de Toky");

        String metadata = jdbcTemplate.queryForObject("""
                SELECT metadata::text FROM bandy_conversation_message
                WHERE conversation_id = ? AND role = 'ASSISTANT'
                """, String.class, conversationId);
        assertTrue(metadata.contains("get_agent_profile"), metadata);
        assertTrue(metadata.contains("prepare_agent_update"), metadata);
        // Le nom seulement : ni argument, ni résultat.
        assertFalse(metadata.contains("DEMO-010"), metadata);
    }

    @Test
    void eachResultReferenceKeepsTheRequestItAnswered() throws Exception {
        UUID conversationId = createConversation("42");
        when(assistant.respond(
                anyString(),
                anyString(),
                anyString(),
                any(UUID.class),
                nullable(Consumer.class)
        , nullable(com.bandyakama.chat.UserAttachment.class), nullable(String.class))).thenReturn(
                new ChatResponse(
                        "Les services de la DSI sont dirigés par Tiana et Hanta.",
                        List.of(new ChatResponse.ToolResult(
                                "get_organization_info",
                                List.of(Map.of("nom", "RAKOTOMALALA", "prenom", "Hery"),
                                        Map.of("nom", "ANDRIAMIHARISOA", "prenom", "Tiana")),
                                Map.of("operation", "GET_RESPONSIBLE")
                        ))
                ),
                new ChatResponse("Voici leurs profils.", List.of())
        );

        send(conversationId, "42", "qui dirige la direction des systèmes d'information ?");
        send(conversationId, "42", "j'aimerais voir leurs profils");

        assertEquals(
                "qui dirige la direction des systèmes d'information ?",
                readMemoryJson(conversationId, "result_references").get(0).path("question").asText()
        );
        // Gemini voit à quelle demande répondait la liste brute, et sa propre réponse.
        var contexts = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(assistant, times(2)).respond(
                anyString(), anyString(), contexts.capture(), any(UUID.class), nullable(Consumer.class)
        , nullable(com.bandyakama.chat.UserAttachment.class), nullable(String.class));
        String context = ConversationPromptContext.parse(
                contexts.getAllValues().get(1), objectMapper
        ).context();
        assertTrue(context.contains("\"question\":\"qui dirige la direction des systèmes d'information ?\""));
        assertFalse(context.contains("priment"));
    }

    @Test
    void theConnectedUserContextReachesTheModel() throws Exception {
        UUID conversationId = createConversation("42");
        conversationRepository.saveUserContext(
                conversationId, objectMapper.readTree("{\"prenom\":\"Tiana\"}")
        );
        when(assistant.respond(
                anyString(), anyString(), anyString(), any(UUID.class), nullable(Consumer.class)
        , nullable(com.bandyakama.chat.UserAttachment.class), nullable(String.class))).thenReturn(new ChatResponse("Bonjour Tiana !", List.of()));

        send(conversationId, "42", "bonjour");

        var contexts = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(assistant).respond(
                anyString(), anyString(), contexts.capture(), any(UUID.class), nullable(Consumer.class)
        , nullable(com.bandyakama.chat.UserAttachment.class), nullable(String.class));
        String context = ConversationPromptContext.parse(
                contexts.getValue(), objectMapper
        ).context();
        assertTrue(context.contains("Utilisateur connecté"), context);
        assertTrue(context.contains("\"prenom\":\"Tiana\""), context);
    }

    @Test
    void returnsNavigationActionsAndReplaysThemIdempotently() throws Exception {
        UUID conversationId = createConversation("42");
        UUID requestId = UUID.randomUUID();
        when(assistant.respond(
                anyString(),
                anyString(),
                anyString(),
                any(UUID.class),
                nullable(Consumer.class)
        , nullable(com.bandyakama.chat.UserAttachment.class), nullable(String.class))).thenReturn(new ChatResponse(
                "Je vous propose d’ouvrir sa fiche.",
                List.of(),
                null,
                List.of(new ChatResponse.Action("NAVIGATE", "open_agent_record", "/agents/101", null)),
                List.of()
        ));

        for (int attempt = 0; attempt < 2; attempt++) {
            mockMvc.perform(post("/api/conversations/{id}/messages", conversationId)
                            .header("Authorization", bearerToken("42"))
                            .header("Idempotency-Key", requestId.toString())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"message\":\"ouvre la fiche de Jean Rakoto\"}"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.toolResults.length()").value(0))
                    .andExpect(jsonPath("$.actions[0].type").value("NAVIGATE"))
                    .andExpect(jsonPath("$.actions[0].route").value("/agents/101"));
        }
        // L'historique garde l'action proposée : le lien s'affiche encore en rouvrant la conversation.
        mockMvc.perform(get("/api/conversations/{id}/messages", conversationId)
                        .header("Authorization", bearerToken("42")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[1].role").value("ASSISTANT"))
                .andExpect(jsonPath("$.items[1].metadata.actions[0].type").value("NAVIGATE"))
                .andExpect(jsonPath("$.items[1].metadata.actions[0].route").value("/agents/101"));
        verify(assistant, times(1)).respond(
                anyString(),
                anyString(),
                anyString(),
                any(UUID.class),
                nullable(Consumer.class)
        , nullable(com.bandyakama.chat.UserAttachment.class), nullable(String.class));
    }

    @Test
    void returnsSafeSearchCardsOnceWithoutPersistingSensitiveCandidates()
            throws Exception {
        // Le caractère sensible vient uniquement du catalogue.
        jdbcTemplate.update("DELETE FROM bandy_tool WHERE name = 'search_agents'");
        jdbcTemplate.update("""
                INSERT INTO bandy_tool (
                    name, description, when_to_use, http_method, endpoint_url,
                    enabled, sensitive
                ) VALUES (
                    'search_agents', 'Agent search', 'For agent searches',
                    'GET', 'http://localhost/agents', TRUE, TRUE
                )
                """);
        UUID conversationId = createConversation("42");
        UUID requestId = UUID.randomUUID();
        when(assistant.respond(
                anyString(),
                anyString(),
                anyString(),
                any(UUID.class),
                nullable(Consumer.class)
        , nullable(com.bandyakama.chat.UserAttachment.class), nullable(String.class))).thenReturn(new ChatResponse(
                "Un agent correspond.",
                List.of(new ChatResponse.ToolResult(
                        "search_agents",
                        Map.of(
                                "total", 1,
                                "agents", List.of(Map.of(
                                        "id", 42,
                                        "nom", "RAKOTO",
                                        "prenom", "Miora",
                                        "poste", "Gestionnaire",
                                        "service", "Finances",
                                        "score_correspondance", 0.87,
                                        "correspondance", Map.of("diplomes", "Licence Informatique (2017)")
                                )),
                                "groupes", List.of(Map.of("direction", "Finances", "nombre", 1))
                        ),
                        Map.of("criteriaJson", "{\"must\":[{\"field\":\"nom\",\"operator\":\"FUZZY\",\"value\":\"Rakoto\"}]}")
                ))
        ));

        mockMvc.perform(post("/api/conversations/{id}/messages", conversationId)
                        .header("Authorization", bearerToken("42"))
                        .header("Idempotency-Key", requestId.toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"Cherche Miora Rakoto\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.toolResults[0].name").value("search_agents"))
                .andExpect(jsonPath("$.toolResults[0].result.agents[0].id").value(42))
                .andExpect(jsonPath("$.toolResults[0].result.agents[0].score_correspondance").value(0.87))
                // Tout ce que l'API a donné à cet utilisateur, pour ce tour seulement.
                .andExpect(jsonPath("$.toolResults[0].result.agents[0].correspondance.diplomes").value("Licence Informatique (2017)"))
                .andExpect(jsonPath("$.toolResults[0].result.groupes[0].nombre").value(1))
                .andExpect(jsonPath("$.toolResults[0].arguments.criteriaJson").exists());

        mockMvc.perform(post("/api/conversations/{id}/messages", conversationId)
                        .header("Authorization", bearerToken("42"))
                        .header("Idempotency-Key", requestId.toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"Cherche Miora Rakoto\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.toolResults.length()").value(0));

        assertEquals(2, jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM bandy_conversation_message
                WHERE conversation_id = ?
                """,
                Integer.class,
                conversationId
        ));
        // Du résultat sensible, seuls les critères, le total et les identifiants (pour
        // « celui-ci », « le deuxième ») restent pour le tour suivant.
        JsonNode references = readMemoryJson(conversationId, "result_references");
        assertEquals(1, references.size());
        assertEquals(1, references.get(0).path("result").path("total").asInt());
        assertEquals(42, references.get(0).path("result").path("elements").get(0).path("id").asInt());
        assertTrue(references.get(0).path("listeAfficheeSousLaReponse").asBoolean());
        String memoire = references.get(0).path("result").toString();
        assertFalse(memoire.contains("RAKOTO") || memoire.contains("Miora")
                || memoire.contains("Gestionnaire") || memoire.contains("Licence"), memoire);
        String savedResponse = jdbcTemplate.queryForObject("""
                SELECT response_json FROM bandy_conversation_request
                WHERE conversation_id = ? AND idempotency_key = ?
                """,
                String.class,
                conversationId,
                requestId
        );
        assertFalse(savedResponse.contains("RAKOTO"));
        assertFalse(savedResponse.contains("Licence Informatique"));
        assertFalse(savedResponse.contains("criteriaJson"));
    }

    @Test
    void renamesArchivesAndRejectsFurtherMessages() throws Exception {
        UUID conversationId = createConversation("42");
        mockMvc.perform(patch("/api/conversations/{id}", conversationId)
                        .header("Authorization", bearerToken("42"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"label\":\"Recherche agents\"}"))
                .andExpect(status().isNoContent());
        mockMvc.perform(get("/api/conversations/{id}", conversationId)
                        .header("Authorization", bearerToken("42")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.label").value("Recherche agents"));

        mockMvc.perform(post("/api/conversations/{id}/archive", conversationId)
                        .header("Authorization", bearerToken("42")))
                .andExpect(status().isNoContent());

        mockMvc.perform(post("/api/conversations/{id}/messages", conversationId)
                        .header("Authorization", bearerToken("42"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"Bonjour\"}"))
                .andExpect(status().isConflict());
    }

    @Test
    void permanentlyDeletesOwnedConversationAndCascadesItsHistory()
            throws Exception {
        UUID conversationId = createConversation("42");
        when(assistant.respond(
                anyString(),
                anyString(),
                anyString(),
                any(UUID.class),
                nullable(Consumer.class)
        , nullable(com.bandyakama.chat.UserAttachment.class), nullable(String.class))).thenReturn(new ChatResponse("Réponse conservée.", List.of()));
        send(conversationId, "42", "Question conservée.");

        mockMvc.perform(delete(
                        "/api/conversations/{id}",
                        conversationId
                )
                        .header("Authorization", bearerToken("43")))
                .andExpect(status().isNotFound());
        mockMvc.perform(delete(
                        "/api/conversations/{id}",
                        conversationId
                )
                        .header("Authorization", bearerToken("42")))
                .andExpect(status().isNoContent());

        assertEquals(0, jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM bandy_conversation_message
                WHERE conversation_id = ?
                """,
                Integer.class,
                conversationId
        ));
        assertEquals(0, jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM bandy_conversation_memory
                WHERE conversation_id = ?
                """,
                Integer.class,
                conversationId
        ));
        mockMvc.perform(get(
                        "/api/conversations/{id}",
                        conversationId
                )
                        .header("Authorization", bearerToken("42")))
                .andExpect(status().isNotFound());
    }

    @Test
    void rejectsDeletionWhileConversationIsProcessing() throws Exception {
        UUID conversationId = createConversation("42");
        java.sql.Timestamp processingUntil =
                java.sql.Timestamp.from(Instant.now().plusSeconds(60));
        jdbcTemplate.update("""
                UPDATE bandy_conversation
                SET active_request_id = ?, processing_until = ?
                WHERE id = ?
                """,
                UUID.randomUUID(),
                processingUntil,
                conversationId
        );

        mockMvc.perform(delete(
                        "/api/conversations/{id}",
                        conversationId
                )
                        .header("Authorization", bearerToken("42")))
                .andExpect(status().isConflict());

        mockMvc.perform(get(
                        "/api/conversations/{id}",
                        conversationId
                )
                        .header("Authorization", bearerToken("42")))
                .andExpect(status().isOk());
    }

    @Test
    void rejectsBlankMessagesAndUnknownConversationIds() throws Exception {
        mockMvc.perform(post("/api/conversations/{id}/messages", UUID.randomUUID())
                        .header("Authorization", bearerToken("42"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\" \"}"))
                .andExpect(status().isBadRequest());

        mockMvc.perform(get("/api/conversations/{id}", UUID.randomUUID())
                        .header("Authorization", bearerToken("42")))
                .andExpect(status().isNotFound());
    }

    @Test
    void anAttachmentReachesTheModelForThisTurnOnlyAndHistoryKeepsItsMention() throws Exception {
        UUID conversationId = createConversation("42");
        byte[] photo = "fausse-photo-de-diplome".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        when(assistant.respond(anyString(), anyString(), anyString(), any(UUID.class),
                nullable(Consumer.class), nullable(com.bandyakama.chat.UserAttachment.class), nullable(String.class)))
                .thenReturn(new ChatResponse("J’ai lu le diplôme.", List.of()));

        mockMvc.perform(post("/api/conversations/{id}/messages", conversationId)
                        .header("Authorization", bearerToken("42"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "message", "Ajoute ce diplôme à Zo",
                                "attachment", Map.of(
                                        "name", "diplome.jpg",
                                        "mimeType", "image/jpeg",
                                        "data", java.util.Base64.getEncoder().encodeToString(photo)
                                )
                        ))))
                .andExpect(status().isOk());
        // Une pièce seule, sans texte, est aussi un message.
        mockMvc.perform(post("/api/conversations/{id}/messages", conversationId)
                        .header("Authorization", bearerToken("42"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "attachment", Map.of("name", "cin.pdf", "mimeType", "application/pdf",
                                        "data", java.util.Base64.getEncoder().encodeToString(photo))
                        ))))
                .andExpect(status().isOk());

        var messages = org.mockito.ArgumentCaptor.forClass(String.class);
        var attachments = org.mockito.ArgumentCaptor.forClass(com.bandyakama.chat.UserAttachment.class);
        verify(assistant, times(2)).respond(messages.capture(), anyString(), anyString(), any(UUID.class),
                nullable(Consumer.class), attachments.capture(), nullable(String.class));
        assertEquals("Ajoute ce diplôme à Zo\n[Pièce jointe : diplome.jpg, 1 Ko]", messages.getAllValues().get(0));
        assertEquals("[Pièce jointe : cin.pdf, 1 Ko]", messages.getAllValues().get(1));
        assertEquals("image/jpeg", attachments.getAllValues().get(0).mimeType());
        assertTrue(java.util.Arrays.equals(photo, attachments.getAllValues().get(0).data()));

        // L'historique ne garde que la mention, jamais le contenu.
        String stored = jdbcTemplate.queryForObject(
                "SELECT string_agg(CAST(content AS VARCHAR), ' ') FROM bandy_conversation_message WHERE conversation_id = ?",
                String.class, conversationId);
        assertTrue(stored.contains("[Pièce jointe : diplome.jpg, 1 Ko]"), stored);
        assertTrue(!stored.contains(java.util.Base64.getEncoder().encodeToString(photo)), stored);

        mockMvc.perform(post("/api/conversations/{id}/messages", conversationId)
                        .header("Authorization", bearerToken("42"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "message", "Lis ceci",
                                "attachment", Map.of("name", "script.exe", "mimeType", "application/x-msdownload",
                                        "data", java.util.Base64.getEncoder().encodeToString(photo))
                        ))))
                .andExpect(status().isBadRequest());
        verify(assistant, times(2)).respond(anyString(), anyString(), anyString(), any(UUID.class),
                nullable(Consumer.class), nullable(com.bandyakama.chat.UserAttachment.class), nullable(String.class));
    }

    private UUID createConversation(String subject) throws Exception {
        return createConversation(subject, null);
    }

    private UUID createConversation(String subject, String audience)
            throws Exception {
        MvcResult result = mockMvc.perform(post("/api/conversations")
                        .header("Authorization", bearerToken(subject, audience)))
                .andExpect(status().isCreated())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString())
                .get("id")
                .traverse(objectMapper)
                .readValueAs(UUID.class);
    }

    @Test
    void failedTurnIsNotShownToGeminiAsAnUnansweredQuestion() throws Exception {
        UUID conversationId = createConversation("42");
        when(assistant.respond(
                anyString(),
                anyString(),
                anyString(),
                any(UUID.class),
                nullable(Consumer.class)
        , nullable(com.bandyakama.chat.UserAttachment.class), nullable(String.class)))
                .thenThrow(new ResponseStatusException(
                        org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE,
                        "Gemini est temporairement indisponible."
                ))
                .thenReturn(new ChatResponse("Voici les agents des impôts.", List.of()));

        mockMvc.perform(post("/api/conversations/{id}/messages", conversationId)
                        .header("Authorization", bearerToken("42"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"les agents de la direction du budget\"}"))
                .andExpect(status().isServiceUnavailable());
        send(conversationId, "42", "et à la direction des impôts ?");

        var contexts = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(assistant, times(2)).respond(
                anyString(),
                anyString(),
                contexts.capture(),
                any(UUID.class),
                nullable(Consumer.class)
        , nullable(com.bandyakama.chat.UserAttachment.class), nullable(String.class));
        var history = ConversationPromptContext.parse(
                contexts.getAllValues().get(1),
                objectMapper
        ).history();
        assertFalse(history.stream().anyMatch(turn ->
                turn.content().contains("direction du budget")
        ));
        // Le message reste enregistré : seul l'historique envoyé à Gemini l'écarte.
        assertEquals(1, jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM bandy_conversation_message
                WHERE conversation_id = ? AND content LIKE '%direction du budget%'
                """,
                Integer.class,
                conversationId
        ));
    }

    private MvcResult send(UUID conversationId, String subject, String message)
            throws Exception {
        return mockMvc.perform(post(
                                "/api/conversations/{id}/messages",
                                conversationId
                        )
                        .header("Authorization", bearerToken(subject))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                Map.of("message", message)
                        )))
                .andExpect(status().isOk())
                .andReturn();
    }

    private JsonNode readMemoryJson(UUID conversationId, String field)
            throws Exception {
        String stored = jdbcTemplate.queryForObject(
                "SELECT " + field + "::text FROM bandy_conversation_memory "
                        + "WHERE conversation_id = ?",
                String.class,
                conversationId
        );
        JsonNode parsed = objectMapper.readTree(stored);
        return parsed.isTextual()
                ? objectMapper.readTree(parsed.textValue())
                : parsed;
    }

    /** Ligne de l'état actif transmise à Gemini dans le contexte du tour. */
    private String activeStateBlock(String serializedContext) {
        String context = ConversationPromptContext.parse(serializedContext, objectMapper).context();
        int heading = context.indexOf("État structuré précédent");
        if (heading < 0) {
            return "";
        }
        int start = context.indexOf('\n', heading) + 1;
        int end = context.indexOf('\n', start);
        return context.substring(start, end < 0 ? context.length() : end);
    }

    private String bearerToken(String subject) {
        return bearerToken(subject, null);
    }

    private String bearerToken(String subject, String audience) {
        try {
            String header = encode(
                    "{\"alg\":\"HS256\",\"typ\":\"JWT\"}"
                            .getBytes(StandardCharsets.UTF_8)
            );
            Map<String, Object> values = new java.util.HashMap<>();
            values.put("sub", subject);
            values.put("iat", 1);
            values.put("exp", Instant.now().getEpochSecond() + 3600);
            if (audience != null) {
                values.put("aud", audience);
            }
            String claims = encode(objectMapper.writeValueAsBytes(values));
            String signingInput = header + "." + claims;
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(
                    SECRET.getBytes(StandardCharsets.UTF_8),
                    "HmacSHA256"
            ));
            return "Bearer " + signingInput + "."
                    + encode(mac.doFinal(
                            signingInput.getBytes(StandardCharsets.US_ASCII)
                    ));
        } catch (Exception exception) {
            throw new IllegalStateException(exception);
        }
    }

    private String encode(byte[] value) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(value);
    }
}
