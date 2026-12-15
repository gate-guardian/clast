// SPDX-License-Identifier: Apache-2.0

package dev.gateguardian.clast.type;

import dev.gateguardian.clast.type.DeclaratorLexer.Tok;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.UnaryOperator;
import org.jspecify.annotations.Nullable;

/** Recursive-descent parser over {@link DeclaratorLexer.Tok} tokens producing {@link CType}. */
final class DeclaratorParser {
    private static final int MAX_DEPTH = 256;
    private static final Set<String> IGNORED_QUALIFIERS = Set.of("_Nullable", "_Nonnull", "_Null_unspecified");

    private static final Set<String> UNSUPPORTED_PAREN_SPECIFIERS =
            Set.of("typeof", "typeof_unqual", "__typeof", "__typeof__", "decltype", "_BitInt", "_Alignas", "alignas");

    private sealed interface Suffix {
        record ArraySuffix(@Nullable Long size) implements Suffix {}

        record FnSuffix(List<CType> params, boolean variadic, boolean hasPrototype) implements Suffix {}
    }

    private record Transform(UnaryOperator<CType> apply, int layers) {}

    private static final Transform IDENTITY_TRANSFORM = new Transform(UnaryOperator.identity(), 0);

    private final List<Tok> tokens;
    private int pos;
    private int depth;

    DeclaratorParser(List<Tok> tokens) {
        this.tokens = tokens;
    }

    boolean isAtEnd() {
        return pos >= tokens.size();
    }

    private @Nullable Tok peek(int offset) {
        int idx = pos + offset;
        return idx >= 0 && idx < tokens.size() ? tokens.get(idx) : null;
    }

    private Tok next() {
        return tokens.get(pos++);
    }

    @Nullable
    CType parseTypeName() {
        if (depth >= MAX_DEPTH) {
            return null;
        }
        depth++;
        try {
            CType base = parseDeclSpecifiers();
            if (base == null) {
                return null;
            }
            Transform transform = parseDeclaratorTransform(false);
            return transform == null ? null : transform.apply().apply(base);
        } finally {
            depth--;
        }
    }

    private @Nullable CType parseDeclSpecifiers() {
        List<String> specifiers = new ArrayList<>(4);
        int qualMask = 0;
        String anonHint = null;
        CType atomicType = null;

        while (pos < tokens.size()) {
            Tok t = peek(0);
            if (t instanceof Tok.Word(String text)) {
                if ("_Atomic".equals(text) && peek(1) == Tok.Symbol.LPAREN) {
                    if (!specifiers.isEmpty() || atomicType != null) {
                        return null;
                    }
                    next();
                    next();
                    CType inner = parseTypeName();
                    if (inner == null || peek(0) != Tok.Symbol.RPAREN) {
                        return null;
                    }
                    next();
                    atomicType = inner;
                    continue;
                }
                if (UNSUPPORTED_PAREN_SPECIFIERS.contains(text) && peek(1) == Tok.Symbol.LPAREN) {
                    return null;
                }
                next();
                int qBit = qualifierBit(text);
                if (qBit != 0) {
                    qualMask |= qBit;
                } else if (!IGNORED_QUALIFIERS.contains(text)) {
                    if (atomicType != null || anonHint != null) {
                        return null;
                    }
                    specifiers.add(text);
                }
            } else if (t instanceof Tok.AnonParen(String hint)
                    && anonHint == null
                    && specifiers.size() == 1
                    && DeclaratorLexer.TAG_KEYWORDS.contains(specifiers.getFirst())) {
                next();
                anonHint = hint;
            } else {
                break;
            }
        }

        if (atomicType != null) {
            int extra = qualMask | TypeQualifiers.BIT_ATOMIC;
            return switch (atomicType) {
                case CType.Base b ->
                    new CType.Base(
                            b.specifiers(), TypeQualifiers.ofMask(b.qualifiers().mask() | extra));
                case CType.Pointer p ->
                    new CType.Pointer(
                            p.pointee(), TypeQualifiers.ofMask(p.qualifiers().mask() | extra));
                case CType.AnonymousTag a ->
                    new CType.AnonymousTag(
                            a.tagKind(),
                            a.locationHint(),
                            TypeQualifiers.ofMask(a.qualifiers().mask() | extra));
                case CType.Array ignored -> null;
                case CType.Function ignored -> null;
            };
        }
        if (specifiers.isEmpty()) {
            return null;
        }
        TypeQualifiers tq = TypeQualifiers.ofMask(qualMask);
        if (anonHint != null) {
            CType.TagKind kind = switch (specifiers.getFirst()) {
                case "struct" -> CType.TagKind.STRUCT;
                case "union" -> CType.TagKind.UNION;
                default -> CType.TagKind.ENUM;
            };
            return new CType.AnonymousTag(kind, anonHint, tq);
        }
        return new CType.Base(specifiers, tq);
    }

