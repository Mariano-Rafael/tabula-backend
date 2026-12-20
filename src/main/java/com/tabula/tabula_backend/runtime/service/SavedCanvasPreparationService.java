package com.tabula.tabula_backend.runtime.service;

import com.tabula.tabula_backend.flow.dto.FlowDtos.FlowType;
import com.tabula.tabula_backend.flow.service.EditorVersionService;
import com.tabula.tabula_backend.flow.service.FlowJsonCodec;
import com.tabula.tabula_backend.flow.service.FlowMetadataService;
import com.tabula.tabula_backend.identity.model.AccountPrincipal;
import com.tabula.tabula_backend.portfolio.service.PortfolioService;
import com.tabula.tabula_backend.runtime.LocalRuntime;
import com.tabula.tabula_backend.runtime.LocalRuntime.Graph;
import com.tabula.tabula_backend.runtime.LocalRuntime.Result;
import com.tabula.tabula_backend.runtime.webhook.WebhookExecutor;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ObjectMapper;

/**
 * Prepares a runtime candidate from a verified saved editor version. This does not persist or publish a session.
 * The future publishing transaction MUST lock and recheck version revision/checksum after persisting its immutable
 * snapshot: a concurrent edit may happen after this preparation returns.
 */
@Service
public class SavedCanvasPreparationService {
    private final EditorVersionService versions;
    private final FlowMetadataService flows;
    private final PortfolioService portfolios;
    private final FlowJsonCodec codec;
    private final ObjectMapper json;
    private final WebhookExecutor webhookExecutor;

    public SavedCanvasPreparationService(EditorVersionService versions, FlowMetadataService flows, PortfolioService portfolios,
                                         FlowJsonCodec codec, ObjectMapper json) {
        this(versions, flows, portfolios, codec, json, null);
    }

    @Autowired
    public SavedCanvasPreparationService(EditorVersionService versions, FlowMetadataService flows, PortfolioService portfolios,
                                         FlowJsonCodec codec, ObjectMapper json, WebhookExecutor webhookExecutor) {
        this.versions = versions;
        this.flows = flows;
        this.portfolios = portfolios;
        this.codec = codec;
        this.json = json;
        this.webhookExecutor = webhookExecutor;
    }

    public record Prepared(String projectId, String portfolioId, String flowId, String versionId, long revision,
                           String checksum, String rawCanvas, Graph graph, Result initial) {
        @Override public String toString() { return "Prepared[canvas and context redacted]"; }
    }

    /**
     * Compare the submitted JSON structurally to the saved document (including its visual positions), but always
     * compile and return the server's integrity-verified copy. Only editor-managed versions are supported here.
     */
    @SuppressWarnings("unchecked")
    public Prepared prepare(AccountPrincipal actor, String projectId, String flowId, String versionId,
                            long expectedRevision, String submittedCanvas) {
        if (actor == null || projectId == null || flowId == null || versionId == null || expectedRevision < 1) {
            throw failure(HttpStatus.BAD_REQUEST, "RUNTIME_INVALID_VERSION", "Informe fluxo, versão e revisão válidos.");
        }
        var project = portfolios.requireProjectOperation(actor, projectId, false);
        var flow = flows.find(actor, flowId);
        if (!projectId.equals(flow.projectId())) {
            throw failure(HttpStatus.NOT_FOUND, "RUNTIME_VERSION_NOT_FOUND", "Versão não encontrada neste fluxo.");
        }
        if (flow.type() != FlowType.LOCAL) {
            throw failure(HttpStatus.UNPROCESSABLE_ENTITY, "RUNTIME_LOCAL_FLOW_REQUIRED", "Apenas fluxos locais podem ser executados.");
        }
        if (flow.archived()) {
            throw failure(HttpStatus.CONFLICT, "FLOW_ARCHIVED", "Fluxo arquivado não permite iniciar uma conversa.");
        }
        var content = versions.read(actor, versionId);
        var version = content.version();
        if (!projectId.equals(version.projectId()) || !flowId.equals(version.flowId()) || !versionId.equals(version.id())) {
            throw failure(HttpStatus.NOT_FOUND, "RUNTIME_VERSION_NOT_FOUND", "Versão não encontrada neste fluxo.");
        }
        if (version.revision() != expectedRevision) {
            throw failure(HttpStatus.PRECONDITION_FAILED, "RUNTIME_VERSION_CHANGED", "A versão foi alterada. Recarregue o canvas salvo.");
        }
        String submittedChecksum = codec.validate(submittedCanvas, FlowType.LOCAL);
        if (!version.checksum().equals(submittedChecksum)) {
            throw failure(HttpStatus.PRECONDITION_FAILED, "RUNTIME_CANVAS_NOT_SAVED", "O canvas enviado difere da versão salva.");
        }
        // versions.read verifies the stored blob's scope and checksum. Recheck here as a defensive service boundary.
        if (!version.checksum().equals(codec.validate(content.rawJson(), FlowType.LOCAL))) {
            throw failure(HttpStatus.CONFLICT, "RUNTIME_SNAPSHOT_INVALID", "Integridade da versão salva incompatível.");
        }
        Map<String, Object> canvas = (Map<String, Object>) json.readerFor(Map.class)
                .with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS, DeserializationFeature.USE_BIG_INTEGER_FOR_INTS)
                .readValue(content.rawJson());
        var compiled = LocalRuntime.compile(canvas);
        if (!compiled.valid()) {
            throw new RuntimePreparationException(HttpStatus.UNPROCESSABLE_ENTITY, "RUNTIME_CANVAS_INVALID",
                    "O canvas salvo não pode ser executado pelo motor local.", compiled.diagnostics());
        }
        var initial = LocalRuntime.start(compiled.graph(), Map.of(), webhookExecutor);
        if (initial.state().mode() == LocalRuntime.Mode.DIAGNOSTIC) {
            throw new RuntimePreparationException(HttpStatus.UNPROCESSABLE_ENTITY, "RUNTIME_START_FAILED",
                    "Não foi possível iniciar o fluxo salvo.", initial.diagnostics());
        }
        return new Prepared(projectId, project.portfolioId(), flowId, versionId, expectedRevision,
                version.checksum(), content.rawJson(), compiled.graph(), initial);
    }

    private static RuntimePreparationException failure(HttpStatus status, String code, String message) {
        return new RuntimePreparationException(status, code, message, List.of());
    }
}
