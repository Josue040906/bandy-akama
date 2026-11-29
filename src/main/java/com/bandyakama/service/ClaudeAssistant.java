package com.bandyakama.service;

import com.anthropic.client.AnthropicClient;
import com.anthropic.client.okhttp.AnthropicOkHttpClient;
import com.anthropic.core.JsonValue;
import com.anthropic.core.RequestOptions;
import com.anthropic.core.http.StreamResponse;
import com.anthropic.errors.AnthropicIoException;
import com.anthropic.errors.AnthropicServiceException;
import com.anthropic.errors.RateLimitException;
import com.anthropic.helpers.BetaMessageAccumulator;
import com.anthropic.models.beta.messages.BetaBase64ImageSource;
import com.anthropic.models.beta.messages.BetaBase64PdfSource;
import com.anthropic.models.beta.messages.BetaCacheControlEphemeral;
import com.anthropic.models.beta.messages.BetaContentBlock;
import com.anthropic.models.beta.messages.BetaContentBlockParam;
import com.anthropic.models.beta.messages.BetaMessage;
import com.anthropic.models.beta.messages.BetaMessageParam;
import com.anthropic.models.beta.messages.BetaOutputConfig;
import com.anthropic.models.beta.messages.BetaRawMessageStreamEvent;
import com.anthropic.models.beta.messages.BetaStopReason;
import com.anthropic.models.beta.messages.BetaTextBlockParam;
import com.anthropic.models.beta.messages.BetaTool;
import com.anthropic.models.beta.messages.BetaToolResultBlockParam;
import com.anthropic.models.beta.messages.BetaToolUnion;
import com.anthropic.models.beta.messages.BetaToolUseBlock;
import com.anthropic.models.beta.messages.MessageCreateParams;
import com.bandyakama.assistant.AssistantConfigurationRepository;
import com.bandyakama.assistant.AssistantConfigurationSnapshot;
import com.bandyakama.chat.ChatResponse;
import com.bandyakama.chat.UserAttachment;
import com.bandyakama.conversation.ConversationPromptContext;
import com.bandyakama.observability.PerformanceTelemetry;
import com.bandyakama.observability.RequestBudget;
import com.bandyakama.tool.ToolDefinition;
import com.bandyakama.tool.ToolParameter;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.stream.Collectors;

/**
 * Band'IAkam avec Claude (Anthropic) : même rôle que GeminiAssistant. Claude
 * comprend la demande et choisit les outils du catalogue ; le code les exécute
 * (AssistantTools) et l'API RH décide des droits.
 *
 * Choix techniques :
 * - API Messages en version beta, pour le repli automatique en cas de refus
 *   par les filtres de sécurité (fallbacks « default ») ;
 * - consigne et catalogue d'outils mis en cache (cache_control) : ils ne
 *   changent pas d'un appel à l'autre, ce qui raccourcit chaque tour ;
 * - les blocs de réflexion de Claude sont renvoyés tels quels entre deux
 *   appels d'outils (message de l'assistant repris en entier).
 */
@Service
@ConditionalOnProperty(name = "bandy.ai.provider", havingValue = "claude")
public class ClaudeAssistant implements AssistantModel {
    private static final String REFUS_FALLBACK_BETA = "server-side-fallback-2026-07-01";

    private final AnthropicClient client;
    private final String apiKey;
    private final String model;
    private final BetaOutputConfig.Effort effort;
    private final long maxOutputTokens;
    private final int maxToolRounds;
    private final int timeoutMillis;
    private final boolean refusalFallback;
    private final AssistantConfigurationRepository configurationRepository;
    private final AssistantTools assistantTools;
    private final PerformanceTelemetry performanceTelemetry;
    private final ObjectMapper objectMapper;

