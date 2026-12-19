package com.bandyakama.documentation;

import com.bandyakama.gemini.GeminiClientFactory;
import com.google.genai.Client;
import com.google.genai.types.ContentEmbedding;
import com.google.genai.types.EmbedContentConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Transforme un texte en vecteur avec Gemini. Un échec (quota, réseau, clé
 * absente) n'arrête rien : la recherche continue avec les mots seuls.
 */
@Component
public class TextEmbedder {
    private static final Logger LOGGER = LoggerFactory.getLogger(TextEmbedder.class);
    private static final int DIMENSIONS = 768;
    private static final int BATCH_SIZE = 20;
    private static final int CACHED_QUESTIONS = 200;

    private final Client client;
    private final String model;
    private final Map<String, float[]> questions = Collections.synchronizedMap(
            new LinkedHashMap<>(16, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, float[]> eldest) {
                    return size() > CACHED_QUESTIONS;
                }
            });

    public TextEmbedder(
            @Value("${GEMINI_API_KEY:}") String apiKey,
            @Value("${bandy.documentation.embedding-model:gemini-embedding-2}") String model,
            GeminiClientFactory clientFactory
    ) {
        this.client = apiKey.isBlank() || model.isBlank() ? null : clientFactory.create(apiKey);
        this.model = model;
    }

    public String model() {
        return model;
    }

    /** Le vecteur d'une question, ou vide si Gemini ne répond pas. */
    public Optional<float[]> question(String question) {
        float[] known = questions.get(question);
        if (known != null) {
            return Optional.of(known);
        }
        // Forme demandée par Google pour gemini-embedding-2 : la tâche s'écrit dans le texte.
        Optional<float[]> vector = embed(List.of("task: search result | query: " + question))
                .map(vectors -> vectors.get(0));
        vector.ifPresent(value -> questions.put(question, value));
        return vector;
    }

    /** Les vecteurs des passages, dans le même ordre ; nul pour ceux qui n'ont pas pu être calculés. */
    List<float[]> passages(String documentTitle, List<PassageSplitter.Section> sections) {
        List<float[]> result = new ArrayList<>();
        boolean available = true;
        for (int start = 0; start < sections.size(); start += BATCH_SIZE) {
            List<String> texts = sections.subList(start, Math.min(sections.size(), start + BATCH_SIZE)).stream()
                    .map(section -> "title: " + documentTitle + " - " + section.title()
                            + " | text: " + section.content())
                    .toList();
            Optional<List<float[]>> vectors = available ? embed(texts) : Optional.empty();
            available = vectors.isPresent();
            result.addAll(vectors.orElseGet(() -> Collections.nCopies(texts.size(), null)));
        }
        return result;
    }

    private Optional<List<float[]>> embed(List<String> texts) {
        if (client == null) {
            return Optional.empty();
        }
        try {
            List<ContentEmbedding> embeddings = client.models.embedContent(
                    model, texts, EmbedContentConfig.builder().outputDimensionality(DIMENSIONS).build()
            ).embeddings().orElse(List.of());
            // Un seul vecteur pour plusieurs textes serait un mélange inutilisable.
            if (embeddings.size() != texts.size()) {
                LOGGER.warn("bandy_documentation event=embedding_count expected={} received={}",
                        texts.size(), embeddings.size());
                return Optional.empty();
            }
            return Optional.of(embeddings.stream().map(TextEmbedder::toArray).toList());
        } catch (RuntimeException failure) {
            // Ni la question ni le message de l'erreur : ils pourraient contenir des données.
            LOGGER.warn("bandy_documentation event=embedding_failure exception_class={}",
                    failure.getClass().getName());
            return Optional.empty();
        }
    }

    private static float[] toArray(ContentEmbedding embedding) {
        List<Float> values = embedding.values().orElseThrow();
        float[] result = new float[values.size()];
        for (int index = 0; index < result.length; index++) {
            result[index] = values.get(index);
        }
        return result;
    }
}
