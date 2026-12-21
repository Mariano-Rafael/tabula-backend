package com.tabula.tabula_backend.runtime.nlu;

import ai.djl.huggingface.tokenizers.Encoding;
import ai.djl.huggingface.tokenizers.HuggingFaceTokenizer;
import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtException;
import ai.onnxruntime.OrtSession;
import com.tabula.tabula_backend.flow.dto.ProjectNluDtos.Intent;
import com.tabula.tabula_backend.flow.dto.ProjectNluDtos.Library;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.nio.LongBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Embedded local ONNX Runtime embeddings classifier (for example, intfloat/multilingual-e5-small
 * or sentence-transformers/paraphrase-multilingual-MiniLM-L12-v2).
 *
 * Intent example vectors are cached in memory per project and NLU revision so each turn runs
 * a single forward pass on the user's message.
 */
public class OnnxEmbeddingNluClassifier implements NluClassifier, AutoCloseable {
    private static final Logger log = LoggerFactory.getLogger(OnnxEmbeddingNluClassifier.class);
    private static final int MAX_CACHED_PROJECTS = 256;
    private static final int MAX_CACHED_TEXT_VECTORS = 4096;

    private final Path modelPath;
    private final Path tokenizerPath;
    private final String queryPrefix;
    private final String examplePrefix;
    private final double threshold;
    private final double minMargin;

    private final Object initLock = new Object();
    private volatile Engine engine;
    private final ConcurrentHashMap<String, CachedIndex> cache = new ConcurrentHashMap<>();
    private final Map<String, float[]> textVectorCache = Collections.synchronizedMap(
            new LinkedHashMap<>(256, 0.75f, true) {
                @Override protected boolean removeEldestEntry(Map.Entry<String, float[]> eldest) {
                    return size() > MAX_CACHED_TEXT_VECTORS;
                }
            }
    );

    private static final double MAX_EXAMPLE_WEIGHT = 0.55;
    private static final double CENTROID_WEIGHT = 0.45;
    private static final double ENTITY_ONLY_INTENT_THRESHOLD = 0.80;

    private record Engine(OrtEnvironment env, OrtSession session, HuggingFaceTokenizer tokenizer, boolean needsTokenTypeIds) {}
    private record IntentVectors(String intent, List<float[]> vectors, float[] centroid, List<String> normalizedExamples) {}
    private record CachedIndex(long revision, String fingerprint, List<IntentVectors> intents) {}

    public OnnxEmbeddingNluClassifier(
            Path modelPath,
            Path tokenizerPath,
            String queryPrefix,
            String examplePrefix,
            double threshold,
            double minMargin
    ) {
        this.modelPath = Objects.requireNonNull(modelPath);
        this.tokenizerPath = Objects.requireNonNull(tokenizerPath);
        this.queryPrefix = queryPrefix == null ? "" : queryPrefix;
        this.examplePrefix = examplePrefix == null ? "" : examplePrefix;
        this.threshold = threshold;
        this.minMargin = minMargin;
    }

    public void warmUpAsync() {
        if (!Files.isRegularFile(modelPath) || !Files.isRegularFile(tokenizerPath)) {
            return;
        }
        Thread.ofPlatform().daemon(true).name("onnx-nlu-warmup").start(() -> {
            long started = System.nanoTime();
            try {
                Engine active = ensureLoaded();
                embed(active, queryPrefix + "ola");
                long ms = (System.nanoTime() - started) / 1_000_000L;
                log.info("ONNX NLU warmed up in {} ms ({})", ms, modelPath.getFileName());
            } catch (RuntimeException ex) {
                log.warn("ONNX NLU warm-up skipped: {}", ex.getMessage());
            }
        });
    }

