package com.bandyakama.service;

import com.bandyakama.chat.ChatResponse;
import com.bandyakama.chat.UserAttachment;
import com.bandyakama.conversation.ConversationPromptContext;
import com.bandyakama.assistant.AssistantConfigurationRepository;
import com.bandyakama.assistant.AssistantProfile;
import com.bandyakama.assistant.AssistantConfigurationSnapshot;
import com.bandyakama.executor.ToolExecutor;
import com.bandyakama.gemini.GeminiClientFactory;
import com.bandyakama.observability.PerformanceTelemetry;
import com.bandyakama.observability.RequestBudget;
import com.bandyakama.tool.ToolDefinition;
import com.bandyakama.tool.ToolParameter;
import com.google.genai.Chat;
import com.google.genai.Client;
import com.google.genai.ResponseStream;
import com.google.genai.errors.ApiException;
import com.google.genai.errors.GenAiIOException;
import com.google.genai.types.Content;
import com.google.genai.types.FunctionCall;
import com.google.genai.types.FunctionDeclaration;
import com.google.genai.types.FunctionResponse;
import com.google.genai.types.GenerateContentConfig;
import com.google.genai.types.GenerateContentResponse;
import com.google.genai.types.HttpOptions;
import com.google.genai.types.HttpRetryOptions;
import com.google.genai.types.Part;
import com.google.genai.types.Schema;
import com.google.genai.types.Tool;
import com.google.genai.types.ThinkingConfig;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;

@Service
public class GeminiAssistant {
    private final Client client;
    private final String apiKey;
    private final String model;
    private final AssistantConfigurationRepository configurationRepository;
    private final ToolExecutor toolExecutor;
    private final PerformanceTelemetry performanceTelemetry;
    private final ObjectMapper objectMapper;
    private final int geminiTimeoutMillis;
    private final int geminiRetryAttempts;
    private final HttpRetryOptions retryOptions;
    private final int maxToolRounds;
    private final String serviceTier;
    private final String thinkingLevel;
    private final int maxOutputTokens;
    private final AssistantTools assistantTools;

    @Autowired
    public GeminiAssistant(
            @Value("${GEMINI_API_KEY:}") String apiKey,
            @Value("${bandy.ai.model:gemini-3.5-flash-lite}") String model,
            @Value("${bandy.ai.max-tool-rounds:4}") int maxToolRounds,
            @Value("${bandy.ai.service-tier:standard}") String serviceTier,
            @Value("${bandy.ai.thinking-level:low}") String thinkingLevel,
            @Value("${bandy.ai.max-output-tokens:1024}") int maxOutputTokens,
            GeminiClientFactory geminiClientFactory,
            AssistantConfigurationRepository configurationRepository,
            ToolExecutor toolExecutor,
            PerformanceTelemetry performanceTelemetry,
            ObjectMapper objectMapper,
            AssistantTools assistantTools
    ) {
        this.apiKey = apiKey;
        this.client = apiKey.isBlank()
                ? null
                : geminiClientFactory.create(apiKey);
        this.geminiTimeoutMillis = geminiClientFactory.timeoutMillis();
        this.geminiRetryAttempts = geminiClientFactory.retryAttempts();
        this.retryOptions = geminiClientFactory.retryOptions();
        if (maxToolRounds < 1 || maxToolRounds > 5) {
            throw new IllegalArgumentException(
                    "Le nombre de tours d’outils doit être compris entre 1 et 5."
            );
        }
        this.maxToolRounds = maxToolRounds;
        this.model = model;
        this.configurationRepository = configurationRepository;
        this.toolExecutor = toolExecutor;
        this.performanceTelemetry = performanceTelemetry;
        this.objectMapper = objectMapper;
        this.assistantTools = assistantTools;
        this.serviceTier = normalizeServiceTier(serviceTier);
        this.thinkingLevel = normalizeThinkingLevel(thinkingLevel);
        if (maxOutputTokens < 1) {
            throw new IllegalArgumentException(
                    "Le nombre maximal de jetons de sortie doit être positif."
            );
        }
        this.maxOutputTokens = maxOutputTokens;
    }

