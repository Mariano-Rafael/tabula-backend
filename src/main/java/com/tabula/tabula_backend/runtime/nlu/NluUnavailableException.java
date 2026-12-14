package com.tabula.tabula_backend.runtime.nlu;

/**
 * Thrown when the configured NLU engine cannot execute (for example, missing ONNX model files
 * or native runtime failure). Callers must surface this as 503 rather than falling back silently.
 */
public class NluUnavailableException extends RuntimeException {
    public NluUnavailableException(String message) {
        super(message);
    }

    public NluUnavailableException(String message, Throwable cause) {
        super(message, cause);
    }
}