    @Override
    public String providerName() {
        return "onnx";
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

        // Fast path: exact normalized match against a single intent example (<1ms, skips ONNX inference).
        String exactIntent = findUniqueExactMatch(library, normalizedInput);
        if (exactIntent != null) {
            return new Recognition(exactIntent, 1.0, entityNames, matchedEntities,
                    List.of(new Candidate(exactIntent, 1.0)), providerName(), libraryRevision);
        }

        Engine active = ensureLoaded();
        CachedIndex index = indexFor(active, projectId, library, libraryRevision);
        if (index.intents().isEmpty()) {
            return new Recognition(null, null, entityNames, matchedEntities, List.of(), providerName(), libraryRevision);
        }

        float[] queryVector = embedCached(active, queryPrefix + text.strip());
        var candidates = new ArrayList<Candidate>(index.intents().size());
        for (IntentVectors entry : index.intents()) {
            double best = 0.0;
            boolean exact = false;
            for (int i = 0; i < entry.vectors().size(); i++) {
                if (entry.normalizedExamples().get(i).equals(normalizedInput)) {
                    best = 1.0;
                    exact = true;
                    break;
                }
                double sim = dot(queryVector, entry.vectors().get(i));
                if (sim > best) best = sim;
            }
            double score;
            if (exact) {
                score = 1.0;
            } else if (entry.vectors().size() == 1) {
                score = best;
            } else {
                double centroidSim = Math.max(0.0, dot(queryVector, entry.centroid()));
                score = MAX_EXAMPLE_WEIGHT * Math.max(0.0, best) + CENTROID_WEIGHT * centroidSim;
            }
            candidates.add(new Candidate(entry.intent(), LexicalNluClassifier.round4(score)));
        }

        // If the entire utterance is just a matched entity value/synonym (e.g., answering a city name),
        // require a much stricter intent threshold so it doesn't hijack entity-driven transitions.
        boolean entityOnlyUtterance = matchedEntities.stream()
                .anyMatch(m -> EntityMatcher.normalize(m.matchedText()).equals(normalizedInput));
        double effectiveThreshold = entityOnlyUtterance ? Math.max(threshold, ENTITY_ONLY_INTENT_THRESHOLD) : threshold;

        return LexicalNluClassifier.selectWinner(candidates, entityNames, matchedEntities, providerName(), libraryRevision, effectiveThreshold, minMargin);
    }

    private CachedIndex indexFor(Engine active, String projectId, Library library, long revision) {
        String key = projectId == null ? "__default__" : projectId;
        String fp = fingerprint(library);
        CachedIndex existing = cache.get(key);
        if (existing != null && existing.revision() == revision && existing.fingerprint().equals(fp)) {
            return existing;
        }
        var built = new ArrayList<IntentVectors>();
        for (Intent intent : library.intents()) {
            if (intent == null || intent.examples() == null || intent.examples().isEmpty()) continue;
            var vectors = new ArrayList<float[]>();
            var norms = new ArrayList<String>();
            for (String example : intent.examples()) {
                if (example == null || example.isBlank()) continue;
                String norm = EntityMatcher.normalize(example);
                if (norm.isEmpty()) continue;
                vectors.add(embedCached(active, examplePrefix + example.strip()));
                norms.add(norm);
            }
            if (!vectors.isEmpty()) {
                built.add(new IntentVectors(intent.name(), List.copyOf(vectors), centroidOf(vectors), List.copyOf(norms)));
            }
        }
        CachedIndex next = new CachedIndex(revision, fp, List.copyOf(built));
        if (cache.size() >= MAX_CACHED_PROJECTS && !cache.containsKey(key)) {
            cache.clear();
        }
        cache.put(key, next);
        return next;
    }

    private Engine ensureLoaded() {
        Engine current = engine;
        if (current != null) return current;
        synchronized (initLock) {
            if (engine != null) return engine;
            if (!Files.isRegularFile(modelPath)) {
                throw new NluUnavailableException("Modelo ONNX não encontrado em: " + modelPath.toAbsolutePath());
            }
            if (!Files.isRegularFile(tokenizerPath)) {
                throw new NluUnavailableException("Tokenizer não encontrado em: " + tokenizerPath.toAbsolutePath());
            }
            try {
                OrtEnvironment env = OrtEnvironment.getEnvironment();
                var options = new OrtSession.SessionOptions();
                OrtSession session = env.createSession(modelPath.toString(), options);
                HuggingFaceTokenizer tokenizer = HuggingFaceTokenizer.newInstance(
                        tokenizerPath,
                        Map.of("truncation", "true", "maxLength", "256", "padding", "false")
                );
                boolean needsTokenTypes = session.getInputNames().contains("token_type_ids");
                engine = new Engine(env, session, tokenizer, needsTokenTypes);
                return engine;
            } catch (OrtException | IOException | RuntimeException ex) {
                throw new NluUnavailableException("Não foi possível inicializar o motor ONNX de embeddings.", ex);
            }
        }
    }

