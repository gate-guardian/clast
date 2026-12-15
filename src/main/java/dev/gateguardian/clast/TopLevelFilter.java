// SPDX-License-Identifier: Apache-2.0

package dev.gateguardian.clast;

import org.jspecify.annotations.Nullable;

/**
 * Predicate deciding whether a direct child of {@code TranslationUnitDecl} should be decoded or pruned in place
 * during streaming JSON parsing.
 */
@FunctionalInterface
public interface TopLevelFilter {
    TopLevelFilter ALL = (kind, effectiveFile) -> true;

    boolean test(String kind, @Nullable String effectiveFile);
}
