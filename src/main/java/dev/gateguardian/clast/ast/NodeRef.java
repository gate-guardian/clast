// SPDX-License-Identifier: Apache-2.0

package dev.gateguardian.clast.ast;

import dev.gateguardian.clast.type.QualType;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/** Lightweight cross-node reference (e.g. {@code referencedDecl}, {@code decl}, {@code nominatedNamespace}). */
public record NodeRef(
        long id,
        String kind,
        @Nullable String name,
        @Nullable QualType type) {
    public NodeRef {
        Objects.requireNonNull(kind, "kind");
    }
}
