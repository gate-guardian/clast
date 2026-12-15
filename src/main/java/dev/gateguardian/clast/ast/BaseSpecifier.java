// SPDX-License-Identifier: Apache-2.0

package dev.gateguardian.clast.ast;

import dev.gateguardian.clast.type.QualType;
import java.util.Objects;

/** Base class entry inside a C++ {@link DeclNode.RecordDecl}. */
public record BaseSpecifier(AccessSpecifier access, boolean isVirtual, QualType type) {
    public BaseSpecifier {
        Objects.requireNonNull(access, "access");
        Objects.requireNonNull(type, "type");
    }
}
