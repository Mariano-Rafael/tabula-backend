package com.tabula.tabula_backend.runtime.nlu;

import com.tabula.tabula_backend.flow.dto.ProjectNluDtos.Library;
import java.util.List;
import java.util.Set;

/**
 * Classifies a user utterance against a project's NLU library (intents and entities).
 * Implementations must be thread-safe and must not mutate the provided library.
 */
public interface NluClassifier {
    record Candidate(String intent, double score) {}

    record MatchedEntity(String entity, String value, String matchedText) {}

    record Recognition(
            String intent,
            Double confidence,
            Set<String> entities,
            List<MatchedEntity> matchedEntities,
            List<Candidate> candidates,
            String provider,
            long libraryRevision
    ) {
        public Recognition {
            entities = entities == null ? Set.of() : Set.copyOf(entities);
            matchedEntities = matchedEntities == null ? List.of() : List.copyOf(matchedEntities);
            candidates = candidates == null ? List.of() : List.copyOf(candidates);
        }

        public static Recognition empty(String provider, long libraryRevision) {
            return new Recognition(null, null, Set.of(), List.of(), List.of(), provider, libraryRevision);
        }
    }

    Recognition classify(String projectId, String text, Library library, long libraryRevision);

    String providerName();
}
