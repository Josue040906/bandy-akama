package com.bandyakama.service;

import com.anthropic.client.AnthropicClient;
import com.anthropic.core.ObjectMappers;
import com.anthropic.core.RequestOptions;
import com.anthropic.models.beta.messages.BetaMessage;
import com.anthropic.models.beta.messages.BetaMessageParam;
import com.anthropic.models.beta.messages.MessageCreateParams;
import com.bandyakama.assistant.AssistantConfigurationRepository;
import com.bandyakama.assistant.AssistantConfigurationSnapshot;
import com.bandyakama.assistant.AssistantProfile;
import com.bandyakama.chat.ChatResponse;
import com.bandyakama.chat.UserAttachment;
import com.bandyakama.conversation.ConversationPromptContext;
import com.bandyakama.observability.PerformanceTelemetry;
import com.bandyakama.tool.ToolDefinition;
import com.bandyakama.tool.ToolParameter;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ClaudeAssistantTest {
    private final AnthropicClient client = mock(AnthropicClient.class, RETURNS_DEEP_STUBS);
    private final AssistantTools tools = mock(AssistantTools.class);
    private final AssistantConfigurationRepository configuration = mock(AssistantConfigurationRepository.class);
    private final ObjectMapper objectMapper = new ObjectMapper();

    private ClaudeAssistant assistant(int maxToolRounds) {
        ToolParameter criteria = new ToolParameter("criteriaJson", "string", "Critères.", true);
        ToolDefinition search = new ToolDefinition("search_agents", "Recherche les agents.", "POST",
                "http://localhost:8080/api/recherche/agents/avancee", List.of(criteria));
        search.setWhenToUse("Pour chercher ou compter des agents.");
        when(configuration.get()).thenReturn(new AssistantConfigurationSnapshot(
                new AssistantProfile("Band'IAkam", "Assistant RH", "Réponds en français."), List.of(search)));
        return new ClaudeAssistant(client, "cle-de-test", "claude-opus-5-5", "medium", 8000, 30000, true,
                maxToolRounds, configuration, tools, mock(PerformanceTelemetry.class), objectMapper);
    }

    private static BetaMessage message(String json) throws Exception {
        return ObjectMappers.jsonMapper().readValue(json, BetaMessage.class);
    }

    private static final String APPEL_OUTIL = """
            {"id":"msg_1","type":"message","role":"assistant","model":"claude-opus-5-5",
             "content":[{"type":"thinking","thinking":"","signature":"sig-1"},
                        {"type":"tool_use","id":"toolu_1","name":"search_agents","input":{"criteriaJson":"{\\"must\\":[]}"}}],
             "stop_reason":"tool_use","stop_sequence":null,"usage":{"input_tokens":120,"output_tokens":30}}
            """;

    private static final String REPONSE = """
            {"id":"msg_2","type":"message","role":"assistant","model":"claude-opus-5-5",
             "content":[{"type":"text","text":"Il y a 133 agents en activité."}],
             "stop_reason":"end_turn","stop_sequence":null,
             "usage":{"input_tokens":150,"output_tokens":12,"cache_read_input_tokens":110}}
            """;

    @Test
    void executesTheRequestedToolThenAnswersWithItsResult() throws Exception {
        ClaudeAssistant assistant = assistant(4);
        when(client.beta().messages().create(any(MessageCreateParams.class), any(RequestOptions.class)))
                .thenReturn(message(APPEL_OUTIL), message(REPONSE));
        when(tools.execute(eq("search_agents"), any(), anyString(), any(), any(), any(), any()))
                .thenReturn(new AssistantTools.Execution(Map.of("total", 133), false, false, null));

        ChatResponse response = assistant.respond("Combien d'agents ?", "Bearer jeton", "", UUID.randomUUID(), null, null);

        assertEquals("Il y a 133 agents en activité.", response.message());
        verify(tools).execute(eq("search_agents"), eq(Map.of("criteriaJson", "{\"must\":[]}")),
                eq("Bearer jeton"), any(), any(), any(), any());

        ArgumentCaptor<MessageCreateParams> requetes = ArgumentCaptor.forClass(MessageCreateParams.class);
        verify(client.beta().messages(), times(2)).create(requetes.capture(), any(RequestOptions.class));
        List<BetaMessageParam> suite = requetes.getAllValues().get(1).messages();
        assertEquals(3, suite.size());
        String json = ObjectMappers.jsonMapper().writeValueAsString(suite);
        // La réflexion de Claude revient telle quelle, et le résultat porte l'identifiant de l'appel.
        assertTrue(json.contains("\"signature\":\"sig-1\""), json);
        assertTrue(json.contains("\"tool_use_id\":\"toolu_1\""), json);
        assertTrue(json.contains("133"), json);
        // Le catalogue est envoyé et la consigne mise en cache, avec le repli en cas de refus.
        String premiere = ObjectMappers.jsonMapper().writeValueAsString(requetes.getAllValues().get(0)._body());
        assertTrue(premiere.contains("\"name\":\"search_agents\""), premiere);
        assertTrue(premiere.contains("\"cache_control\""), premiere);
        assertTrue(premiere.contains("\"fallbacks\":\"default\""), premiere);
    }

    @Test
    void answersWithoutToolsOnceTheRoundLimitIsReached() throws Exception {
        ClaudeAssistant assistant = assistant(1);
        when(client.beta().messages().create(any(MessageCreateParams.class), any(RequestOptions.class)))
                .thenReturn(message(APPEL_OUTIL), message(APPEL_OUTIL.replace("toolu_1", "toolu_2")), message(REPONSE));
        when(tools.execute(any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(new AssistantTools.Execution(Map.of("total", 133), false, false, null));
        when(tools.finalPrompt(any(), any(), any())).thenReturn("Réponds avec les résultats obtenus.");

        ChatResponse response = assistant.respond("Combien d'agents ?", "Bearer jeton", "", UUID.randomUUID(), null, null);

        assertEquals("Il y a 133 agents en activité.", response.message());
        ArgumentCaptor<MessageCreateParams> requetes = ArgumentCaptor.forClass(MessageCreateParams.class);
        verify(client.beta().messages(), times(3)).create(requetes.capture(), any(RequestOptions.class));
        MessageCreateParams derniere = requetes.getAllValues().get(2);
        assertTrue(derniere.tools().isEmpty() || derniere.tools().get().isEmpty());
    }

    @Test
    void haikuIsCalledWithoutTheServerSideFallback() throws Exception {
        ToolDefinition aucun = new ToolDefinition("search_agents", "Recherche.", "POST", "http://localhost:8080/x", List.of());
        aucun.setWhenToUse("Toujours.");
        when(configuration.get()).thenReturn(new AssistantConfigurationSnapshot(
                new AssistantProfile("Band'IAkam", "Assistant RH", "Réponds en français."), List.of(aucun)));
        ClaudeAssistant haiku = new ClaudeAssistant(client, "cle", "claude-haiku-5-5", "low", 4000, 30000, true,
                4, configuration, tools, mock(PerformanceTelemetry.class), objectMapper);
        when(client.beta().messages().create(any(MessageCreateParams.class), any(RequestOptions.class)))
                .thenReturn(message(REPONSE));

        haiku.respond("Bonjour", "Bearer jeton", "", UUID.randomUUID(), null, null);

        ArgumentCaptor<MessageCreateParams> requete = ArgumentCaptor.forClass(MessageCreateParams.class);
        verify(client.beta().messages()).create(requete.capture(), any(RequestOptions.class));
        assertFalse(ObjectMappers.jsonMapper().writeValueAsString(requete.getValue()._body()).contains("fallbacks"));
    }

    @Test
    void saysPlainlyWhenTheRequestIsRefused() throws Exception {
        BetaMessage refus = message("""
                {"id":"msg_3","type":"message","role":"assistant","model":"claude-opus-5-5","content":[],
                 "stop_reason":"refusal","stop_sequence":null,"usage":{"input_tokens":10,"output_tokens":0}}
                """);
        assertEquals("Je ne peux pas répondre à cette demande. Pouvez-vous la reformuler ?", ClaudeAssistant.answer(refus));
    }

    @Test
    void putsThePdfBeforeTheTextAndStartsTheHistoryWithTheUser() throws Exception {
        BetaMessageParam avecPiece = ClaudeAssistant.userMessage("Lis ce document.",
                new UserAttachment("lettre.pdf", "application/pdf", new byte[]{1, 2, 3}));
        String json = ObjectMappers.jsonMapper().writeValueAsString(avecPiece);
        assertTrue(json.indexOf("\"document\"") < json.indexOf("Lis ce document."), json);

        List<BetaMessageParam> historique = ClaudeAssistant.toClaudeHistory(List.of(
                new ConversationPromptContext.Message("assistant", "Bonjour."),
                new ConversationPromptContext.Message("user", "Qui est chef ?"),
                new ConversationPromptContext.Message("assistant", "Lova.")));
        assertEquals(2, historique.size());
        assertFalse(ObjectMappers.jsonMapper().writeValueAsString(historique.get(0)).contains("Bonjour."));
    }
}