    /**
     * Un tour de conversation. tokenConsumer reçoit le texte au fil de l'eau
     * en streaming ; il est null pour une réponse en une fois. attachment
     * (facultatif) est une photo ou un PDF que le modèle lit avec le message.
     */
    public ChatResponse respond(
            String message,
            String authorization,
            String conversationContext,
            UUID requestId,
            Consumer<String> tokenConsumer,
            UserAttachment attachment,
            String userRole
    ) {
        long startedAt = System.nanoTime();
        TurnMetrics metrics = new TurnMetrics();
        boolean succeeded = false;
        try {
            ChatResponse response = respondInternal(
                    message,
                    authorization,
                    conversationContext,
                    requestId,
                    metrics,
                    tokenConsumer,
                    attachment,
                    userRole
            );
            succeeded = true;
            return response;
        } finally {
            performanceTelemetry.assistantTurn(
                    requestId,
                    startedAt,
                    metrics.modelCalls,
                    metrics.toolCalls,
                    metrics.toolCacheHits,
                    metrics.toolRounds,
                    geminiTimeoutMillis,
                    geminiRetryAttempts,
                    maxToolRounds,
                    RequestBudget.current()
                            .map(RequestBudget::budgetMillis)
                            .orElse(0),
                    metrics.inputTokens,
                    metrics.outputTokens,
                    metrics.thinkingTokens,
                    succeeded
            );
        }
    }

