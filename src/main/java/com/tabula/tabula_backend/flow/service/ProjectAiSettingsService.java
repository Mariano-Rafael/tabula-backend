package com.tabula.tabula_backend.flow.service;

import com.tabula.tabula_backend.flow.dto.ProjectAiSettingsDtos.Settings;
import com.tabula.tabula_backend.identity.model.AccountPrincipal;
import com.tabula.tabula_backend.portfolio.service.PortfolioService;
import com.tabula.tabula_backend.runtime.nlu.NluClassifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ProjectAiSettingsService {
    private final PortfolioService portfolios;
    private final JdbcTemplate sql;

    public ProjectAiSettingsService(PortfolioService portfolios, JdbcTemplate sql) {
        this.portfolios = portfolios;
        this.sql = sql;
    }

    public Settings read(AccountPrincipal actor, String projectId) {
        portfolios.project(actor, projectId);
        return readInternal(projectId);
    }

    public Settings readInternal(String projectId) {
        if (projectId == null || projectId.isBlank()) {
            return Settings.defaults();
        }
        return sql.query(
                "SELECT system_prompt, nlu_min_confidence, default_temperature, default_max_tokens FROM project_ai_settings WHERE project_id = ?",
                (rs, rowNum) -> new Settings(
                        rs.getString("system_prompt") == null ? "" : rs.getString("system_prompt"),
                        rs.getDouble("nlu_min_confidence"),
                        rs.getDouble("default_temperature"),
                        rs.getInt("default_max_tokens")
                ),
                projectId
        ).stream().findFirst().orElseGet(Settings::defaults);
    }

    @Transactional
    public Settings save(AccountPrincipal actor, String projectId, Settings settings) {
        portfolios.requireProjectEditing(actor, projectId);
        String prompt = settings.systemPrompt() == null ? "" : settings.systemPrompt().strip();
        double confidence = clamp(settings.nluMinConfidence(), 0.30, 0.98);
        double temperature = clamp(settings.defaultTemperature(), 0.00, 1.00);
        int maxTokens = Math.max(64, Math.min(4096, settings.defaultMaxTokens()));
        int updated = sql.update(
                "UPDATE project_ai_settings SET system_prompt = ?, nlu_min_confidence = ?, default_temperature = ?, default_max_tokens = ? WHERE project_id = ?",
                prompt, confidence, temperature, maxTokens, projectId
        );
        if (updated == 0) {
            sql.update(
                    "INSERT INTO project_ai_settings (project_id, system_prompt, nlu_min_confidence, default_temperature, default_max_tokens) VALUES (?, ?, ?, ?, ?)",
                    projectId, prompt, confidence, temperature, maxTokens
            );
        }
        return new Settings(prompt, confidence, temperature, maxTokens);
    }

    /**
     * Applies the project's custom NLU confidence threshold to a classifier recognition result.
     */
    public static NluClassifier.Recognition applyConfidenceThreshold(NluClassifier.Recognition rec, double minConfidence) {
        if (rec == null) return null;
        if (rec.intent() != null) {
            if (rec.confidence() != null && rec.confidence() < minConfidence) {
                return new NluClassifier.Recognition(
                        null, rec.confidence(), rec.entities(), rec.matchedEntities(),
                        rec.candidates(), rec.provider(), rec.libraryRevision()
                );
            }
            return rec;
        }
        if (!rec.candidates().isEmpty()) {
            var top = rec.candidates().getFirst();
            if (top.score() >= minConfidence) {
                return new NluClassifier.Recognition(
                        top.intent(), top.score(), rec.entities(), rec.matchedEntities(),
                        rec.candidates(), rec.provider(), rec.libraryRevision()
                );
            }
        }
        return rec;
    }

    private static double clamp(double value, double min, double max) {
        if (!Double.isFinite(value)) return min;
        return Math.max(min, Math.min(max, value));
    }
}