    private static String findUniqueExactMatch(Library library, String normalizedInput) {
        String matched = null;
        for (Intent intent : library.intents()) {
            if (intent == null || intent.examples() == null || intent.name() == null || intent.name().isBlank()) continue;
            for (String example : intent.examples()) {
                if (example == null || example.isBlank()) continue;
                if (EntityMatcher.normalize(example).equals(normalizedInput)) {
                    if (matched != null && !matched.equals(intent.name())) {
                        return null; // Ambiguous exact match across multiple intents: fall through to ONNX.
                    }
                    matched = intent.name();
                    break;
                }
            }
        }
        return matched;
    }

    private float[] embedCached(Engine active, String text) {
        float[] cached = textVectorCache.get(text);
        if (cached != null) return cached;
        float[] computed = embed(active, text);
        textVectorCache.put(text, computed);
        return computed;
    }

    private float[] embed(Engine active, String text) {
        Encoding encoding = active.tokenizer().encode(text);
        long[] ids = encoding.getIds();
        long[] mask = encoding.getAttentionMask();
        long[] shape = new long[]{1, ids.length};
        Map<String, OnnxTensor> inputs = new LinkedHashMap<>();
        try {
            inputs.put("input_ids", OnnxTensor.createTensor(active.env(), LongBuffer.wrap(ids), shape));
            inputs.put("attention_mask", OnnxTensor.createTensor(active.env(), LongBuffer.wrap(mask), shape));
            if (active.needsTokenTypeIds()) {
                long[] types = encoding.getTypeIds();
                if (types == null || types.length != ids.length) types = new long[ids.length];
                inputs.put("token_type_ids", OnnxTensor.createTensor(active.env(), LongBuffer.wrap(types), shape));
            }
            try (OrtSession.Result output = active.session().run(inputs)) {
                Object raw = output.get(0).getValue();
                float[] pooled = meanPool(raw, mask);
                return normalizeL2(pooled);
            }
        } catch (OrtException | RuntimeException ex) {
            throw new NluUnavailableException("Falha na inferência ONNX de embeddings.", ex);
        } finally {
            for (OnnxTensor tensor : inputs.values()) {
                tensor.close();
            }
        }
    }

    private static float[] meanPool(Object raw, long[] mask) {
        if (raw instanceof float[][][] batch && batch.length > 0 && batch[0].length > 0) {
            float[][] tokens = batch[0];
            int dims = tokens[0].length;
            float[] sum = new float[dims];
            float count = 0f;
            int len = Math.min(tokens.length, mask.length);
            for (int t = 0; t < len; t++) {
                if (mask[t] == 0) continue;
                float[] vec = tokens[t];
                for (int d = 0; d < dims; d++) sum[d] += vec[d];
                count += 1f;
            }
            if (count > 0f) {
                for (int d = 0; d < dims; d++) sum[d] /= count;
            }
            return sum;
        }
        if (raw instanceof float[][] pooled && pooled.length > 0) {
            return Arrays.copyOf(pooled[0], pooled[0].length);
        }
        throw new NluUnavailableException("Formato de saída do modelo ONNX não suportado.");
    }

    private static float[] centroidOf(List<float[]> vectors) {
        int dims = vectors.getFirst().length;
        float[] sum = new float[dims];
        for (float[] vec : vectors) {
            for (int d = 0; d < dims; d++) sum[d] += vec[d];
        }
        return normalizeL2(sum);
    }

    private static float[] normalizeL2(float[] vector) {
        double norm = 0.0;
        for (float v : vector) norm += (double) v * v;
        if (norm == 0.0) return vector;
        float inv = (float) (1.0 / Math.sqrt(norm));
        for (int i = 0; i < vector.length; i++) vector[i] *= inv;
        return vector;
    }

    private static double dot(float[] a, float[] b) {
        int len = Math.min(a.length, b.length);
        double sum = 0.0;
        for (int i = 0; i < len; i++) sum += (double) a[i] * b[i];
        return sum;
    }

    private static String fingerprint(Library library) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            for (Intent intent : library.intents()) {
                if (intent == null) continue;
                digest.update(intent.name().getBytes(StandardCharsets.UTF_8));
                digest.update((byte) 0);
                if (intent.examples() != null) {
                    for (String ex : intent.examples()) {
                        if (ex != null) digest.update(ex.getBytes(StandardCharsets.UTF_8));
                        digest.update((byte) 1);
                    }
                }
                digest.update((byte) 2);
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    @PreDestroy
    @Override
    public void close() {
        Engine current = engine;
        engine = null;
        if (current == null) return;
        try { current.tokenizer().close(); } catch (Exception ignored) {}
        try { current.session().close(); } catch (Exception ignored) {}
    }
}