    private ChatResponse respondInternal(
            String message,
            String authorization,
            String conversationContext,
            UUID requestId,
            TurnMetrics metrics,
            Consumer<String> tokenConsumer,
            UserAttachment attachment,
            String userRole
    ) {
        long preparationStartedAt = System.nanoTime();
        long configurationLoadStartedAt = System.nanoTime();
        AssistantConfigurationSnapshot configuration;
        boolean configurationLoaded = false;
        try {
            configuration = configurationRepository.get();
            configurationLoaded = true;
        } finally {
            performanceTelemetry.stage(
                    requestId,
                    "assistant_configuration_load",
                    configurationLoadStartedAt,
                    configurationLoaded
            );
        }

        if (apiKey.isBlank()) {
            throw new ResponseStatusException(
                    HttpStatus.SERVICE_UNAVAILABLE,
                    "Configurez GEMINI_API_KEY pour activer l’assistant."
            );
        }

        AssistantProfile profile = configuration.profile();
        String systemInstruction = AssistantPromptBuilder.buildSystemInstruction(
                profile
        );
        // Le catalogue décide seul : tout outil activé et permis au rôle de
        // l'utilisateur est proposé à Gemini ; les autres ne s'exécutent pas.
        List<ToolDefinition> registeredTools = toolsForRole(configuration.enabledTools(), userRole);
        Map<String, ToolDefinition> enabledTools = new HashMap<>();
        registeredTools.forEach(tool -> enabledTools.put(
                tool.getName(),
                tool
        ));
        GenerateContentConfig config = generationConfig(
                systemInstruction,
                toGeminiTool(registeredTools),
                serviceTier,
                thinkingLevel,
                maxOutputTokens
        );
        Chat chat = client.chats.create(model, config);
        ConversationPromptContext.Parsed promptContext =
                ConversationPromptContext.parse(
                        conversationContext,
                        objectMapper
                );
        String prompt = AssistantTools.prompt(promptContext.context(), message);
        List<Content> initialMessages = new ArrayList<>(
                toGeminiHistory(promptContext.history())
        );
        initialMessages.add(Content.builder()
                .role("user")
                .parts(attachment == null
                        ? List.of(Part.fromText(prompt))
                        // La pièce jointe accompagne la demande actuelle, pour ce tour seulement.
                        : List.of(Part.fromText(prompt), Part.fromBytes(attachment.data(), attachment.mimeType())))
                .build());
        performanceTelemetry.contextSize(
                requestId,
                conversationContext.length(),
                systemInstruction.length(),
                message.length(),
                registeredTools.size(),
                registeredTools.stream()
                        .mapToInt(tool -> tool.getDescription().length()
                                + tool.getWhenToUse().length())
                        .sum()
        );
        performanceTelemetry.modelConfiguration(
                requestId,
                model,
                serviceTier,
                thinkingLevel,
                maxOutputTokens
        );
        performanceTelemetry.stage(
                requestId,
                "assistant_preparation",
                preparationStartedAt,
                true
        );
        List<Content> routedMessages = List.copyOf(initialMessages);
        GenerateContentResponse response = tokenConsumer == null
                ? callModel(
                        requestId,
                        metrics,
                        config,
                        requestConfig -> chat.sendMessage(
                                routedMessages,
                                requestConfig
                        )
                )
                : callModelStreaming(
                        requestId,
                        metrics,
                        config,
                        requestConfig -> chat.sendMessageStream(
                                routedMessages,
                                requestConfig
                        ),
                        tokenConsumer
                );
        AssistantTools.TurnOutcome outcome = new AssistantTools.TurnOutcome();
        ToolInvocationCache toolInvocationCache =
                new ToolInvocationCache(objectMapper);

        for (int round = 0; round < maxToolRounds; round++) {
            List<FunctionCall> calls = response.parts().stream()
                    .map(Part::functionCall)
                    .flatMap(Optional::stream)
                    .toList();
            if (calls.isEmpty()) {
                if (hasText(response)) {
                    return outcome.response(response.text());
                }
                // Gemini s'est arrêté sans texte : la réponse finale, sans
                // outil, est demandée plutôt que de renvoyer une bulle vide.
                break;
            }

            metrics.toolRounds++;
            metrics.toolCalls += calls.size();
            List<Part> resultParts = new ArrayList<>();
            for (FunctionCall call : calls) {
                String name = call.name().orElse("");
                // Gemini envoie des arguments complets : le code ne les
                // recombine pas et ne les valide pas à la place de l'API.
                Map<String, Object> effectiveArguments = call.args().orElse(Map.of());
                AssistantTools.Execution execution = assistantTools.execute(
                        name,
                        effectiveArguments,
                        authorization,
                        requestId,
                        enabledTools,
                        toolInvocationCache,
                        () -> metrics.toolCacheHits++
                );
                outcome.record(name, effectiveArguments, execution);

                FunctionResponse.Builder resultBuilder =
                        FunctionResponse.builder()
                                .name(name)
                                .response(execution.forModel());
                call.id().ifPresent(resultBuilder::id);
                resultParts.add(Part.builder()
                        .functionResponse(resultBuilder.build())
                        .build());
            }
            Content toolResponses = Content.fromParts(
                    resultParts.toArray(Part[]::new)
            );
            response = tokenConsumer == null
                    ? callModel(
                            requestId,
                            metrics,
                            config,
                            requestConfig -> chat.sendMessage(
                                    toolResponses,
                                    requestConfig
                            )
                    )
                    : callModelStreaming(
                            requestId,
                            metrics,
                            config,
                            requestConfig -> chat.sendMessageStream(
                                    toolResponses,
                                    requestConfig
                            ),
                            tokenConsumer
                    );
        }

        boolean hasMoreCalls = response.parts().stream()
                .map(Part::functionCall)
                .flatMap(Optional::stream)
                .findAny()
                .isPresent();
        if (!hasMoreCalls && hasText(response)) {
            return outcome.response(response.text());
        }

        GenerateContentConfig finalConfig =
                finalResponseConfig(systemInstruction);
        Chat finalChat = client.chats.create(model, finalConfig);
        String finalPrompt = assistantTools.finalPrompt(message, promptContext.context(), outcome.observed);
        List<Content> finalMessages = new ArrayList<>(
                toGeminiHistory(promptContext.history())
        );
        finalMessages.add(Content.builder()
                .role("user")
                .parts(attachment == null
                        ? List.of(Part.fromText(finalPrompt))
                        // La pièce reste visible pour cette dernière réponse aussi.
                        : List.of(Part.fromText(finalPrompt),
                                Part.fromBytes(attachment.data(), attachment.mimeType())))
                .build());
        GenerateContentResponse finalResponse = tokenConsumer == null
                ? callModel(
                        requestId,
                        metrics,
                        finalConfig,
                        requestConfig -> finalChat.sendMessage(
                                finalMessages,
                                requestConfig
                        )
                )
                : callModelStreaming(
                        requestId,
                        metrics,
                        finalConfig,
                        requestConfig -> finalChat.sendMessageStream(
                                finalMessages,
                                requestConfig
                        ),
                        tokenConsumer
                );
        String finalMessage = finalResponse.text();
        if (finalMessage == null || finalMessage.isBlank()) {
            finalMessage = AssistantTools.NO_RELIABLE_ANSWER;
        }
        return outcome.response(finalMessage);
    }

