// SPDX-License-Identifier: Apache-2.0

package dev.gateguardian.clast.internal;

import dev.gateguardian.clast.TopLevelFilter;
import java.util.Objects;

/** Immutable per-parser configuration bundle passed from {@code AstParser} through {@code AstDecoder} to {@code ParseContext}. */
public record ParseOptions(
        TopLevelFilter topLevelFilter,
        boolean skipImplicit,
        boolean retainRawAttributes,
        boolean filterByPhysicalFile) {
    public static final ParseOptions DEFAULT = new ParseOptions(TopLevelFilter.ALL, false, false, false);

    public ParseOptions {
        Objects.requireNonNull(topLevelFilter, "topLevelFilter");
    }
}