    private @Nullable Transform parseDeclaratorTransform(boolean nested) {
        if (nested && depth >= MAX_DEPTH) {
            return null;
        }
        int savedDepth = depth;
        if (nested) {
            depth++;
        }
        try {
            skipIgnoredQualifiers();
            List<TypeQualifiers> ptrQuals = null;
            int ptrCount = 0;
            while (peek(0) == Tok.Symbol.STAR) {
                if (depth + ptrCount >= MAX_DEPTH) {
                    return null;
                }
                if (ptrQuals == null) {
                    ptrQuals = new ArrayList<>(2);
                }
                ptrCount++;
                ptrQuals.add(parsePointerQualifiers());
            }
            depth += ptrCount;

            Transform innerTransform = null;
            int innerLayers = 0;
            if (hasNestedDeclaratorParen()) {
                next();
                int capturedPos = pos;
                innerTransform = parseDeclaratorTransform(true);
                if (innerTransform == null || pos == capturedPos || peek(0) != Tok.Symbol.RPAREN) {
                    return null;
                }
                next();
                innerLayers = innerTransform.layers();
                if (depth + innerLayers > MAX_DEPTH) {
                    return null;
                }
                depth += innerLayers;
            }

            List<Suffix> suffixes = parseSuffixes();
            if (suffixes == null) {
                return null;
            }
            if (ptrQuals == null && innerTransform == null && suffixes.isEmpty()) {
                return IDENTITY_TRANSFORM;
            }

            List<TypeQualifiers> finalPtrQuals = ptrQuals;
            Transform finalInner = innerTransform;
            int totalLayers = ptrCount + innerLayers + suffixes.size();
            return new Transform(
                    base -> {
                        CType current = base;
                        if (finalPtrQuals != null) {
                            for (TypeQualifiers pq : finalPtrQuals) {
                                current = new CType.Pointer(current, pq);
                            }
                        }
                        current = applySuffixes(current, suffixes);
                        return finalInner != null ? finalInner.apply().apply(current) : current;
                    },
                    totalLayers);
        } finally {
            depth = savedDepth;
        }
    }

    private void skipIgnoredQualifiers() {
        while (peek(0) instanceof Tok.Word(String text) && IGNORED_QUALIFIERS.contains(text)) {
            next();
        }
    }

    private TypeQualifiers parsePointerQualifiers() {
        next();
        int qualMask = 0;
        while (peek(0) instanceof Tok.Word(String text)) {
            int bit = qualifierBit(text);
            if (bit != 0) {
                qualMask |= bit;
                next();
            } else if (IGNORED_QUALIFIERS.contains(text)) {
                next();
            } else {
                break;
            }
        }
        return TypeQualifiers.ofMask(qualMask);
    }

    private boolean hasNestedDeclaratorParen() {
        if (peek(0) != Tok.Symbol.LPAREN) {
            return false;
        }
        int look = 1;
        while (peek(look) instanceof Tok.Word(String text) && IGNORED_QUALIFIERS.contains(text)) {
            look++;
        }
        Tok after = peek(look);
        return after == Tok.Symbol.STAR || after == Tok.Symbol.LPAREN || after == Tok.Symbol.LBRACKET;
    }