    static boolean hasText(GenerateContentResponse response) {
        String text = response.text();
        return text != null && !text.isBlank();
    }

    static List<Content> toGeminiHistory(
            List<ConversationPromptContext.Message> history
    ) {
        return history.stream()
                .map(message -> Content.builder()
                        .role("assistant".equals(message.role())
                                ? "model"
                                : "user")
                        .parts(List.of(Part.fromText(message.content())))
                        .build())
                .toList();
    }

    static GenerateContentConfig finalResponseConfig(
            String systemInstruction
    ) {
        return GenerateContentConfig.builder()
                .systemInstruction(Content.fromParts(
                        Part.fromText(systemInstruction
                                + "\n\nTu dois maintenant répondre sans appeler "
                                + "aucun outil. Appuie-toi uniquement sur les "
                                + "résultats métier fournis avec la demande. Ne "
                                + "prétends pas qu’une recherche non exécutée a "
                                + "abouti. Si les résultats sont insuffisants, "
                                + "dis-le clairement et demande une précision.")
                ))
                .build();
    }

    /**
     * Gemini renvoie parfois une réponse sans contenu (appel de fonction mal
     * formé, génération interrompue) : le SDK échoue alors en lisant le
     * candidat, avant d’enregistrer quoi que ce soit dans l’historique de la
     * conversation. L’appel est donc rejoué une fois tel quel ; s’il reste
     * vide, l’utilisateur reçoit une erreur explicite plutôt qu’une erreur
     * interne.
     */
    private GenerateContentResponse callModel(
            UUID requestId,
            TurnMetrics metrics,
            GenerateContentConfig baseConfig,
            java.util.function.Function<
                    GenerateContentConfig,
                    GenerateContentResponse
                    > request
    ) {
        return retryingEmptyResponse(
                () -> callModelOnce(requestId, metrics, baseConfig, request)
        );
    }

    static <T> T retryingEmptyResponse(java.util.function.Supplier<T> call) {
        for (int attempt = 1; ; attempt++) {
            try {
                return call.get();
            } catch (java.util.NoSuchElementException emptyResponse) {
                if (attempt >= EMPTY_RESPONSE_ATTEMPTS) {
                    throw new ResponseStatusException(
                            HttpStatus.BAD_GATEWAY,
                            "Gemini a renvoyé une réponse vide. "
                                    + "Reformulez ou réessayez la demande."
                    );
                }
            }
        }
    }

    static final int EMPTY_RESPONSE_ATTEMPTS = 2;

