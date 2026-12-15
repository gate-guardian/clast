// SPDX-License-Identifier: Apache-2.0

package dev.gateguardian.clast.ast;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * Fallback node for any Clang AST kind not matching a known category.
 *
 * <p>When attribute retention is enabled, keys matching known Clast schema keys in {@link #rawAttributes()} hold their
 * decoded Clast representation (such as {@link dev.gateguardian.clast.type.QualType}, {@link NodeRef}, or
 * {@link SourceLocation}), whereas unrecognized keys hold raw JSON values ({@link String}, {@link Long},
 * {@link java.math.BigInteger}, {@link Double}, {@link Boolean}, {@link JsonNull#INSTANCE}, {@link List}, or
 * {@link Map}). Entries preserve the original JSON member order.
 */
public final class UnknownNode implements AstNode {
    private final long id;
    private final String kind;
    private final @Nullable SourceLocation loc;
    private final @Nullable SourceRange range;
    private final boolean isImplicit;
    private final boolean isInvalid;
    private final Map<String, Object> rawAttributes;
    private final List<AstNode> inner;

    public UnknownNode(
            long id,
            String kind,
            @Nullable SourceLocation loc,
            @Nullable SourceRange range,
            boolean isImplicit,
            boolean isInvalid,
            Map<String, Object> rawAttributes,
            List<AstNode> inner) {
        this.id = id;
        this.kind = Objects.requireNonNull(kind, "kind");
        this.loc = loc;
        this.range = range;
        this.isImplicit = isImplicit;
        this.isInvalid = isInvalid;
        this.rawAttributes = freezeRawAttributes(rawAttributes);
        this.inner = List.copyOf(inner);
    }

    private static Map<String, Object> freezeRawAttributes(Map<String, Object> rawAttributes) {
        Objects.requireNonNull(rawAttributes, "rawAttributes");
        if (rawAttributes.isEmpty()) {
            return Map.of();
        }
        var copy = new LinkedHashMap<String, Object>(rawAttributes.size());
        for (var entry : rawAttributes.entrySet()) {
            copy.put(
                    Objects.requireNonNull(entry.getKey(), "rawAttributes key"),
                    Objects.requireNonNull(entry.getValue(), "rawAttributes value"));
        }
        return Collections.unmodifiableMap(copy);
    }

    @Override
    public long id() {
        return id;
    }

    @Override
    public String kind() {
        return kind;
    }

    @Override
    public @Nullable SourceLocation loc() {
        return loc;
    }

    @Override
    public @Nullable SourceRange range() {
        return range;
    }

    @Override
    public boolean isImplicit() {
        return isImplicit;
    }

    @Override
    public boolean isInvalid() {
        return isInvalid;
    }

    public Map<String, Object> rawAttributes() {
        return rawAttributes;
    }

    @Override
    public List<AstNode> inner() {
        return inner;
    }

    @Override
    public String toString() {
        return kind + "[id=0x" + Long.toHexString(id) + (inner.isEmpty() ? "" : ", children=" + inner.size()) + "]";
    }
}