    @org.springframework.beans.factory.annotation.Autowired
    public ClaudeAssistant(
            @Value("${ANTHROPIC_API_KEY:}") String apiKey,
            @Value("${bandy.ai.claude.model:claude-opus-5-5}") String model,
            @Value("${bandy.ai.claude.effort:medium}") String effort,
            @Value("${bandy.ai.claude.max-output-tokens:8000}") long maxOutputTokens,
            @Value("${bandy.ai.claude.timeout-millis:30000}") int timeoutMillis,
            @Value("${bandy.ai.claude.refusal-fallback:true}") boolean refusalFallback,
            @Value("${bandy.ai.max-tool-rounds:4}") int maxToolRounds,
            @Value("${bandy.ai.retry-attempts:2}") int retryAttempts,
            AssistantConfigurationRepository configurationRepository,
            AssistantTools assistantTools,
            PerformanceTelemetry performanceTelemetry,
            ObjectMapper objectMapper
    ) {
        this(apiKey == null || apiKey.isBlank()
                        ? null
                        : AnthropicOkHttpClient.builder()
                                .apiKey(apiKey.trim())
                                .maxRetries(retryAttempts)
                                .timeout(Duration.ofMillis(timeoutMillis))
                                .build(),
                apiKey, model, effort, maxOutputTokens, timeoutMillis, refusalFallback, maxToolRounds,
                configurationRepository, assistantTools, performanceTelemetry, objectMapper);
    }

    /** Le client est fourni : utilisé par les tests, avec un client simulé. */
    ClaudeAssistant(
            AnthropicClient client,
            String apiKey,
            String model,
            String effort,
            long maxOutputTokens,
            int timeoutMillis,
            boolean refusalFallback,
            int maxToolRounds,
            AssistantConfigurationRepository configurationRepository,
            AssistantTools assistantTools,
            PerformanceTelemetry performanceTelemetry,
            ObjectMapper objectMapper
    ) {
        if (maxToolRounds < 1 || maxToolRounds > 5) {
            throw new IllegalArgumentException("Le nombre de tours d’outils doit être compris entre 1 et 5.");
        }
        if (maxOutputTokens < 1) {
            throw new IllegalArgumentException("Le nombre maximal de jetons de sortie doit être positif.");
        }
        this.apiKey = apiKey == null ? "" : apiKey.trim();
        this.client = client;
        this.model = model;
        this.effort = BetaOutputConfig.Effort.of(effort.trim().toLowerCase(java.util.Locale.ROOT));
        this.maxOutputTokens = maxOutputTokens;
        this.maxToolRounds = maxToolRounds;
        this.timeoutMillis = timeoutMillis;
        // Haiku n'a pas de repli côté serveur en cas de refus : le paramètre y serait rejeté.
        this.refusalFallback = refusalFallback && !model.startsWith("claude-haiku");
        this.configurationRepository = configurationRepository;
        this.assistantTools = assistantTools;
        this.performanceTelemetry = performanceTelemetry;
        this.objectMapper = objectMapper;
    }

    @Override
    public ChatResponse respond(
            String message,
            String authorization,
            String conversationContext,
            UUID requestId,
            Consumer<String> tokenConsumer,
            UserAttachment attachment
    ) {
        long startedAt = System.nanoTime();
        Metrics metrics = new Metrics();
        boolean succeeded = false;
        try {
            ChatResponse response = respondInternal(message, authorization, conversationContext,
                    requestId, tokenConsumer, attachment, metrics);
            succeeded = true;
            return response;
        } finally {
            performanceTelemetry.assistantTurn(
                    requestId, startedAt, metrics.modelCalls, metrics.toolCalls, metrics.toolCacheHits,
                    metrics.toolRounds, timeoutMillis, 0, maxToolRounds,
                    RequestBudget.current().map(RequestBudget::budgetMillis).orElse(0),
                    metrics.inputTokens, metrics.outputTokens, 0, succeeded);
        }
    }

