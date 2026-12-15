// SPDX-License-Identifier: Apache-2.0

package dev.gateguardian.clast.ast;

import dev.gateguardian.clast.internal.AstNodeBridge;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * Singleton placeholder representing an empty JSON object ({@code {}}) in positional {@code inner} arrays
 * (for example, omitted {@code init}, {@code condVar}, {@code cond}, or {@code inc} slots of a {@code ForStmt}).
 */
public final class NullNode implements AstNode {
    public static final NullNode INSTANCE = new NullNode();

    static {
        AstNodeBridge.register(NodeFactory::create, NodeFactory::isKnownKind);
    }

    private NullNode() {}

    @Override
    public long id() {
        return 0L;
    }

    @Override
    public String kind() {
        return "";
    }

    @Override
    public @Nullable SourceLocation loc() {
        return null;
    }

    @Override
    public @Nullable SourceRange range() {
        return null;
    }

    @Override
    public boolean isImplicit() {
        return false;
    }

    @Override
    public boolean isInvalid() {
        return false;
    }

    @Override
    public List<AstNode> inner() {
        return List.of();
    }

    @Override
    public String toString() {
        return "NullNode";
    }
}