    private @Nullable List<Suffix> parseSuffixes() {
        List<Suffix> suffixes = null;
        int savedDepth = depth;
        int suffixCount = 0;
        try {
            while (pos < tokens.size()) {
                Tok t = peek(0);
                if (t == Tok.Symbol.LBRACKET) {
                    if (savedDepth + suffixCount >= MAX_DEPTH) {
                        return null;
                    }
                    next();
                    Long size;
                    Tok sTok = peek(0);
                    if (sTok == Tok.Symbol.RBRACKET) {
                        size = null;
                    } else if (sTok instanceof Tok.IntLit(long value)) {
                        next();
                        size = value;
                    } else {
                        return null;
                    }
                    if (peek(0) != Tok.Symbol.RBRACKET) {
                        return null;
                    }
                    next();
                    suffixCount++;
                    if (suffixes == null) {
                        suffixes = new ArrayList<>(2);
                    }
                    suffixes.add(new Suffix.ArraySuffix(size));
                } else if (t == Tok.Symbol.LPAREN) {
                    if (savedDepth + suffixCount >= MAX_DEPTH) {
                        return null;
                    }
                    depth = savedDepth + suffixCount + 1;
                    Suffix.FnSuffix fn = parseFnSuffix();
                    if (fn == null) {
                        return null;
                    }
                    suffixCount++;
                    if (suffixes == null) {
                        suffixes = new ArrayList<>(2);
                    }
                    suffixes.add(fn);
                } else {
                    break;
                }
            }
            return suffixes != null ? suffixes : List.of();
        } finally {
            depth = savedDepth;
        }
    }

    private static CType applySuffixes(CType base, List<Suffix> suffixes) {
        if (suffixes.isEmpty()) {
            return base;
        }
        CType current = base;
        for (int i = suffixes.size() - 1; i >= 0; i--) {
            Suffix suf = suffixes.get(i);
            current = switch (suf) {
                case Suffix.ArraySuffix arr -> new CType.Array(current, arr.size());
                case Suffix.FnSuffix fn -> new CType.Function(current, fn.params(), fn.variadic(), fn.hasPrototype());
            };
        }
        return current;
    }

    private Suffix.@Nullable FnSuffix parseFnSuffix() {
        next();
        if (peek(0) == Tok.Symbol.RPAREN) {
            next();
            return new Suffix.FnSuffix(List.of(), false, false);
        }
        if (peek(0) instanceof Tok.Word(String text) && "void".equals(text) && peek(1) == Tok.Symbol.RPAREN) {
            next();
            next();
            return new Suffix.FnSuffix(List.of(), false, true);
        }

        List<CType> params = new ArrayList<>();
        boolean variadic = false;
        while (true) {
            if (peek(0) == Tok.Symbol.ELLIPSIS) {
                next();
                variadic = true;
                break;
            }
            CType paramType = parseTypeName();
            if (paramType == null) {
                return null;
            }
            params.add(paramType);
            Tok sep = peek(0);
            if (sep == Tok.Symbol.COMMA) {
                next();
            } else if (sep == Tok.Symbol.RPAREN) {
                break;
            } else {
                return null;
            }
        }
        if (peek(0) != Tok.Symbol.RPAREN) {
            return null;
        }
        next();
        return new Suffix.FnSuffix(params, variadic, true);
    }

    private static int qualifierBit(String word) {
        return switch (word) {
            case "const" -> TypeQualifiers.BIT_CONST;
            case "volatile" -> TypeQualifiers.BIT_VOLATILE;
            case "restrict", "__restrict", "__restrict__" -> TypeQualifiers.BIT_RESTRICT;
            case "_Atomic" -> TypeQualifiers.BIT_ATOMIC;
            default -> 0;
        };
    }
}
