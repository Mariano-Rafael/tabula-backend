package com.tabula.tabula_backend.runtime.controller;

import com.tabula.tabula_backend.identity.model.AccountPrincipal;
import com.tabula.tabula_backend.runtime.LocalRuntime;
import com.tabula.tabula_backend.runtime.nlu.NluClassifier;
import com.tabula.tabula_backend.runtime.service.RuntimePreparationException;
import com.tabula.tabula_backend.runtime.service.RuntimeSessionService;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.*;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ObjectMapper;

@RestController
@RequestMapping("/api/v1")
public class RuntimeSessionController {
    private final RuntimeSessionService service;
    private final ObjectMapper json;
    public RuntimeSessionController(RuntimeSessionService service, ObjectMapper json) { this.service = service; this.json = json; }
    public record Turn(String text) {}
    public record Detail(String id, String projectId, String flowId, String versionId, long versionRevision,
                         long revision, LocalRuntime.Mode state, List<LocalRuntime.Output> outputs, List<String> visited,
                         List<LocalRuntime.Diagnostic> diagnostics, List<RuntimeSessionService.HistoryItem> history, boolean historyTruncated,
                         RuntimeSessionService.SessionStatus sessionStatus, NluClassifier.Recognition recognition, List<LocalRuntime.Option> options) {}

    @PostMapping(value = "/projects/{projectId}/runtime-sessions", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<RuntimeSessionService.View> open(@AuthenticationPrincipal AccountPrincipal actor, @PathVariable UUID projectId,
            @RequestHeader(value = "Idempotency-Key", required = false) String key, @RequestBody String body) {
        if (body.getBytes(StandardCharsets.UTF_8).length > 5 * 1024 * 1024) throw error(HttpStatus.PAYLOAD_TOO_LARGE);
        String flow, version, canvas; long revision;
        try {
            Map<?, ?> input = json.readerFor(Map.class).with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS,
                    DeserializationFeature.USE_BIG_INTEGER_FOR_INTS).readValue(body);
            flow = UUID.fromString((String) input.get("flowId")).toString();
            version = UUID.fromString((String) input.get("versionId")).toString();
            revision = ((BigInteger) input.get("revision")).longValueExact();
            if (revision < 1 || !(input.get("canvas") instanceof Map<?, ?>)) throw new IllegalArgumentException();
            canvas = json.writeValueAsString(input.get("canvas"));
        } catch (RuntimeException ex) { throw error(HttpStatus.BAD_REQUEST); }
        var result = service.open(actor, projectId.toString(), flow, version, revision, canvas, key);
        return ResponseEntity.status(HttpStatus.CREATED).eTag(tag(result.revision())).cacheControl(CacheControl.noStore()).body(result);
    }

    @GetMapping("/runtime-sessions/{id}")
    public ResponseEntity<Detail> get(@AuthenticationPrincipal AccountPrincipal actor, @PathVariable UUID id) {
        var result = service.get(actor, id.toString()); var v = result.current();
        return ResponseEntity.ok().eTag(tag(v.revision())).cacheControl(CacheControl.noStore())
                .body(new Detail(v.id(), v.projectId(), v.flowId(), v.versionId(), v.versionRevision(), v.revision(),
                        v.state(), v.outputs(), v.visited(), v.diagnostics(), result.history(), result.historyTruncated(), v.sessionStatus(), v.recognition(), v.options()));
    }

    @GetMapping("/projects/{projectId}/runtime-sessions")
    public ResponseEntity<RuntimeSessionService.Page<RuntimeSessionService.Summary>> list(
            @AuthenticationPrincipal AccountPrincipal actor, @PathVariable UUID projectId,
            @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "20") int size) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.list(actor, projectId.toString(), page, size));
    }

    @GetMapping("/projects/{projectId}/runtime-analytics")
    public ResponseEntity<RuntimeSessionService.Analytics> analytics(
            @AuthenticationPrincipal AccountPrincipal actor, @PathVariable UUID projectId,
            @RequestParam(required = false) UUID flowId,
            @RequestParam(required = false) String from,
            @RequestParam(required = false) String to) {
        Instant fromInstant = parseInstant(from);
        Instant toInstant = parseInstant(to);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(service.analytics(actor, projectId.toString(), flowId == null ? null : flowId.toString(), fromInstant, toInstant));
    }

    @GetMapping(value = "/projects/{projectId}/runtime-transcripts.csv", produces = "text/csv; charset=UTF-8")
    public ResponseEntity<byte[]> exportTranscriptsCsv(
            @AuthenticationPrincipal AccountPrincipal actor, @PathVariable UUID projectId,
            @RequestParam(required = false) UUID flowId,
            @RequestParam(required = false) String from,
            @RequestParam(required = false) String to) {
        Instant fromInstant = parseInstant(from);
        Instant toInstant = parseInstant(to);
        String csv = service.exportTranscriptsCsv(actor, projectId.toString(), flowId == null ? null : flowId.toString(), fromInstant, toInstant);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .contentType(MediaType.parseMediaType("text/csv; charset=UTF-8"))
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"transcricoes-" + projectId + ".csv\"")
                .body(csv.getBytes(StandardCharsets.UTF_8));
    }

    private static Instant parseInstant(String value) {
        if (value == null || value.isBlank()) return null;
        try { return Instant.parse(value.strip()); }
        catch (DateTimeParseException ex) { throw error(HttpStatus.BAD_REQUEST); }
    }

    @GetMapping("/runtime-sessions/{id}/events")
    public ResponseEntity<RuntimeSessionService.Page<RuntimeSessionService.HistoryItem>> events(
            @AuthenticationPrincipal AccountPrincipal actor, @PathVariable UUID id,
            @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "20") int size) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.events(actor, id.toString(), page, size));
    }

    @PostMapping("/runtime-sessions/{id}/close")
    public ResponseEntity<RuntimeSessionService.View> close(@AuthenticationPrincipal AccountPrincipal actor, @PathVariable UUID id,
            @RequestHeader(value = "If-Match", required = false) String etag,
            @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        var result = service.close(actor, id.toString(), etag, key);
        return ResponseEntity.ok().eTag(tag(result.revision())).cacheControl(CacheControl.noStore()).body(result);
    }

    @PostMapping("/runtime-sessions/{id}/turns")
    public ResponseEntity<RuntimeSessionService.View> turn(@AuthenticationPrincipal AccountPrincipal actor, @PathVariable UUID id,
            @RequestHeader(value = "If-Match", required = false) String etag,
            @RequestHeader(value = "Idempotency-Key", required = false) String key, @RequestBody Turn input) {
        var result = service.turn(actor, id.toString(), etag, key, input == null ? null : input.text());
        return ResponseEntity.ok().eTag(tag(result.revision())).cacheControl(CacheControl.noStore()).body(result);
    }
    private static String tag(long revision) { return "\"" + revision + "\""; }
    private static RuntimePreparationException error(HttpStatus status) {
        return new RuntimePreparationException(status, status == HttpStatus.PAYLOAD_TOO_LARGE ? "RUNTIME_REQUEST_TOO_LARGE" : "INVALID_REQUEST", "Revise os campos enviados.", List.of());
    }
}
