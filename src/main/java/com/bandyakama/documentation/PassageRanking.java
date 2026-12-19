package com.bandyakama.documentation;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Classe les passages pour une question, de deux façons : les mots en commun
 * (BM25, qui retrouve un code comme « 3C2E ») et la proximité de sens des
 * vecteurs. Les deux classements sont fusionnés par rang (RRF).
 * Tout est recalculé à chaque question : quelques millisecondes pour des
 * milliers de passages. Au-delà, remplacer cette classe par un index.
 */
final class PassageRanking {
    /**
     * En dessous, un passage n'est pas retenu par le sens. Mesuré sur le banc documentation
     * avec gemini-embedding-2 : au plus 0,56 pour une question sans rapport, au moins 0,64
     * pour une question documentée. À mesurer de nouveau si le modèle change.
     */
    static final double MIN_SIMILARITY = 0.60;
    private static final int RRF_CONSTANT = 60;
    private static final double BM25_K1 = 1.2;
    private static final double BM25_B = 0.75;

    private static final Set<String> STOP_WORDS = Set.of(
            "au", "aux", "avec", "ce", "ces", "cet", "cette", "dans", "de", "des", "du", "elle", "en",
            "est", "et", "eux", "il", "ils", "je", "la", "le", "les", "leur", "leurs", "lui", "ma", "mais",
            "me", "mes", "moi", "mon", "ne", "nos", "notre", "nous", "on", "ou", "par", "pas", "pour",
            "qu", "que", "quel", "quelle", "quelles", "quels", "qui", "sa", "se", "ses", "si", "son",
            "sont", "sur", "ta", "te", "tes", "toi", "ton", "tu", "un", "une", "vos", "votre", "vous",
            "comment", "quand", "pourquoi", "combien", "quoi", "faire", "fait", "faut", "peut", "etre",
            "avoir", "ont", "y", "a", "c", "d", "j", "l", "m", "n", "s", "t");

    private static final String[] SUFFIXES = {
            "issement", "ements", "ement", "ations", "ation", "ateur", "ant", "ees", "ent",
            "ee", "er", "ez", "es", "ir", "is", "e", "i", "s", "x"
    };

    private PassageRanking() {
    }

    static List<Passage> best(List<Passage> passages, String question, float[] questionVector, int limit) {
        Map<Integer, Double> scores = new HashMap<>();
        if (questionVector != null) {
            Map<Integer, Double> similar = similarities(passages, questionVector, MIN_SIMILARITY);
            // Aucun passage proche par le sens : les mots en commun ne sont que du hasard.
            if (similar.isEmpty() && passages.stream().allMatch(passage -> passage.embedding() != null)) {
                return List.of();
            }
            addRanks(scores, similar);
        }
        addRanks(scores, wordScores(passages, question));
        return scores.entrySet().stream()
                .sorted(Map.Entry.<Integer, Double>comparingByValue().reversed()
                        .thenComparing(Map.Entry.comparingByKey()))
                .limit(limit)
                .map(entry -> passages.get(entry.getKey()))
                .toList();
    }

    private static void addRanks(Map<Integer, Double> scores, Map<Integer, Double> ranking) {
        List<Integer> ordered = new ArrayList<>(ranking.keySet());
        ordered.sort(Comparator.<Integer>comparingDouble(ranking::get).reversed()
                .thenComparing(Comparator.naturalOrder()));
        for (int rank = 0; rank < ordered.size(); rank++) {
            scores.merge(ordered.get(rank), 1.0 / (RRF_CONSTANT + rank + 1), Double::sum);
        }
    }

    static Map<Integer, Double> similarities(List<Passage> passages, float[] questionVector, double minimum) {
        Map<Integer, Double> result = new HashMap<>();
        for (int index = 0; index < passages.size(); index++) {
            double similarity = cosine(questionVector, passages.get(index).embedding());
            if (similarity >= minimum) {
                result.put(index, similarity);
            }
        }
        return result;
    }

    private static Map<Integer, Double> wordScores(List<Passage> passages, String question) {
        Set<String> wanted = new HashSet<>(words(question));
        List<Map<String, Integer>> counts = new ArrayList<>();
        Map<String, Integer> documentFrequency = new HashMap<>();
        double totalLength = 0;
        for (Passage passage : passages) {
            Map<String, Integer> count = new HashMap<>();
            // Le titre de la section dit de quoi elle parle : ses mots comptent trois fois.
            String text = passage.title() + " " + (passage.section() + " ").repeat(3) + passage.content();
            for (String word : words(text)) {
                count.merge(word, 1, Integer::sum);
                totalLength++;
            }
            counts.add(count);
            count.keySet().forEach(word -> documentFrequency.merge(word, 1, Integer::sum));
        }
        double averageLength = Math.max(1, totalLength / Math.max(1, passages.size()));
        Map<Integer, Double> result = new HashMap<>();
        for (int index = 0; index < passages.size(); index++) {
            Map<String, Integer> count = counts.get(index);
            double length = count.values().stream().mapToInt(Integer::intValue).sum();
            double score = 0;
            for (String word : wanted) {
                int frequency = count.getOrDefault(word, 0);
                if (frequency > 0) {
                    int containing = documentFrequency.get(word);
                    double rarity = Math.log(1 + (passages.size() - containing + 0.5) / (containing + 0.5));
                    score += rarity * frequency * (BM25_K1 + 1)
                            / (frequency + BM25_K1 * (1 - BM25_B + BM25_B * length / averageLength));
                }
            }
            if (score > 0) {
                result.put(index, score);
            }
        }
        return result;
    }

    /** Mots sans accents ni terminaisons courantes : « avancer » et « avancement » se rejoignent. */
    static List<String> words(String text) {
        String plain = Normalizer.normalize(text, Normalizer.Form.NFD)
                .replaceAll("\\p{M}", "")
                .toLowerCase(Locale.ROOT);
        List<String> result = new ArrayList<>();
        for (String word : plain.split("[^\\p{L}\\p{N}]+")) {
            if (!word.isEmpty() && !STOP_WORDS.contains(word)) {
                result.add(stem(word));
            }
        }
        return result;
    }

    private static String stem(String word) {
        if (word.chars().anyMatch(Character::isDigit)) {
            return word;
        }
        for (String suffix : SUFFIXES) {
            if (word.endsWith(suffix) && word.length() - suffix.length() >= 3) {
                return word.substring(0, word.length() - suffix.length());
            }
        }
        return word;
    }

    private static double cosine(float[] left, float[] right) {
        if (right == null || left.length != right.length) {
            return 0;
        }
        double product = 0;
        double leftNorm = 0;
        double rightNorm = 0;
        for (int index = 0; index < left.length; index++) {
            product += left[index] * right[index];
            leftNorm += left[index] * left[index];
            rightNorm += right[index] * right[index];
        }
        return leftNorm == 0 || rightNorm == 0 ? 0 : product / Math.sqrt(leftNorm * rightNorm);
    }
}
