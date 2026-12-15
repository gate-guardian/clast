// SPDX-License-Identifier: Apache-2.0

package dev.gateguardian.clast;

import java.io.Serial;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * Unchecked structured exception thrown on I/O, malformed JSON, or invalid Clang AST structure, classified by
 * {@link ErrorKind} with a 1-based source position ({@code -1} when unavailable) and a JSONPath diagnostic
 * ({@code null} when not applicable).
 */
public final class AstParseException extends RuntimeException {
    @Serial
    private static final long serialVersionUID = 1L;

    private final ErrorKind kind;
    private final int line;
    private final int column;
    private final @Nullable String jsonPath;

    /** Category of failure during Clang JSON AST parsing. */
    public enum ErrorKind {
        IO,
        MALFORMED_JSON,
        INVALID_AST,
    }

    public AstParseException(
            ErrorKind kind,
            String message,
            int line,
            int column,
            @Nullable String jsonPath,
            @Nullable Throwable cause) {
        super(Objects.requireNonNull(message, "message"), cause);
        this.kind = Objects.requireNonNull(kind, "kind");
        this.line = line;
        this.column = column;
        this.jsonPath = jsonPath;
    }

    /** Failure category: {@link ErrorKind#IO}, {@link ErrorKind#MALFORMED_JSON}, or {@link ErrorKind#INVALID_AST}. */
    public ErrorKind kind() {
        return kind;
    }

    /** 1-based source line of the failure, or {@code -1} when unavailable. */
    public int line() {
        return line;
    }

    /** 1-based source column of the failure, or {@code -1} when unavailable. */
    public int column() {
        return column;
    }

    /** JSONPath to the offending location (e.g. {@code $.inner[3]}), or {@code null} when not applicable. */
    public @Nullable String jsonPath() {
        return jsonPath;
    }
}
