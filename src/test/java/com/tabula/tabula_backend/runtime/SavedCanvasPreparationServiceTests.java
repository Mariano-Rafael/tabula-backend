package com.tabula.tabula_backend.runtime;

import com.tabula.tabula_backend.flow.dto.EditorDtos;
import com.tabula.tabula_backend.flow.dto.FlowDtos;
import com.tabula.tabula_backend.flow.service.EditorVersionService;
import com.tabula.tabula_backend.flow.service.FlowJsonCodec;
import com.tabula.tabula_backend.flow.service.FlowMetadataService;
import com.tabula.tabula_backend.identity.model.AccountPrincipal;
import com.tabula.tabula_backend.portfolio.dto.PortfolioDtos;
import com.tabula.tabula_backend.portfolio.service.PortfolioService;
import com.tabula.tabula_backend.runtime.service.RuntimePreparationException;
import com.tabula.tabula_backend.runtime.service.SavedCanvasPreparationService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class SavedCanvasPreparationServiceTests {
    private static final String CANVAS = """
            {"schemaVersion":1,"nodes":[
              {"id":"a","type":"question","position":{"x":0,"y":0},"data":{"text":"Olá","isStart":true,"conditionType":"boolean","conditionValue":"true"}},
              {"id":"b","type":"text","position":{"x":0,"y":10},"data":{"text":"Até logo","conditionType":"boolean","conditionValue":"true"}}
            ],"edges":[{"id":"e","source":"a","target":"b"}],"variables":{"precise":123456789012345678901234567890},"viewport":{"x":0,"y":0,"zoom":1}}
            """;
    private final JsonMapper json = JsonMapper.builder().build();
    private final FlowJsonCodec codec = new FlowJsonCodec(json);
    @Mock EditorVersionService versions;
    @Mock FlowMetadataService flows;
    @Mock PortfolioService portfolios;
    private final AccountPrincipal actor = new AccountPrincipal("actor", 1);
    private SavedCanvasPreparationService service;

    @BeforeEach void setup() {
        service = new SavedCanvasPreparationService(versions, flows, portfolios, codec, json);
    }

    private void accessible() {
        when(portfolios.requireProjectOperation(actor, "project", false)).thenReturn(new PortfolioDtos.ProjectView("project", "portfolio", "Project", "", false));
        when(flows.find(actor, "flow")).thenReturn(new FlowDtos.View("flow", "project", "Flow", FlowDtos.FlowType.LOCAL, false, true, null));
    }
    private void saved(String raw, long revision) {
        var version = new EditorDtos.Version("version", "flow", "project", 1, "Version", revision,
                codec.checksum(raw), "actor", "2026-01-01T00:00:00Z");
        when(versions.read(actor, "version")).thenReturn(new EditorDtos.Content(version, raw));
    }
    private SavedCanvasPreparationService.Prepared prepare(long revision, String canvas) {
        return service.prepare(actor, "project", "flow", "version", revision, canvas);
    }
    private static void hasCode(Throwable ex, String code, HttpStatus status) {
        assertThat(ex).isInstanceOfSatisfying(RuntimePreparationException.class, failure -> {
            assertThat(failure.code()).isEqualTo(code);
            assertThat(failure.status()).isEqualTo(status);
        });
    }

    @Test void preparesOnlyServerVerifiedCanvasAndStartsTheLocalRuntime() {
        accessible(); saved(CANVAS, 3);
        var prepared = prepare(3, CANVAS.replace(",", ", "));
        assertThat(prepared.portfolioId()).isEqualTo("portfolio");
        assertThat(prepared.revision()).isEqualTo(3);
        assertThat(prepared.rawCanvas()).isEqualTo(CANVAS);
        assertThat(prepared.initial().state().mode()).isEqualTo(LocalRuntime.Mode.WAITING);
        assertThat(prepared.initial().outputs()).extracting(LocalRuntime.Output::text).containsExactly("Olá");
        assertThat(prepared.toString()).doesNotContain("Olá", "precise");
        var next = LocalRuntime.resume(prepared.graph(), prepared.initial().state(), new LocalRuntime.Input("oi", null, Set.of()));
        assertThat(next.outputs()).extracting(LocalRuntime.Output::text).containsExactly("Até logo");
        assertThat(next.state().mode()).isEqualTo(LocalRuntime.Mode.FINISHED);
        verify(portfolios).requireProjectOperation(actor, "project", false);
        verify(versions).read(actor, "version");
    }

    @Test void rejectsUnsavedChangesAndPreservesNumericalPrecision() {
        accessible(); saved(CANVAS, 3);
        assertThatThrownBy(() -> prepare(3, CANVAS.replace("Até logo", "Alteração não salva")))
                .satisfies(ex -> hasCode(ex, "RUNTIME_CANVAS_NOT_SAVED", HttpStatus.PRECONDITION_FAILED));
        assertThatThrownBy(() -> prepare(3, CANVAS.replace("123456789012345678901234567890", "123456789012345678901234567891")))
                .satisfies(ex -> hasCode(ex, "RUNTIME_CANVAS_NOT_SAVED", HttpStatus.PRECONDITION_FAILED));
    }

    @Test void rejectsStaleRevisionsAndWrongFlow() {
        accessible(); saved(CANVAS, 3);
        assertThatThrownBy(() -> prepare(2, CANVAS)).satisfies(ex -> hasCode(ex, "RUNTIME_VERSION_CHANGED", HttpStatus.PRECONDITION_FAILED));
        var other = new EditorDtos.Version("version", "other", "project", 1, "V", 3, codec.checksum(CANVAS), "actor", "now");
        when(versions.read(actor, "version")).thenReturn(new EditorDtos.Content(other, CANVAS));
        assertThatThrownBy(() -> prepare(3, CANVAS)).satisfies(ex -> hasCode(ex, "RUNTIME_VERSION_NOT_FOUND", HttpStatus.NOT_FOUND));
    }

    @Test void rejectsBadStoredChecksumAndArchivedFlow() {
        accessible();
        var bad = new EditorDtos.Version("version", "flow", "project", 1, "V", 3, codec.checksum(CANVAS), "actor", "now");
        when(versions.read(actor, "version")).thenReturn(new EditorDtos.Content(bad, CANVAS.replace("Até logo", "Corrompido")));
        assertThatThrownBy(() -> prepare(3, CANVAS)).satisfies(ex -> hasCode(ex, "RUNTIME_SNAPSHOT_INVALID", HttpStatus.CONFLICT));
        when(flows.find(actor, "flow")).thenReturn(new FlowDtos.View("flow", "project", "Flow", FlowDtos.FlowType.LOCAL, true, true, null));
        assertThatThrownBy(() -> prepare(3, CANVAS)).satisfies(ex -> hasCode(ex, "FLOW_ARCHIVED", HttpStatus.CONFLICT));
    }

    @Test void reportsCompileAndStartDiagnosticsWithoutPublishing() {
        accessible();
        String invalid = CANVAS.replace("\"isStart\":true", "\"isStart\":false"); saved(invalid, 3);
        assertThatThrownBy(() -> prepare(3, invalid)).isInstanceOfSatisfying(RuntimePreparationException.class, ex -> {
            assertThat(ex.code()).isEqualTo("RUNTIME_CANVAS_INVALID");
            assertThat(ex.diagnostics()).extracting(LocalRuntime.Diagnostic::code).containsExactly("START_NODE_REQUIRED");
        });
        String noStartMatch = CANVAS.replace("\"conditionValue\":\"true\"", "\"conditionValue\":\"false\"");
        saved(noStartMatch, 3);
        assertThatThrownBy(() -> prepare(3, noStartMatch)).isInstanceOfSatisfying(RuntimePreparationException.class, ex -> {
            assertThat(ex.code()).isEqualTo("RUNTIME_START_FAILED");
            assertThat(ex.diagnostics()).extracting(LocalRuntime.Diagnostic::code).containsExactly("START_CONDITION_NOT_MET");
        });
    }

    @Test void authorizationHappensBeforeReadingSavedContent() {
        when(portfolios.requireProjectOperation(actor, "project", false)).thenThrow(new IllegalStateException("denied"));
        assertThatThrownBy(() -> prepare(3, CANVAS)).hasMessage("denied");
        verifyNoInteractions(versions, flows);
    }
}
