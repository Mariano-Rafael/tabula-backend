package com.tabula.tabula_backend.runtime.nlu;

import com.tabula.tabula_backend.flow.dto.ProjectNluDtos.Intent;
import com.tabula.tabula_backend.flow.dto.ProjectNluDtos.Library;
import java.util.*;

/**
 * Lightweight, zero-dependency pt-BR lexical classifier (TF-IDF word cosine + char 3-gram cosine).
 * Useful for isolated tests and low-memory deployments.
 */
public class LexicalNluClassifier implements NluClassifier {
    private static final double WORD_WEIGHT = 0.65;
    private static final double NGRAM_WEIGHT = 0.35;
    private static final double EXACT_MATCH_THRESHOLD = 0.99;

    private final double threshold;
    private final double minMargin;

    public LexicalNluClassifier(double threshold, double minMargin) {
        this.threshold = threshold;
        this.minMargin = minMargin;
    }

    @Override
    public String providerName() {
        return "lexical";
    }

    @Override
    public Recognition classify(String projectId, String text, Library library, long libraryRevision) {
        if (library == null) return Recognition.empty(providerName(), libraryRevision);
        var matchedEntities = EntityMatcher.extract(text, library.entities());
        var entityNames = EntityMatcher.entityNames(matchedEntities);
        if (library.intents() == null || library.intents().isEmpty()) {
            return new Recognition(null, null, entityNames, matchedEntities, List.of(), providerName(), libraryRevision);
        }
        String normalizedInput = EntityMatcher.normalize(text);
        if (normalizedInput.isEmpty()) {
            return new Recognition(null, null, entityNames, matchedEntities, List.of(), providerName(), libraryRevision);
        }

        // Compute document frequency across all intent examples for IDF weighting.
        var docFreq = new HashMap<String, Integer>();
        int totalExamples = 0;
        for (Intent intent : library.intents()) {
            if (intent == null || intent.examples() == null) continue;
            for (String example : intent.examples()) {
                String norm = EntityMatcher.normalize(example);
                if (norm.isEmpty()) continue;
                totalExamples++;
                for (String token : new HashSet<>(tokens(norm))) {
                    docFreq.merge(token, 1, Integer::sum);
                }
            }
        }
        if (totalExamples == 0) {
            return new Recognition(null, null, entityNames, matchedEntities, List.of(), providerName(), libraryRevision);
        }

        Map<String, Double> inputWordVec = tfidfVector(tokens(normalizedInput), docFreq, totalExamples);
        Map<String, Double> inputNgramVec = ngramVector(normalizedInput);

        var candidates = new ArrayList<Candidate>();
        for (Intent intent : library.intents()) {
            if (intent == null || intent.examples() == null || intent.examples().isEmpty()) continue;
            double best = 0.0;
            for (String example : intent.examples()) {
                String norm = EntityMatcher.normalize(example);
                if (norm.isEmpty()) continue;
                if (norm.equals(normalizedInput)) {
                    best = 1.0;
                    break;
                }
                double wordSim = cosine(inputWordVec, tfidfVector(tokens(norm), docFreq, totalExamples));
                double ngramSim = cosine(inputNgramVec, ngramVector(norm));
                double score = WORD_WEIGHT * wordSim + NGRAM_WEIGHT * ngramSim;
                if (score > best) best = score;
            }
            candidates.add(new Candidate(intent.name(), round4(best)));
        }

        return selectWinner(candidates, entityNames, matchedEntities, providerName(), libraryRevision, threshold, minMargin);
    }

    static Recognition selectWinner(
            List<Candidate> candidates,
            Set<String> entityNames,
            List<MatchedEntity> matchedEntities,
            String provider,
            long libraryRevision,
            double threshold,
            double minMargin
    ) {
        if (candidates.isEmpty()) {
            return new Recognition(null, null, entityNames, matchedEntities, List.of(), provider, libraryRevision);
        }
        candidates.sort(Comparator.comparingDouble(Candidate::score).reversed().thenComparing(Candidate::intent));
        List<Candidate> top = candidates.size() > 3 ? List.copyOf(candidates.subList(0, 3)) : List.copyOf(candidates);
        Candidate first = top.getFirst();
        boolean aboveThreshold = first.score() >= threshold;
        boolean clearMargin = top.size() == 1
                || first.score() >= EXACT_MATCH_THRESHOLD
                || (first.score() - top.get(1).score()) >= minMargin;
        if (aboveThreshold && clearMargin) {
            return new Recognition(first.intent(), first.score(), entityNames, matchedEntities, top, provider, libraryRevision);
        }
        return new Recognition(null, first.score(), entityNames, matchedEntities, top, provider, libraryRevision);
    }

    static double round4(double value) {
        return Math.round(Math.max(0.0, Math.min(1.0, value)) * 10000.0) / 10000.0;
    }

    private static List<String> tokens(String normalized) {
        return Arrays.asList(normalized.split(" "));
    }

    private static Map<String, Double> tfidfVector(List<String> tokens, Map<String, Integer> docFreq, int totalDocs) {
        var counts = new HashMap<String, Integer>();
        for (String token : tokens) {
            if (!token.isEmpty()) counts.merge(token, 1, Integer::sum);
        }
        var vector = new HashMap<String, Double>();
        counts.forEach((token, tf) -> {
            int df = docFreq.getOrDefault(token, 0);
            double idf = Math.log((totalDocs + 1.0) / (df + 1.0)) + 1.0;
            vector.put(token, tf * idf);
        });
        return vector;
    }

    private static Map<String, Double> ngramVector(String normalized) {
        String padded = " " + normalized + " ";
        var vector = new HashMap<String, Double>();
        if (padded.length() < 3) {
            vector.put(padded, 1.0);
            return vector;
        }
        for (int i = 0; i <= padded.length() - 3; i++) {
            vector.merge(padded.substring(i, i + 3), 1.0, Double::sum);
        }
        return vector;
    }

    private static double cosine(Map<String, Double> a, Map<String, Double> b) {
        if (a.isEmpty() || b.isEmpty()) return 0.0;
        double dot = 0.0;
        double normA = 0.0;
        double normB = 0.0;
        for (double v : a.values()) normA += v * v;
        for (double v : b.values()) normB += v * v;
        if (normA == 0.0 || normB == 0.0) return 0.0;
        Map<String, Double> smaller = a.size() <= b.size() ? a : b;
        Map<String, Double> larger = smaller == a ? b : a;
        for (var entry : smaller.entrySet()) {
            Double other = larger.get(entry.getKey());
            if (other != null) dot += entry.getValue() * other;
        }
        return dot / (Math.sqrt(normA) * Math.sqrt(normB));
    }
}
