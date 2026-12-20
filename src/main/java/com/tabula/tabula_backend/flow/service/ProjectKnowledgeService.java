package com.tabula.tabula_backend.flow.service;

import com.tabula.tabula_backend.flow.dto.ProjectKnowledgeDtos.DocumentRequest;
import com.tabula.tabula_backend.flow.dto.ProjectKnowledgeDtos.DocumentView;
import com.tabula.tabula_backend.flow.dto.ProjectKnowledgeDtos.Snippet;
import com.tabula.tabula_backend.identity.model.AccountPrincipal;
import com.tabula.tabula_backend.portfolio.service.PortfolioService;
import java.sql.Timestamp;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ProjectKnowledgeService {
    private static final int MAX_DOCS_PER_PROJECT = 100;
    private static final int CHUNK_TARGET_CHARS = 600;
    private static final Pattern NON_ALNUM = Pattern.compile("[^a-z0-9]+");
    private static final Pattern DIACRITICS = Pattern.compile("\\p{InCombiningDiacriticalMarks}+");
    private static final Set<String> STOP_WORDS = Set.of(
            "a", "o", "as", "os", "um", "uma", "de", "do", "da", "dos", "das", "em", "no", "na", "nos", "nas",
            "por", "para", "com", "sem", "sob", "que", "e", "ou", "se", "mas", "como", "mais", "menos",
            "eu", "voce", "ele", "ela", "eles", "meu", "minha", "seu", "sua", "este", "esta", "isso",
            "aqui", "ali", "foi", "ser", "ter", "tem", "estou", "sao", "nao", "sim", "ola", "oi"
    );

    private final PortfolioService portfolios;
    private final JdbcTemplate sql;

    public ProjectKnowledgeService(PortfolioService portfolios, JdbcTemplate sql) {
        this.portfolios = portfolios;
        this.sql = sql;
    }

    public List<DocumentView> list(AccountPrincipal actor, String projectId) {
        portfolios.project(actor, projectId);
        return sql.query(
                "SELECT id, project_id, title, category, content, enabled, updated_at FROM project_knowledge_docs WHERE project_id = ? ORDER BY updated_at DESC, title ASC",
                (rs, rowNum) -> {
                    Timestamp ts = rs.getTimestamp("updated_at");
                    return new DocumentView(
                            rs.getString("id"),
                            rs.getString("project_id"),
                            rs.getString("title"),
                            rs.getString("category") == null ? "" : rs.getString("category"),
                            rs.getString("content") == null ? "" : rs.getString("content"),
                            rs.getBoolean("enabled"),
                            ts == null ? "" : ts.toInstant().toString()
                    );
                },
                projectId
        );
    }

    @Transactional
    public DocumentView create(AccountPrincipal actor, String projectId, DocumentRequest request) {
        portfolios.requireProjectEditing(actor, projectId);
        Integer count = sql.queryForObject(
                "SELECT COUNT(*) FROM project_knowledge_docs WHERE project_id = ?", Integer.class, projectId);
        if (count != null && count >= MAX_DOCS_PER_PROJECT) {
            throw new FlowException(HttpStatus.BAD_REQUEST, "KB_LIMIT_REACHED",
                    "Limite de " + MAX_DOCS_PER_PROJECT + " documentos por projeto atingido.");
        }
        String id = UUID.randomUUID().toString();
        String title = request.title().strip();
        String category = request.category() == null ? "" : request.category().strip();
        String content = request.content().strip();
        boolean enabled = request.enabled() == null || request.enabled();
        sql.update(
                "INSERT INTO project_knowledge_docs (id, project_id, title, category, content, enabled) VALUES (?, ?, ?, ?, ?, ?)",
                id, projectId, title, category, content, enabled
        );
        return findById(projectId, id);
    }

    @Transactional
    public DocumentView update(AccountPrincipal actor, String projectId, String docId, DocumentRequest request) {
        portfolios.requireProjectEditing(actor, projectId);
        String title = request.title().strip();
        String category = request.category() == null ? "" : request.category().strip();
        String content = request.content().strip();
        boolean enabled = request.enabled() == null || request.enabled();
        int rows = sql.update(
                "UPDATE project_knowledge_docs SET title = ?, category = ?, content = ?, enabled = ? WHERE id = ? AND project_id = ?",
                title, category, content, enabled, docId, projectId
        );
        if (rows == 0) {
            throw new FlowException(HttpStatus.NOT_FOUND, "KB_DOC_NOT_FOUND", "Documento não encontrado.");
        }
        return findById(projectId, docId);
    }

    @Transactional
    public void delete(AccountPrincipal actor, String projectId, String docId) {
        portfolios.requireProjectEditing(actor, projectId);
        int rows = sql.update(
                "DELETE FROM project_knowledge_docs WHERE id = ? AND project_id = ?", docId, projectId);
        if (rows == 0) {
            throw new FlowException(HttpStatus.NOT_FOUND, "KB_DOC_NOT_FOUND", "Documento não encontrado.");
        }
    }

    public List<Snippet> search(AccountPrincipal actor, String projectId, String query, int limit) {
        portfolios.project(actor, projectId);
        return searchInternal(projectId, query, limit);
    }

    public List<Snippet> searchInternal(String projectId, String query, int limit) {
        if (projectId == null || projectId.isBlank() || query == null || query.isBlank() || limit <= 0) {
            return List.of();
        }
        List<DocumentView> docs = sql.query(
                "SELECT id, project_id, title, category, content, enabled, updated_at FROM project_knowledge_docs WHERE project_id = ? AND enabled = TRUE",
                (rs, rowNum) -> new DocumentView(
                        rs.getString("id"),
                        rs.getString("project_id"),
                        rs.getString("title"),
                        rs.getString("category") == null ? "" : rs.getString("category"),
                        rs.getString("content") == null ? "" : rs.getString("content"),
                        true,
                        ""
                ),
                projectId
        );
        return rankDocuments(docs, query, limit);
    }

    public static List<Snippet> rankDocuments(List<DocumentView> docs, String query, int limit) {
        if (docs == null || docs.isEmpty() || query == null || query.isBlank() || limit <= 0) {
            return List.of();
        }
        List<String> queryTerms = tokenize(query);
        if (queryTerms.isEmpty()) {
            return List.of();
        }
        Set<String> uniqueQuery = new LinkedHashSet<>(queryTerms);
        List<Snippet> scored = new ArrayList<>();
        for (DocumentView doc : docs) {
            if (!doc.enabled() || doc.content() == null || doc.content().isBlank()) continue;
            Set<String> titleTerms = new LinkedHashSet<>(tokenize(doc.title() + " " + doc.category()));
            for (String chunk : splitChunks(doc.content())) {
                List<String> chunkTokens = tokenize(chunk);
                if (chunkTokens.isEmpty()) continue;
                Set<String> chunkSet = new LinkedHashSet<>(chunkTokens);
                double hits = 0.0;
                for (String term : uniqueQuery) {
                    if (chunkSet.contains(term)) {
                        hits += 1.0;
                    } else if (titleTerms.contains(term)) {
                        hits += 0.65;
                    } else {
                        for (String candidate : chunkSet) {
                            if (term.length() >= 4 && candidate.length() >= 4
                                    && (candidate.startsWith(term) || term.startsWith(candidate))) {
                                hits += 0.55;
                                break;
                            }
                        }
                    }
                }
                if (hits <= 0.0) continue;
                double coverage = hits / uniqueQuery.size();
                double titleBoost = 0.0;
                for (String term : uniqueQuery) {
                    if (titleTerms.contains(term)) titleBoost += 0.12;
                }
                double score = Math.min(1.0, coverage * 0.85 + Math.min(0.15, titleBoost));
                if (score >= 0.20) {
                    scored.add(new Snippet(doc.id(), doc.title(), doc.category(), chunk, Math.round(score * 100.0) / 100.0));
                }
            }
        }
        scored.sort(Comparator.comparingDouble(Snippet::score).reversed());
        return scored.size() <= limit ? List.copyOf(scored) : List.copyOf(scored.subList(0, limit));
    }

    static List<String> splitChunks(String content) {
        String normalized = content.replace("\r\n", "\n").strip();
        if (normalized.length() <= CHUNK_TARGET_CHARS) {
            return List.of(normalized);
        }
        String[] paragraphs = normalized.split("\n{2,}");
        List<String> chunks = new ArrayList<>();
        var current = new StringBuilder();
        for (String paragraph : paragraphs) {
            String p = paragraph.strip();
            if (p.isEmpty()) continue;
            if (current.length() > 0 && current.length() + p.length() + 2 > CHUNK_TARGET_CHARS) {
                chunks.add(current.toString());
                current.setLength(0);
            }
            if (p.length() > CHUNK_TARGET_CHARS) {
                if (current.length() > 0) {
                    chunks.add(current.toString());
                    current.setLength(0);
                }
                for (int i = 0; i < p.length(); i += CHUNK_TARGET_CHARS) {
                    chunks.add(p.substring(i, Math.min(p.length(), i + CHUNK_TARGET_CHARS)).strip());
                }
            } else {
                if (current.length() > 0) current.append("\n\n");
                current.append(p);
            }
        }
        if (current.length() > 0) {
            chunks.add(current.toString());
        }
        return chunks;
    }

    private static List<String> tokenize(String text) {
        if (text == null || text.isBlank()) return List.of();
        String ascii = DIACRITICS.matcher(Normalizer.normalize(text.toLowerCase(Locale.ROOT), Normalizer.Form.NFD)).replaceAll("");
        String[] parts = NON_ALNUM.split(ascii);
        List<String> out = new ArrayList<>(parts.length);
        for (String part : parts) {
            if (part.length() < 2 || STOP_WORDS.contains(part)) continue;
            out.add(part);
        }
        return out;
    }

    private DocumentView findById(String projectId, String id) {
        return sql.query(
                "SELECT id, project_id, title, category, content, enabled, updated_at FROM project_knowledge_docs WHERE id = ? AND project_id = ?",
                (rs, rowNum) -> {
                    Timestamp ts = rs.getTimestamp("updated_at");
                    return new DocumentView(
                            rs.getString("id"),
                            rs.getString("project_id"),
                            rs.getString("title"),
                            rs.getString("category") == null ? "" : rs.getString("category"),
                            rs.getString("content") == null ? "" : rs.getString("content"),
                            rs.getBoolean("enabled"),
                            ts == null ? "" : ts.toInstant().toString()
                    );
                },
                id, projectId
        ).stream().findFirst().orElseThrow(() -> new FlowException(HttpStatus.NOT_FOUND, "KB_DOC_NOT_FOUND", "Documento não encontrado."));
    }
}
