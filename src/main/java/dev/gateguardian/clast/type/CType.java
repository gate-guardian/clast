// SPDX-License-Identifier: Apache-2.0

package dev.gateguardian.clast.type;

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import org.jspecify.annotations.Nullable;

/** Parsed C abstract-declarator type AST. Implementations are immutable and safe to share across threads. */
public sealed interface CType {
    /**
     * Parses a Clang canonical C abstract-declarator {@code qualType} string into a {@link CType}.
     *
     * <p>Clang nullability annotations ({@code _Nullable}, {@code _Nonnull}, {@code _Null_unspecified}) are ignored,
     * while layout- or ABI-altering modifiers such as {@code __attribute__}, {@code __declspec}, and calling
     * conventions return {@link Optional#empty()} rather than degrading silently.
     */
    static Optional<CType> parse(String qualType) {
        Objects.requireNonNull(qualType, "qualType");
        List<DeclaratorLexer.Tok> tokens = DeclaratorLexer.tokenize(qualType);
        if (tokens == null || tokens.isEmpty()) {
            return Optional.empty();
        }
        DeclaratorParser parser = new DeclaratorParser(tokens);
        CType result = parser.parseTypeName();
        if (result == null || !parser.isAtEnd()) {
            return Optional.empty();
        }
        return Optional.of(result);
    }

    /** Formats this type back into canonical C abstract-declarator syntax. */
    default String toCString() {
        return formatDeclarator(this, "");
    }

    /** Base type specifier sequence (e.g. {@code int}, {@code unsigned long}, {@code struct Foo}). */
    record Base(List<String> specifiers, TypeQualifiers qualifiers) implements CType {
        public Base {
            specifiers = List.copyOf(specifiers);
            if (specifiers.isEmpty()) {
                throw new IllegalArgumentException("Base type specifiers must not be empty");
            }
            Objects.requireNonNull(qualifiers, "qualifiers");
        }

        public String rawName() {
            return String.join(" ", specifiers);
        }
    }

    /** Pointer indirection with qualifiers on the pointer itself. */
    record Pointer(CType pointee, TypeQualifiers qualifiers) implements CType {
        public Pointer {
            Objects.requireNonNull(pointee, "pointee");
            Objects.requireNonNull(qualifiers, "qualifiers");
        }
    }

    /** Fixed-length or incomplete array type. */
    record Array(CType elementType, @Nullable Long length) implements CType {
        public Array {
            Objects.requireNonNull(elementType, "elementType");
            if (length != null && length < 0L) {
                throw new IllegalArgumentException("Array length must be non-negative: " + length);
            }
        }
    }

    /** Function type (either top-level function signature or pointee of a function pointer). */
    record Function(CType returnType, List<CType> parameterTypes, boolean variadic, boolean hasPrototype)
            implements CType {
        public Function {
            Objects.requireNonNull(returnType, "returnType");
            parameterTypes = List.copyOf(parameterTypes);
            if (!hasPrototype && (!parameterTypes.isEmpty() || variadic)) {
                throw new IllegalArgumentException(
                        "Unprototyped function type cannot declare parameters or variadic arguments");
            }
        }
    }

    /** Tag kind for {@link AnonymousTag}. */
    enum TagKind {
        STRUCT("struct"),
        UNION("union"),
        ENUM("enum");

        private final String keyword;

        TagKind(String keyword) {
            this.keyword = keyword;
        }

        public String keyword() {
            return keyword;
        }
    }

    /** Clang anonymous/unnamed tag spelling such as {@code struct (anonymous at foo.h:12:5)}. */
    record AnonymousTag(TagKind tagKind, String locationHint, TypeQualifiers qualifiers) implements CType {
        public AnonymousTag {
            Objects.requireNonNull(tagKind, "tagKind");
            Objects.requireNonNull(locationHint, "locationHint");
            Objects.requireNonNull(qualifiers, "qualifiers");
        }
    }

    private static String formatDeclarator(CType type, String inner) {
        return switch (type) {
            case Base b -> combinePrefixAndInner(b.qualifiers().formatTokens(), b.rawName(), inner);
            case AnonymousTag a ->
                combinePrefixAndInner(
                        a.qualifiers().formatTokens(), a.tagKind().keyword() + " (" + a.locationHint() + ")", inner);
            case Pointer p -> {
                String quals = p.qualifiers().formatTokens();
                StringBuilder ptr = new StringBuilder("*");
                if (!quals.isEmpty()) {
                    ptr.append(quals);
                }
                if (!inner.isEmpty()) {
                    if (!quals.isEmpty()
                            || (!inner.startsWith("*") && !inner.startsWith("[") && !inner.startsWith("("))) {
                        ptr.append(' ');
                    }
                    ptr.append(inner);
                }
                String combined = ptr.toString();
                boolean needsParens = p.pointee() instanceof Array || p.pointee() instanceof Function;
                yield formatDeclarator(p.pointee(), needsParens ? "(" + combined + ")" : combined);
            }
            case Array a -> {
                String len = a.length() != null ? Long.toString(a.length()) : "";
                yield formatDeclarator(a.elementType(), inner + "[" + len + "]");
            }
            case Function f -> {
                StringBuilder params = new StringBuilder();
                List<CType> pts = f.parameterTypes();
                for (int i = 0; i < pts.size(); i++) {
                    if (i > 0) {
                        params.append(", ");
                    }
                    params.append(pts.get(i).toCString());
                }
                if (pts.isEmpty() && !f.variadic() && f.hasPrototype()) {
                    params.append("void");
                }
                if (f.variadic()) {
                    if (!pts.isEmpty()) {
                        params.append(", ");
                    }
                    params.append("...");
                }
                yield formatDeclarator(f.returnType(), inner + "(" + params + ")");
            }
        };
    }

    private static String combinePrefixAndInner(String qualPrefix, String typeName, String inner) {
        String base = qualPrefix.isEmpty() ? typeName : qualPrefix + " " + typeName;
        return inner.isEmpty() ? base : base + " " + inner;
    }
}