    private GenerateContentResponse callModelOnce(
            UUID requestId,
            TurnMetrics metrics,
            GenerateContentConfig baseConfig,
            java.util.function.Function<
                    GenerateContentConfig,
                    GenerateContentResponse
                    > request
    ) {
        int callNumber = ++metrics.modelCalls;
        long startedAt = System.nanoTime();
        boolean succeeded = false;
        Integer providerStatus = null;
        try {
            GenerateContentResponse response = request.apply(
                    requestConfig(baseConfig)
            );
            response.usageMetadata().ifPresent(usage -> {
                int inputTokens = usage.promptTokenCount().orElse(0);
                int outputTokens = usage.candidatesTokenCount().orElse(0);
                int thinkingTokens = usage.thoughtsTokenCount().orElse(0);
                int cachedInputTokens = usage.cachedContentTokenCount()
                        .orElse(0);
                metrics.inputTokens += inputTokens;
                metrics.outputTokens += outputTokens;
                metrics.thinkingTokens += thinkingTokens;
                performanceTelemetry.modelUsage(
                        requestId,
                        callNumber,
                        inputTokens,
                        outputTokens,
                        thinkingTokens,
                        cachedInputTokens
                );
            });
            succeeded = true;
            return response;
        } catch (RuntimeException failure) {
            providerStatus = providerStatus(failure);
            performanceTelemetry.modelCallFailure(
                    requestId,
                    callNumber,
                    model,
                    serviceTier,
                    providerStatus,
                    failure,
                    apiKey
            );
            ResponseStatusException mappedFailure =
                    mapProviderFailure(failure);
            if (mappedFailure != null) {
                throw mappedFailure;
            }
            throw failure;
        } finally {
            Integer statusForLog = providerStatus;
            performanceTelemetry.modelCall(
                    requestId,
                    callNumber,
                    model,
                    serviceTier,
                    statusForLog,
                    startedAt,
                    succeeded
            );
        }
    }

    private GenerateContentResponse callModelStreaming(
            UUID requestId,
            TurnMetrics metrics,
            GenerateContentConfig baseConfig,
            java.util.function.Function<
                    GenerateContentConfig,
                    ResponseStream<GenerateContentResponse>
                    > request,
            Consumer<String> tokenConsumer
    ) {
        int callNumber = ++metrics.modelCalls;
        long startedAt = System.nanoTime();
        boolean succeeded = false;
        Integer providerStatus = null;
        try (ResponseStream<GenerateContentResponse> stream =
                     request.apply(requestConfig(baseConfig))) {
            List<Part> parts = new ArrayList<>();
            GenerateContentResponse lastResponse = null;
            for (GenerateContentResponse chunk : stream) {
                lastResponse = chunk;
                for (Part part : chunk.parts()) {
                    parts.add(part);
                    part.text().ifPresent(tokenConsumer);
                }
                chunk.usageMetadata().ifPresent(usage -> {
                    int inputTokens = usage.promptTokenCount().orElse(0);
                    int outputTokens = usage.candidatesTokenCount().orElse(0);
                    int thinkingTokens = usage.thoughtsTokenCount().orElse(0);
                    int cachedInputTokens = usage.cachedContentTokenCount()
                            .orElse(0);
                    metrics.inputTokens += inputTokens;
                    metrics.outputTokens += outputTokens;
                    metrics.thinkingTokens += thinkingTokens;
                    performanceTelemetry.modelUsage(
                            requestId,
                            callNumber,
                            inputTokens,
                            outputTokens,
                            thinkingTokens,
                            cachedInputTokens
                    );
                });
            }
            if (lastResponse == null || lastResponse.candidates().isEmpty()) {
                throw new IllegalStateException(
                        "Gemini n’a renvoyé aucun contenu dans le flux."
                );
            }
            var lastCandidate = lastResponse.candidates().orElseThrow().get(0);
            var content = Content.builder()
                    .role("model")
                    .parts(parts)
                    .build();
            var candidate = lastCandidate.toBuilder()
                    .content(content)
                    .build();
            succeeded = true;
            return lastResponse.toBuilder()
                    .candidates(List.of(candidate))
                    .build();
        } catch (RuntimeException failure) {
            providerStatus = providerStatus(failure);
            performanceTelemetry.modelCallFailure(
                    requestId,
                    callNumber,
                    model,
                    serviceTier,
                    providerStatus,
                    failure,
                    apiKey
            );
            ResponseStatusException mappedFailure =
                    mapProviderFailure(failure);
            if (mappedFailure != null) {
                throw mappedFailure;
            }
            throw failure;
        } finally {
            performanceTelemetry.modelCall(
                    requestId,
                    callNumber,
                    model,
                    serviceTier,
                    providerStatus,
                    startedAt,
                    succeeded
            );
        }
    }