    private ChatResponse respondInternal(
            String message,
            String authorization,
            String conversationContext,
            UUID requestId,
            Consumer<String> tokenConsumer,
            UserAttachment attachment,
            Metrics metrics
    ) {
        AssistantConfigurationSnapshot configuration = configurationRepository.get();
        if (client == null) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "Configurez ANTHROPIC_API_KEY pour activer l’assistant.");
        }
        String systemInstruction = AssistantPromptBuilder.buildSystemInstruction(configuration.profile());
        // Le catalogue décide seul : tout outil activé est proposé à Claude.
        List<ToolDefinition> registeredTools = configuration.enabledTools();
        Map<String, ToolDefinition> enabledTools = new HashMap<>();
        registeredTools.forEach(tool -> enabledTools.put(tool.getName(), tool));
        List<BetaToolUnion> tools = registeredTools.stream().map(ClaudeAssistant::toClaudeTool).toList();

        ConversationPromptContext.Parsed promptContext =
                ConversationPromptContext.parse(conversationContext, objectMapper);
        List<BetaMessageParam> messages = new ArrayList<>(toClaudeHistory(promptContext.history()));
        messages.add(userMessage(AssistantTools.prompt(promptContext.context(), message), attachment));
        performanceTelemetry.contextSize(requestId, conversationContext.length(), systemInstruction.length(),
                message.length(), registeredTools.size(),
                registeredTools.stream().mapToInt(t -> t.getDescription().length() + t.getWhenToUse().length()).sum());
        performanceTelemetry.modelConfiguration(requestId, model, "claude", effort.toString(), (int) maxOutputTokens);

        AssistantTools.TurnOutcome outcome = new AssistantTools.TurnOutcome();
        ToolInvocationCache invocationCache = new ToolInvocationCache(objectMapper);
        BetaMessage response = call(requestId, metrics, systemInstruction, tools, messages, tokenConsumer);

        for (int round = 0; round < maxToolRounds; round++) {
            List<BetaToolUseBlock> calls = toolUses(response);
            if (calls.isEmpty()) {
                return outcome.response(answer(response));
            }
            metrics.toolRounds++;
            metrics.toolCalls += calls.size();
            // Le message de l'assistant est repris en entier : ses blocs de réflexion
            // doivent accompagner les résultats d'outils de ce tour.
            messages.add(response.toParam());
            List<BetaContentBlockParam> results = new ArrayList<>();
            for (BetaToolUseBlock call : calls) {
                Map<String, Object> arguments = arguments(call);
                AssistantTools.Execution execution = assistantTools.execute(call.name(), arguments, authorization,
                        requestId, enabledTools, invocationCache, () -> metrics.toolCacheHits++);
                outcome.record(call.name(), arguments, execution);
                results.add(BetaContentBlockParam.ofToolResult(BetaToolResultBlockParam.builder()
                        .toolUseId(call.id())
                        .content(json(execution.result()))
                        .isError(execution.refused())
                        .build()));
            }
            // Tous les résultats d'un tour dans un seul message : Claude garde ses appels en parallèle.
            messages.add(BetaMessageParam.ofUserOfContentBlockParams(results));
            response = call(requestId, metrics, systemInstruction, tools, messages, tokenConsumer);
        }

        if (toolUses(response).isEmpty()) {
            return outcome.response(answer(response));
        }
        // Limite de tours atteinte : une dernière réponse sans outil, à partir des résultats obtenus.
        List<BetaMessageParam> finalMessages = new ArrayList<>(toClaudeHistory(promptContext.history()));
        finalMessages.add(userMessage(
                assistantTools.finalPrompt(message, promptContext.context(), outcome.observed), attachment));
        BetaMessage finalResponse = call(requestId, metrics,
                systemInstruction + AssistantTools.FINAL_SYSTEM_SUFFIX, List.of(), finalMessages, tokenConsumer);
        String finalMessage = answer(finalResponse);
        return outcome.response(finalMessage.isBlank() ? AssistantTools.NO_RELIABLE_ANSWER : finalMessage);
    }

    /** Un appel au modèle, en flux si l'interface affiche le texte au fil de l'eau. */
    private BetaMessage call(
            UUID requestId,
            Metrics metrics,
            String systemInstruction,
            List<BetaToolUnion> tools,
            List<BetaMessageParam> messages,
            Consumer<String> tokenConsumer
    ) {
        MessageCreateParams.Builder builder = MessageCreateParams.builder()
                .model(model)
                .maxTokens(maxOutputTokens)
                // La consigne et le catalogue ne changent pas : ils sont servis depuis le cache.
                .cacheControl(BetaCacheControlEphemeral.builder().build())
                .systemOfBetaTextBlockParams(List.of(BetaTextBlockParam.builder().text(systemInstruction).build()))
                .outputConfig(BetaOutputConfig.builder().effort(effort).build())
                .messages(messages);
        if (!tools.isEmpty()) {
            builder.tools(tools);
        }
        if (refusalFallback) {
            // Un refus des filtres de sécurité repasse automatiquement sur un autre modèle.
            builder.addBeta(REFUS_FALLBACK_BETA).fallbacksDefault();
        }
        MessageCreateParams params = builder.build();
        RequestOptions options = RequestOptions.builder().timeout(Duration.ofMillis(Math.min(
                timeoutMillis,
                RequestBudget.current().map(RequestBudget::remainingMillis).orElse(timeoutMillis)))).build();

        int callNumber = ++metrics.modelCalls;
        long startedAt = System.nanoTime();
        boolean succeeded = false;
        Integer providerStatus = null;
        try {
            BetaMessage response;
            if (tokenConsumer == null) {
                response = client.beta().messages().create(params, options);
            } else {
                BetaMessageAccumulator accumulator = BetaMessageAccumulator.create();
                try (StreamResponse<BetaRawMessageStreamEvent> stream =
                             client.beta().messages().createStreaming(params, options)) {
                    stream.stream().forEach(event -> {
                        accumulator.accumulate(event);
                        event.contentBlockDelta()
                                .flatMap(delta -> delta.delta().text())
                                .ifPresent(text -> tokenConsumer.accept(text.text()));
                    });
                }
                response = accumulator.message();
            }
            int input = (int) response.usage().inputTokens();
            int output = (int) response.usage().outputTokens();
            int cached = response.usage().cacheReadInputTokens().map(Long::intValue).orElse(0);
            metrics.inputTokens += input;
            metrics.outputTokens += output;
            performanceTelemetry.modelUsage(requestId, callNumber, input, output, 0, cached);
            succeeded = true;
            return response;
        } catch (RuntimeException failure) {
            providerStatus = failure instanceof AnthropicServiceException service ? service.statusCode() : null;
            performanceTelemetry.modelCallFailure(requestId, callNumber, model, "claude", providerStatus, failure, apiKey);
            ResponseStatusException mapped = mapProviderFailure(failure);
            if (mapped != null) {
                throw mapped;
            }
            throw failure;
        } finally {
            performanceTelemetry.modelCall(requestId, callNumber, model, "claude", providerStatus, startedAt, succeeded);
        }
    }

    /** Les erreurs de Claude, traduites en statuts HTTP clairs pour l'interface. */
    static ResponseStatusException mapProviderFailure(Throwable failure) {
        if (failure instanceof RateLimitException) {
            return new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS,
                    "Claude a refusé la requête : limite de débit atteinte. Réessayez dans un instant.");
        }
        if (failure instanceof AnthropicServiceException service) {
            int status = service.statusCode();
            if (status == 529 || status == 503) {
                return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                        "Claude est temporairement surchargé. Réessayez plus tard.");
            }
            if (status == 401 || status == 403) {
                return new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                        "La clé ANTHROPIC_API_KEY est refusée. Vérifiez-la dans la console Anthropic.");
            }
            return new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                    "Claude a rejeté la requête (HTTP " + status + "). Vérifiez la configuration du modèle.");
        }
        if (failure instanceof AnthropicIoException) {
            return new ResponseStatusException(HttpStatus.GATEWAY_TIMEOUT,
                    "Claude n’a pas répondu avant l’expiration du délai.");
        }
        return null;
    }

    /** Le texte de la réponse ; un refus des filtres de sécurité est dit simplement. */
    static String answer(BetaMessage response) {
        if (response.stopReason().map(BetaStopReason.REFUSAL::equals).orElse(false)) {
            return "Je ne peux pas répondre à cette demande. Pouvez-vous la reformuler ?";
        }
        return response.content().stream()
                .flatMap(block -> block.text().stream())
                .map(text -> text.text())
                .collect(Collectors.joining()).trim();
    }

    private static List<BetaToolUseBlock> toolUses(BetaMessage response) {
        return response.content().stream().flatMap(block -> block.toolUse().stream()).toList();
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> arguments(BetaToolUseBlock call) {
        // Claude envoie des arguments complets : le code ne les recombine pas.
        Map<String, Object> arguments = call._input().convert(Map.class);
        return arguments == null ? Map.of() : new LinkedHashMap<>(arguments);
    }

    private String json(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JsonProcessingException exception) {
            return String.valueOf(value);
        }
    }

    /** L'historique enregistré : les messages de l'utilisateur et de l'assistant, en texte. */
    static List<BetaMessageParam> toClaudeHistory(List<ConversationPromptContext.Message> history) {
        List<BetaMessageParam> messages = new ArrayList<>();
        for (ConversationPromptContext.Message message : history) {
            boolean assistant = "assistant".equals(message.role());
            // Claude attend une conversation qui commence par l'utilisateur.
            if (assistant && messages.isEmpty()) {
                continue;
            }
            messages.add(assistant
                    ? BetaMessageParam.ofAssistant(message.content())
                    : BetaMessageParam.ofUser(message.content()));
        }
        return messages;
    }

    /** La demande, avec sa pièce jointe (photo ou PDF) placée avant le texte. */
    static BetaMessageParam userMessage(String text, UserAttachment attachment) {
        if (attachment == null) {
            return BetaMessageParam.ofUser(text);
        }
        String data = Base64.getEncoder().encodeToString(attachment.data());
        BetaContentBlockParam piece = "application/pdf".equals(attachment.mimeType())
                ? BetaContentBlockParam.ofDocument(BetaBase64PdfSource.builder().data(data).build())
                : BetaContentBlockParam.ofImage(BetaBase64ImageSource.builder()
                        .mediaType(BetaBase64ImageSource.MediaType.of(attachment.mimeType()))
                        .data(data)
                        .build());
        return BetaMessageParam.ofUserOfContentBlockParams(List.of(piece, BetaContentBlockParam.ofText(text)));
    }

    /** Un outil du catalogue, décrit à Claude avec son schéma d'arguments. */
    static BetaToolUnion toClaudeTool(ToolDefinition definition) {
        BetaTool.InputSchema.Properties.Builder properties = BetaTool.InputSchema.Properties.builder();
        List<String> required = new ArrayList<>();
        for (ToolParameter parameter : definition.getParameters()) {
            Map<String, Object> schema = new LinkedHashMap<>();
            schema.put("type", jsonType(parameter.getType()));
            if (parameter.getDescription() != null && !parameter.getDescription().isBlank()) {
                schema.put("description", parameter.getDescription());
            }
            properties.putAdditionalProperty(parameter.getName(), JsonValue.from(schema));
            if (parameter.isRequired()) {
                required.add(parameter.getName());
            }
        }
        BetaTool.InputSchema.Builder schema = BetaTool.InputSchema.builder().properties(properties.build());
        if (!required.isEmpty()) {
            schema.required(required);
        }
        return BetaToolUnion.ofBetaTool(BetaTool.builder()
                .name(definition.getName())
                .description(definition.getDescription() + "\nQuand l’utiliser : " + definition.getWhenToUse())
                .inputSchema(schema.build())
                .build());
    }

    private static String jsonType(String type) {
        return switch (type.toLowerCase(java.util.Locale.ROOT)) {
            case "string", "integer", "number", "boolean" -> type.toLowerCase(java.util.Locale.ROOT);
            default -> throw new IllegalArgumentException("Type d’argument non pris en charge : " + type);
        };
    }

    private static final class Metrics {
        private int modelCalls;
        private int toolCalls;
        private int toolCacheHits;
        private int toolRounds;
        private int inputTokens;
        private int outputTokens;
    }
}
