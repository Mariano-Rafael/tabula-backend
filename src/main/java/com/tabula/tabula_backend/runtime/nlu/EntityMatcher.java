package com.tabula.tabula_backend.runtime.nlu;

import com.tabula.tabula_backend.flow.dto.ProjectNluDtos.Entity;
import com.tabula.tabula_backend.flow.dto.ProjectNluDtos.EntityValue;
import com.tabula.tabula_backend.runtime.nlu.NluClassifier.MatchedEntity;
import java.text.Normalizer;
import java.util.*;
import java.util.regex.Pattern;

/**
 * Deterministic pt-BR dictionary matcher for project NLU entities and synonyms.
 */
public final class EntityMatcher {
    private static final Pattern COMBINING_MARKS = Pattern.compile("\\p{M}+");
    private static final Pattern NON_ALNUM = Pattern.compile("[^a-z0-9]+");

    private record Entry(String entity, String value, String rawPhrase, String normalizedPhrase) {}

    private EntityMatcher() {}

    public static String normalize(String text) {
        if (text == null || text.isBlank()) return "";
        String decomposed = Normalizer.normalize(text.toLowerCase(Locale.ROOT), Normalizer.Form.NFD);
        String ascii = COMBINING_MARKS.matcher(decomposed).replaceAll("");
        return NON_ALNUM.matcher(ascii).replaceAll(" ").strip();
    }

    public static List<MatchedEntity> extract(String text, List<Entity> entities) {
        String normalizedText = normalize(text);
        if (normalizedText.isEmpty() || entities == null || entities.isEmpty()) return List.of();
        String paddedText = " " + normalizedText + " ";

        var entries = new ArrayList<Entry>();
        for (Entity entity : entities) {
            if (entity == null || entity.values() == null) continue;
            for (EntityValue ev : entity.values()) {
                if (ev == null) continue;
                addEntry(entries, entity.name(), ev.value(), ev.value());
                if (ev.synonyms() != null) {
                    for (String syn : ev.synonyms()) {
                        addEntry(entries, entity.name(), ev.value(), syn);
                    }
                }
            }
        }
        // Longest phrases first so multi-word entities match before substrings.
        entries.sort(Comparator.comparingInt((Entry e) -> e.normalizedPhrase().length()).reversed()
                .thenComparing(Entry::entity)
                .thenComparing(Entry::value));

        var matched = new ArrayList<MatchedEntity>();
        var seenPairs = new HashSet<String>();
        for (Entry entry : entries) {
            String needle = " " + entry.normalizedPhrase() + " ";
            if (paddedText.contains(needle) && seenPairs.add(entry.entity() + "\u0000" + entry.value())) {
                matched.add(new MatchedEntity(entry.entity(), entry.value(), entry.rawPhrase()));
            }
        }
        return List.copyOf(matched);
    }

    public static Set<String> entityNames(List<MatchedEntity> matched) {
        if (matched == null || matched.isEmpty()) return Set.of();
        var names = new LinkedHashSet<String>();
        for (MatchedEntity item : matched) names.add(item.entity());
        return Set.copyOf(names);
    }

    private static void addEntry(List<Entry> entries, String entity, String value, String rawPhrase) {
        String normalized = normalize(rawPhrase);
        if (!normalized.isEmpty()) {
            entries.add(new Entry(entity, value, rawPhrase, normalized));
        }
    }
}