    private static Integer providerStatus(Throwable failure) {
        return failure instanceof ApiException apiException
                ? apiException.code()
                : null;
    }

    static ResponseStatusException mapProviderFailure(Throwable failure) {
        Integer status = providerStatus(failure);
        if (status != null) {
            if (status == 429) {
                return new ResponseStatusException(
                        HttpStatus.TOO_MANY_REQUESTS,
                        "Gemini a refusé la requête : quota ou limite de débit "
                                + "atteint. Vérifiez les quotas du projet Google "
                                + "et réessayez plus tard."
                );
            }
            if (status == 503) {
                return new ResponseStatusException(
                        HttpStatus.SERVICE_UNAVAILABLE,
                        "Gemini est temporairement indisponible ou surchargé. "
                                + "Réessayez plus tard."
                );
            }
            if (status == 504) {
                return new ResponseStatusException(
                        HttpStatus.GATEWAY_TIMEOUT,
                        "Gemini a dépassé le délai de réponse autorisé."
                );
            }
            return new ResponseStatusException(
                    HttpStatus.BAD_GATEWAY,
                    "Gemini a rejeté la requête (HTTP " + status
                            + "). Vérifiez la configuration du modèle et de l’API."
            );
        }
        if (failure instanceof GenAiIOException
                && hasTimeoutCause(failure)) {
            return new ResponseStatusException(
                    HttpStatus.GATEWAY_TIMEOUT,
                    "Gemini n’a pas répondu avant l’expiration du délai."
            );
        }
        return null;
    }

