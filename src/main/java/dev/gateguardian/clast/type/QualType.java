// SPDX-License-Identifier: Apache-2.0

package dev.gateguardian.clast.type;

import java.util.Objects;
import java.util.Optional;
import org.jspecify.annotations.Nullable;

/**
 * Immutable Clang type spelling pair ({@code qualType} and optional {@code desugaredQualType}) plus optional
 * single-dump {@code typeAliasDeclId} with on-demand parsing.
 */
public record QualType(String qualType, @Nullable String desugaredQualType, long typeAliasDeclId) {
    public QualType {
        Objects.requireNonNull(qualType, "qualType");
    }

    public QualType(String qualType, @Nullable String desugaredQualType) {
        this(qualType, desugaredQualType, 0L);
    }

    public Optional<CType> parse() {
        return CType.parse(qualType);
    }

    public Optional<CType> parseDesugared() {
        return desugaredQualType == null ? Optional.empty() : CType.parse(desugaredQualType);
    }
}
