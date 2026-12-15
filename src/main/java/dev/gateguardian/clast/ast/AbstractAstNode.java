// SPDX-License-Identifier: Apache-2.0

package dev.gateguardian.clast.ast;

import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * Package-private base class holding the six common {@link AstNode} fields for generated concrete AST node
 * implementations, inheriting {@link Object} reference identity semantics and providing a bounded {@link #toString()}.
 */
abstract class AbstractAstNode {
    private final long id;
    private final @Nullable SourceLocation loc;
    private final @Nullable SourceRange range;
    private final boolean isImplicit;
    private final boolean isInvalid;
    private final List<AstNode> inner;

    AbstractAstNode(
            long id,
            @Nullable SourceLocation loc,
            @Nullable SourceRange range,
            boolean isImplicit,
            boolean isInvalid,
            List<AstNode> inner) {
        this.id = id;
        this.loc = loc;
        this.range = range;
        this.isImplicit = isImplicit;
        this.isInvalid = isInvalid;
        this.inner = inner;
    }

    public final long id() {
        return id;
    }

    public abstract String kind();

    public final @Nullable SourceLocation loc() {
        return loc;
    }

    public final @Nullable SourceRange range() {
        return range;
    }

    public final boolean isImplicit() {
        return isImplicit;
    }

    public final boolean isInvalid() {
        return isInvalid;
    }

    public final List<AstNode> inner() {
        return inner;
    }

    protected @Nullable String summaryName() {
        return null;
    }

    protected int summaryChildCount() {
        return inner.size();
    }

    @Override
    public final String toString() {
        String name = summaryName();
        int childCount = summaryChildCount();
        return kind()
                + "[id=0x"
                + Long.toHexString(id)
                + (name != null ? ", name=" + name : "")
                + (childCount == 0 ? "" : ", children=" + childCount)
                + "]";
    }
}
