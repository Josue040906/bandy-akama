package com.bandyakama.documentation;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;
import java.util.Locale;

/**
 * Mesure la recherche sur un vrai dossier de documentation et de vraies questions :
 * mvn test -Dtest=DocumentationBenchTest -Dbench.documentation=DOSSIER
 * Avec GEMINI_API_KEY, le sens est mesuré aussi (quelques appels au modèle de vecteurs).
 * Les écarts sont des mesures : ils ne font pas échouer le build.
 */
@EnabledIfSystemProperty(named = "bench.documentation", matches = ".+")
@SpringBootTest
class DocumentationBenchTest {
    @Autowired
    private DocumentationService documentation;
    @Autowired
    private DocumentationRepository repository;
    @Autowired
    private TextEmbedder embedder;
    @Autowired
    private ObjectMapper mapper;
    @Value("${GEMINI_API_KEY:}")
    private String apiKey;
    private int waits;

    /** L'offre gratuite compte les textes par minute : le banc attend la minute suivante. */
    private boolean waitForQuota() throws InterruptedException {
        if (apiKey.isBlank() || waits++ >= 4) {
            return false;
        }
        Thread.sleep(61_000);
        return true;
    }

    @Test
    void measuresTheSearch() throws Exception {
        Path folder = Path.of(System.getProperty("bench.documentation"));
        for (JsonNode entry : mapper.readTree(folder.resolve("documents.json").toFile())) {
            DocumentImport document = new DocumentImport(
                    entry.get("version").asText(), entry.get("title").asText(), entry.get("nature").asText(),
                    entry.get("domain").asText(), null, null, null, null,
                    Files.readString(folder.resolve(entry.get("file").asText())));
            var result = documentation.publish(entry.get("code").asText(), document);
            if (result.withoutVector() > 0 && waitForQuota()) {
                result = documentation.publish(entry.get("code").asText(), document);
            }
            System.out.println("IMPORT " + result);
        }
        List<Passage> passages = repository.inForce(LocalDate.now(), null, embedder.model());
        int[] first = new int[2];
        int[] found = new int[2];
        int expected = 0;
        for (JsonNode test : mapper.readTree(getClass().getResourceAsStream("/bench/documentation.json"))) {
            String question = test.get("question").asText();
            List<String> sections = mapper.convertValue(test.get("sections"), mapper.getTypeFactory()
                    .constructCollectionType(List.class, String.class));
            float[] vector = embedder.question(question).orElse(null);
            if (vector == null && waitForQuota()) {
                vector = embedder.question(question).orElse(null);
            }
            double closest = vector == null ? 0 : PassageRanking.similarities(passages, vector, 0).values().stream()
                    .mapToDouble(Double::doubleValue).max().orElse(0);
            StringBuilder line = new StringBuilder();
            for (int mode = 0; mode < 2; mode++) {
                List<String> results = PassageRanking.best(passages, question, mode == 0 ? null : vector,
                        DocumentationService.MAX_RESULTS).stream().map(Passage::section).toList();
                int rank = 1 + results.indexOf(results.stream().filter(sections::contains).findFirst().orElse(null));
                first[mode] += rank == 1 ? 1 : 0;
                found[mode] += rank > 0 ? 1 : 0;
                line.append(mode == 0 ? " mots=" : " mots+sens=").append(rank == 0 ? "-" : rank);
                if (mode == 1 && rank != 1) {
                    line.append(" ").append(results);
                }
            }
            expected += sections.isEmpty() ? 0 : 1;
            System.out.printf(Locale.ROOT, "BENCH %.3f%s | %s%n", closest, line, question);
        }
        System.out.printf("TOTAL %d passages, %d questions ; mots : %d en tete, %d dans les 4 ; mots+sens : %d, %d%n",
                passages.size(), expected, first[0], found[0], first[1], found[1]);
    }
}
