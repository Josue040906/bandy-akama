package com.bandyakama.documentation;

import com.fasterxml.jackson.annotation.JsonInclude;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

/**
 * Publie des textes et retrouve les passages qui répondent à une question.
 * Rien ici ne connaît le métier de l'application : tout vient des documents.
 */
@Service
public class DocumentationService {
    static final int MAX_RESULTS = 4;

    public record ImportResult(String code, String version, int passages, int computedVectors, int withoutVector) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record FoundPassage(
            String document, String section, String nature, String organisme, String reference,
            String version, LocalDate valideDu, LocalDate valideAu, String texte
    ) {
    }

    private final DocumentationRepository repository;
    private final TextEmbedder embedder;

    public DocumentationService(DocumentationRepository repository, TextEmbedder embedder) {
        this.repository = repository;
        this.embedder = embedder;
    }

    public ImportResult publish(String code, DocumentImport document) {
        if (document.validFrom() != null && document.validTo() != null
                && document.validTo().isBefore(document.validFrom())) {
            throw new IllegalArgumentException("La fin de validité précède son début.");
        }
        if ("TEXTE_OFFICIEL".equals(document.nature())
                && (isBlank(document.organization()) || isBlank(document.officialReference())
                || document.validFrom() == null)) {
            throw new IllegalArgumentException(
                    "Un texte officiel exige son organisme, sa référence et sa date d’entrée en vigueur.");
        }
        List<PassageSplitter.Section> sections = PassageSplitter.split(document.title(), document.content());
        if (sections.isEmpty()) {
            throw new IllegalArgumentException("Le document ne contient aucun texte.");
        }
        if (sections.stream().anyMatch(section -> section.title().length() > 300)) {
            throw new IllegalArgumentException("Un titre de section dépasse 300 caractères.");
        }

        // Seuls les passages nouveaux ou modifiés demandent un calcul à Gemini.
        Map<String, float[]> known = repository.knownVectors(code, embedder.model());
        List<String> hashes = sections.stream()
                .map(section -> hash(document.title() + "\n" + section.title() + "\n" + section.content()))
                .toList();
        List<PassageSplitter.Section> missing = new ArrayList<>();
        for (int index = 0; index < sections.size(); index++) {
            if (!known.containsKey(hashes.get(index))) {
                missing.add(sections.get(index));
            }
        }
        var computed = embedder.passages(document.title(), missing).iterator();
        List<DocumentationRepository.NewPassage> passages = new ArrayList<>();
        for (int index = 0; index < sections.size(); index++) {
            String hash = hashes.get(index);
            passages.add(new DocumentationRepository.NewPassage(
                    sections.get(index).title(), sections.get(index).content(), hash,
                    known.containsKey(hash) ? known.get(hash) : computed.next()));
        }
        repository.publish(code, document, passages, embedder.model());
        int withoutVector = (int) passages.stream().filter(passage -> passage.embedding() == null).count();
        return new ImportResult(code, document.version(), passages.size(),
                missing.size() - withoutVector, withoutVector);
    }

    public List<FoundPassage> search(String question, String domain) {
        String asked = question.strip();
        List<Passage> passages = repository.inForce(
                LocalDate.now(), isBlank(domain) ? null : domain.strip(), embedder.model());
        if (passages.isEmpty()) {
            return List.of();
        }
        return PassageRanking.best(passages, asked, embedder.question(asked).orElse(null), MAX_RESULTS).stream()
                .map(passage -> new FoundPassage(
                        passage.title(), passage.section(), passage.nature(), passage.organization(),
                        passage.officialReference(), passage.version(), passage.validFrom(), passage.validTo(),
                        passage.content()))
                .toList();
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    private static String hash(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