    private static boolean hasTimeoutCause(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof java.net.SocketTimeoutException
                    || cause instanceof java.io.InterruptedIOException) {
                return true;
            }
        }
        return false;
    }

    private GenerateContentConfig requestConfig(
            GenerateContentConfig baseConfig
    ) {
        Optional<RequestBudget> activeBudget = RequestBudget.current();
        if (activeBudget.isEmpty()) {
            return baseConfig;
        }
        int remainingMillis = Math.min(
                geminiTimeoutMillis,
                activeBudget.get().remainingMillis()
        );
        HttpOptions requestOptions = baseConfig.httpOptions()
                .orElseGet(() -> HttpOptions.builder().build())
                .toBuilder()
                .timeout(remainingMillis)
                .retryOptions(retryOptions)
                .build();
        return baseConfig.toBuilder()
                .httpOptions(requestOptions)
                .build();
    }


    static GenerateContentConfig generationConfig(
            String systemInstruction,
            Tool tool,
            String serviceTier,
            String thinkingLevel,
            int maxOutputTokens
    ) {
        return GenerateContentConfig.builder()
                .systemInstruction(Content.fromParts(
                        Part.fromText(systemInstruction)
                ))
                .tools(List.of(tool))
                .serviceTier(serviceTier)
                .thinkingConfig(ThinkingConfig.builder()
                        .thinkingLevel(thinkingLevel)
                        .build())
                .maxOutputTokens(maxOutputTokens)
                .candidateCount(1)
                .build();
    }

    private static String normalizeServiceTier(String serviceTier) {
        String normalized = serviceTier == null
                ? ""
                : serviceTier.trim().toLowerCase(Locale.ROOT);
        if (!normalized.equals("standard")
                && !normalized.equals("priority")) {
            throw new IllegalArgumentException(
                    "Le niveau de service Gemini doit être standard ou priority."
            );
        }
        return normalized;
    }

    private static String normalizeThinkingLevel(String thinkingLevel) {
        String normalized = thinkingLevel == null
                ? ""
                : thinkingLevel.trim().toLowerCase(Locale.ROOT);
        if (!normalized.equals("low")
                && !normalized.equals("medium")
                && !normalized.equals("high")) {
            throw new IllegalArgumentException(
                    "Le niveau de réflexion Gemini doit être low, medium ou high."
            );
        }
        return normalized;
    }

    /** Conservé pour les appels existants : la règle vit dans AssistantTools. */
    public static Map<String, Object> apiRefusal(int status, String body, ObjectMapper objectMapper) {
        return AssistantTools.apiRefusal(status, body, objectMapper);
    }

    /** Les outils proposés à ce rôle (tous si le rôle est inconnu). */
    static List<ToolDefinition> toolsForRole(List<ToolDefinition> tools, String role) {
        return tools.stream().filter(tool -> tool.allowsRole(role)).toList();
    }

    static Tool toGeminiTool(List<ToolDefinition> definitions) {
        List<FunctionDeclaration> declarations = new ArrayList<>(definitions.stream()
                .map(definition -> FunctionDeclaration.builder()
                        .name(definition.getName())
                        .description(definition.getDescription()
                                + "\nQuand l’utiliser : "
                                + definition.getWhenToUse())
                        .parameters(toGeminiSchema(definition.getParameters(), definition.opensPage()))
                        .build())
                .toList());
        return Tool.builder().functionDeclarations(declarations).build();
    }

    /**
     * L'argument que Bandy ajoute à tout outil qui ouvre une page (navigation,
     * ou consultation qui déclare sa vue) : le modèle décide, d'après ce que
     * veut l'utilisateur, si la page s'ouvre ou si elle est seulement proposée.
     */
    static final String OPEN_DESCRIPTION = "true quand l’utilisateur veut être conduit sur la page "
            + "de l’application maintenant (y aller, l’ouvrir, la voir dans l’application), y compris "
            + "quand il le demande pour des résultats déjà donnés dans la conversation. Omets-le pour "
            + "une simple question : la page est alors seulement proposée par un bouton.";

    private static Schema toGeminiSchema(List<ToolParameter> parameters, boolean opensPage) {
        Map<String, Schema> properties = new HashMap<>();
        List<String> required = new ArrayList<>();
        if (opensPage) {
            properties.put(ToolDefinition.OPEN_ARGUMENT, Schema.builder()
                    .type("BOOLEAN")
                    .description(OPEN_DESCRIPTION)
                    .build());
        }
        for (ToolParameter parameter : parameters) {
            properties.put(
                    parameter.getName(),
                    Schema.builder()
                            .type(toGeminiType(parameter.getType()))
                            .description(parameter.getDescription())
                            .build()
            );
            if (parameter.isRequired()) {
                required.add(parameter.getName());
            }
        }

        Schema.Builder schema = Schema.builder()
                .type("OBJECT")
                .properties(properties);
        if (!required.isEmpty()) {
            schema.required(required);
        }
        return schema.build();
    }

    private static String toGeminiType(String type) {
        return switch (type.toLowerCase()) {
            case "string" -> "STRING";
            case "integer" -> "INTEGER";
            case "number" -> "NUMBER";
            case "boolean" -> "BOOLEAN";
            default -> throw new IllegalArgumentException(
                    "Type d’argument non pris en charge : " + type
            );
        };
    }

    private static final class TurnMetrics {
        private int modelCalls;
        private int toolCalls;
        private int toolCacheHits;
        private int toolRounds;
        private int inputTokens;
        private int outputTokens;
        private int thinkingTokens;
    }
}
