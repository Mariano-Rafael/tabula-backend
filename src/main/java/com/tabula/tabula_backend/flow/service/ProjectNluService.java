package com.tabula.tabula_backend.flow.service;

import com.tabula.tabula_backend.flow.dto.ProjectNluDtos.*;
import com.tabula.tabula_backend.flow.repository.ProjectNluStore;
import com.tabula.tabula_backend.identity.model.AccountPrincipal;
import com.tabula.tabula_backend.portfolio.service.PortfolioService;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

@Service
public class ProjectNluService {
    private final PortfolioService portfolios;
    private final ProjectNluStore store;
    private final ObjectMapper json;
    public ProjectNluService(PortfolioService portfolios, ProjectNluStore store, ObjectMapper json) {
        this.portfolios = portfolios; this.store = store; this.json = json;
    }
    public Stored read(AccountPrincipal actor, String projectId) {
        var project = portfolios.project(actor, projectId);
        return store.find(project.portfolioId(), projectId).orElseGet(() -> new Stored(0, new Library(List.of(), List.of())));
    }
    @Transactional
    public Stored save(AccountPrincipal actor, String projectId, String etag, Library library) {
        var project = portfolios.requireProjectEditing(actor, projectId);
        long revision = parseRevision(etag);
        validateUnique(library);
        if (json.writeValueAsString(library).getBytes(StandardCharsets.UTF_8).length > 512 * 1024) {
            throw new FlowException(HttpStatus.PAYLOAD_TOO_LARGE, "NLU_LIBRARY_TOO_LARGE", "A biblioteca excede 512 KiB.");
        }
        if (!store.save(project.portfolioId(), projectId, revision, library)) {
            throw new FlowException(HttpStatus.PRECONDITION_FAILED, "NLU_LIBRARY_CONFLICT", "A biblioteca foi alterada. Recarregue antes de salvar.");
        }
        return new Stored(revision + 1, library);
    }
    private static long parseRevision(String etag) {
        if (etag == null) throw new FlowException(HttpStatus.PRECONDITION_REQUIRED, "NLU_REVISION_REQUIRED", "Informe a revisão da biblioteca.");
        if (!etag.matches("\\\"nlu-(0|[1-9][0-9]*)\\\"")) throw new FlowException(HttpStatus.BAD_REQUEST, "NLU_REVISION_INVALID", "Revisão inválida.");
        try {
            long value = Long.parseLong(etag.substring(5, etag.length() - 1));
            if (value == Long.MAX_VALUE) throw new NumberFormatException();
            return value;
        } catch (NumberFormatException ex) { throw new FlowException(HttpStatus.BAD_REQUEST, "NLU_REVISION_INVALID", "Revisão inválida."); }
    }
    private static void validateUnique(Library library) {
        var names = new HashSet<String>();
        for (var item : library.intents()) if (!names.add(key(item.name()))) throw duplicate();
        names.clear();
        for (var item : library.entities()) {
            if (!names.add(key(item.name()))) throw duplicate();
            var values = new HashSet<String>();
            for (var value : item.values()) if (!values.add(key(value.value()))) throw duplicate();
        }
    }
    private static String key(String value) { return value.strip().toLowerCase(Locale.ROOT); }
    private static FlowException duplicate() { return new FlowException(HttpStatus.BAD_REQUEST, "NLU_DUPLICATE", "Existem nomes ou valores duplicados na biblioteca."); }
}
