package com.tabula.tabula_backend.runtime.service;

import com.tabula.tabula_backend.runtime.LocalRuntime.Diagnostic;
import java.util.List;
import org.springframework.http.HttpStatus;

/** A preparation failure, with safe diagnostics for a future HTTP adapter. */
public class RuntimePreparationException extends RuntimeException {
    private final HttpStatus status;
    private final String code;
    private final List<Diagnostic> diagnostics;

    public RuntimePreparationException(HttpStatus status, String code, String message, List<Diagnostic> diagnostics) {
        super(message);
        this.status = status;
        this.code = code;
        this.diagnostics = List.copyOf(diagnostics);
    }

    public HttpStatus status() { return status; }
    public String code() { return code; }
    public List<Diagnostic> diagnostics() { return diagnostics; }
}
