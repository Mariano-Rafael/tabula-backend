package com.tabula.tabula_backend.flow.controller;

import com.tabula.tabula_backend.flow.dto.ProjectNluDtos.*;
import com.tabula.tabula_backend.flow.service.ProjectAiSettingsService;
import com.tabula.tabula_backend.flow.service.ProjectNluService;
import com.tabula.tabula_backend.identity.model.AccountPrincipal;
import com.tabula.tabula_backend.runtime.nlu.NluClassifier;
import com.tabula.tabula_backend.runtime.nlu.NluUnavailableException;
import jakarta.validation.Valid;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/v1/projects/{id}/nlu-library")
public class ProjectNluController {
    private static final int MAX_TESTS_PER_MINUTE = 30;
    private static final long WINDOW_MILLIS = 60_000L;
    private static final int MAX_TRACKED_USERS = 10_000;

    private final ProjectNluService service;
    private final NluClassifier classifier;
    private final ProjectAiSettingsService aiSettings;
    private final Map<String, Deque<Long>> testRateBuckets = Collections.synchronizedMap(
            new LinkedHashMap<>(256, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Deque<Long>> eldest) {
                    return size() > MAX_TRACKED_USERS;
                }
            }
    );

    public ProjectNluController(ProjectNluService service) {
        this(service, null, null);
    }

    @Autowired
    public ProjectNluController(ProjectNluService service, NluClassifier classifier, ProjectAiSettingsService aiSettings) {
        this.service = service;
        this.classifier = classifier;
        this.aiSettings = aiSettings;
    }

    @GetMapping
    public ResponseEntity<Library> read(@AuthenticationPrincipal AccountPrincipal actor, @PathVariable UUID id) {
        return result(service.read(actor, id.toString()));
    }

    @PutMapping
    public ResponseEntity<Library> save(@AuthenticationPrincipal AccountPrincipal actor, @PathVariable UUID id,
                                        @RequestHeader(value = "If-Match", required = false) String etag, @Valid @RequestBody Library library) {
        return result(service.save(actor, id.toString(), etag, library));
    }

    @PostMapping("/test")
    public ResponseEntity<TestResponse> test(@AuthenticationPrincipal AccountPrincipal actor, @PathVariable UUID id,
                                             @Valid @RequestBody TestRequest request) {
        if (classifier == null) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Classificador NLU indisponível no momento.");
        }
        enforceTestRateLimit(actor == null ? "anonymous" : actor.id());
        Stored stored = service.read(actor, id.toString());
        try {
            NluClassifier.Recognition rec = classifier.classify(id.toString(), request.text().strip(), stored.library(), stored.revision());
            if (aiSettings != null) {
                var settings = aiSettings.readInternal(id.toString());
                rec = ProjectAiSettingsService.applyConfidenceThreshold(rec, settings.nluMinConfidence());
            }
            var topCandidates = rec.candidates().stream()
                    .limit(3)
                    .map(c -> new TestCandidate(c.intent(), c.score()))
                    .toList();
            var matched = rec.matchedEntities().stream()
                    .map(m -> new TestMatchedEntity(m.entity(), m.value(), m.matchedText()))
                    .toList();
            boolean hybrid = rec.provider() != null && rec.provider().contains("+llm");
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .body(new TestResponse(rec.intent(), rec.confidence(), topCandidates, matched, rec.provider(), hybrid, rec.libraryRevision()));
        } catch (NluUnavailableException ex) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Classificador NLU indisponível; tente novamente.");
        }
    }

    private void enforceTestRateLimit(String actorId) {
        long now = Instant.now().toEpochMilli();
        Deque<Long> bucket;
        synchronized (testRateBuckets) {
            bucket = testRateBuckets.computeIfAbsent(actorId, ignored -> new ArrayDeque<>());
            while (!bucket.isEmpty() && now - bucket.peekFirst() > WINDOW_MILLIS) {
                bucket.pollFirst();
            }
            if (bucket.size() >= MAX_TESTS_PER_MINUTE) {
                throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "Muitos testes de NLU em pouco tempo. Aguarde um minuto e tente novamente.");
            }
            bucket.addLast(now);
        }
    }

    private static ResponseEntity<Library> result(Stored stored) {
        return ResponseEntity.ok().eTag("\"nlu-" + stored.revision() + "\"").cacheControl(CacheControl.noStore()).body(stored.library());
    }
}
