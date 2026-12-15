// SPDX-License-Identifier: Apache-2.0

package dev.gateguardian.clast.internal;

import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import org.jspecify.annotations.Nullable;

/** Shared parser-safe normalization for Clang source paths. */
public final class SourcePaths {
    private SourcePaths() {}

    /** Parses a non-synthetic source path string, returning {@code null} for blank, virtual {@code <...>}, or invalid paths. */
    public static @Nullable Path parseOrNull(@Nullable String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty() || (trimmed.startsWith("<") && trimmed.endsWith(">"))) {
            return null;
        }
        try {
            return Path.of(trimmed);
        } catch (InvalidPathException ignored) {
            return null;
        }
    }
}
