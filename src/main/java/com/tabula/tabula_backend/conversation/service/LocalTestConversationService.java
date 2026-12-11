package com.tabula.tabula_backend.conversation.service;

import com.tabula.tabula_backend.conversation.dto.LocalTestDtos.*;
import com.tabula.tabula_backend.conversation.repository.LocalTestMessageStore;
import com.tabula.tabula_backend.flow.service.EditorVersionService;
import com.tabula.tabula_backend.flow.service.FlowMetadataService;
import com.tabula.tabula_backend.identity.model.AccountPrincipal;
import com.tabula.tabula_backend.portfolio.dto.PortfolioDtos.PageView;
import com.tabula.tabula_backend.portfolio.service.PortfolioService;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Objects;

@Service
public class LocalTestConversationService {
    private final JdbcTemplate sql;
    private final PortfolioService portfolios;
    private final FlowMetadataService flows;
    private final EditorVersionService versions;
    private final LocalTestMessageStore messages;

    public LocalTestConversationService(JdbcTemplate sql, PortfolioService portfolios, FlowMetadataService flows,
                                        EditorVersionService versions, LocalTestMessageStore messages) {
        this.sql = sql; this.portfolios = portfolios; this.flows = flows; this.versions = versions; this.messages = messages;
    }

    public View create(AccountPrincipal actor, String projectId, Create input) {
        portfolios.requireProjectOperation(actor, projectId, false);
        var flow = flows.find(actor, input.flowId().toString());
        if (!flow.projectId().equals(projectId) || flow.archived()) throw notFound();
        if (input.versionId() != null) {
            String versionId = input.versionId().toString();
            String flowId = versions.hasVersion(versionId) ? versions.version(actor, versionId).flowId() : flows.version(actor, versionId).flowId();
            if (!flow.id().equals(flowId)) throw notFound();
        } else if (input.versionRevision() != null) {
            throw new ConversationException(HttpStatus.BAD_REQUEST, "INVALID_LOCAL_VERSION", "Revisão sem versão.");
        }
        try {
            sql.update("INSERT INTO local_test_conversations(id,project_id,flow_id,version_id,version_revision,canvas_dirty,created_by,state,opened_at) VALUES (?,?,?,?,?,?,?,'ACTIVE',?)",
                    input.id().toString(), projectId, flow.id(), input.versionId() == null ? null : input.versionId().toString(),
                    input.versionRevision(), input.canvasDirty(), actor.id(), Instant.now().toString());
        } catch (DuplicateKeyException ignored) {
            // Client-generated ID allows the same creation to be safely retried.
        }
        var result = read(actor, input.id().toString());
        if (!result.createdBy().equals(actor.id()) || !result.projectId().equals(projectId) || !result.flowId().equals(flow.id())
                || !Objects.equals(result.versionId(), input.versionId() == null ? null : input.versionId().toString())
                || !Objects.equals(result.versionRevision(), input.versionRevision()) || result.canvasDirty() != input.canvasDirty()) {
            throw new ConversationException(HttpStatus.CONFLICT, "LOCAL_CONVERSATION_CONFLICT", "Identificador já utilizado com outros dados.");
        }
        return result;
    }

    public View read(AccountPrincipal actor, String id) {
        var rows = sql.query("SELECT * FROM local_test_conversations WHERE id=?", (rs, i) -> view(rs), id);
        if (rows.isEmpty()) throw notFound();
        var result = rows.getFirst();
        portfolios.project(actor, result.projectId());
        return result;
    }

    public PageView<View> list(AccountPrincipal actor, String projectId, int page, int size) {
        portfolios.project(actor, projectId);
        if (page < 0 || size < 1 || size > 100) throw new ConversationException(HttpStatus.BAD_REQUEST, "INVALID_PAGE", "Paginação inválida.");
        long total = sql.queryForObject("SELECT COUNT(*) FROM local_test_conversations WHERE project_id=?", Long.class, projectId);
        var content = sql.query("SELECT * FROM local_test_conversations WHERE project_id=? ORDER BY opened_at DESC,id DESC LIMIT ? OFFSET ?",
                (rs, i) -> view(rs), projectId, size, (long) page * size);
        return new PageView<>(content, page, size, total, (int) Math.ceil((double) total / size));
    }

    public Stats stats(AccountPrincipal actor, String projectId) {
        portfolios.project(actor, projectId);
        return sql.queryForObject("SELECT COUNT(*) AS total, COALESCE(SUM(CASE WHEN state='ACTIVE' THEN 1 ELSE 0 END),0) AS active, COALESCE(SUM(CASE WHEN state='CLOSED' THEN 1 ELSE 0 END),0) AS closed FROM local_test_conversations WHERE project_id=?",
                (rs, i) -> new Stats(rs.getLong("total"), rs.getLong("active"), rs.getLong("closed")), projectId);
    }

    public void put(AccountPrincipal actor, String id, Message message) {
        var conversation = read(actor, id);
        portfolios.requireProjectOperation(actor, conversation.projectId(), false);
        if (!actor.id().equals(conversation.createdBy())) throw notFound();
        if (!"ACTIVE".equals(conversation.state())) throw new ConversationException(HttpStatus.CONFLICT, "LOCAL_CONVERSATION_CLOSED", "Conversa encerrada.");
        var project = portfolios.project(actor, conversation.projectId());
        messages.put(project.portfolioId(), id, message);
    }

    public List<Message> messages(AccountPrincipal actor, String id) {
        var conversation = read(actor, id);
        return messages.list(portfolios.project(actor, conversation.projectId()).portfolioId(), id);
    }

    public View close(AccountPrincipal actor, String id) {
        var c = read(actor, id);
        portfolios.requireProjectOperation(actor, c.projectId(), false);
        if (!actor.id().equals(c.createdBy())) throw notFound();
        sql.update("UPDATE local_test_conversations SET state='CLOSED',closed_at=? WHERE id=? AND state='ACTIVE'", Instant.now().toString(), id);
        return read(actor, id);
    }

    private static View view(ResultSet rs) throws SQLException {
        long revision = rs.getLong("version_revision");
        Long nullableRevision = rs.wasNull() ? null : revision;
        return new View(rs.getString("id"), rs.getString("project_id"), rs.getString("flow_id"), rs.getString("version_id"), nullableRevision,
                rs.getBoolean("canvas_dirty"), rs.getString("created_by"), rs.getString("state"), rs.getString("opened_at"), rs.getString("closed_at"), "BROWSER_SIMULATION");
    }

    private static ConversationException notFound() {
        return new ConversationException(HttpStatus.NOT_FOUND, "RESOURCE_NOT_FOUND", "Recurso não encontrado.");
    }
}
