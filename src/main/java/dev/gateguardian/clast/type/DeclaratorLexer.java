// SPDX-License-Identifier: Apache-2.0

package dev.gateguardian.clast.type;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.jspecify.annotations.Nullable;

/** Lexer for Clang C abstract-declarator {@code qualType} strings. */
final class DeclaratorLexer {
    static final Set<String> TAG_KEYWORDS = Set.of("struct", "union", "enum");
    private static final Set<String> UNSUPPORTED_TYPE_MODIFIERS = Set.of(
            "__attribute__",
            "__declspec",
            "__cdecl",
            "__stdcall",
            "__fastcall",
            "__thiscall",
            "__vectorcall",
            "_cdecl",
            "_stdcall",
            "_fastcall",
            "_thiscall",
            "_vectorcall");

    sealed interface Tok {
        record Word(String text) implements Tok {}

        record IntLit(long value) implements Tok {}

        record AnonParen(String hint) implements Tok {}

        enum Symbol implements Tok {
            STAR,
            LPAREN,
            RPAREN,
            LBRACKET,
            RBRACKET,
            COMMA,
            ELLIPSIS,
        }
    }

    private DeclaratorLexer() {}

    static @Nullable List<Tok> tokenize(String src) {
        List<Tok> out = new ArrayList<>();
        int i = 0;
        int n = src.length();
        while (i < n) {
            char c = src.charAt(i);
            switch (c) {
                case '*' -> {
                    out.add(Tok.Symbol.STAR);
                    i++;
                }
                case '(' -> {
                    if (isAfterTagKeyword(out)) {
                        int closeIdx = findMatchingParen(src, i);
                        if (closeIdx > i) {
                            String inside = src.substring(i + 1, closeIdx).trim();
                            if (startsWithWord(inside, "anonymous") || startsWithWord(inside, "unnamed")) {
                                out.add(new Tok.AnonParen(inside));
                                i = closeIdx + 1;
                                continue;
                            }
                        }
                    }
                    out.add(Tok.Symbol.LPAREN);
                    i++;
                }
                case ')' -> {
                    out.add(Tok.Symbol.RPAREN);
                    i++;
                }
                case '[' -> {
                    out.add(Tok.Symbol.LBRACKET);
                    i++;
                }
                case ']' -> {
                    out.add(Tok.Symbol.RBRACKET);
                    i++;
                }
                case ',' -> {
                    out.add(Tok.Symbol.COMMA);
                    i++;
                }
                case '.' -> {
                    if (i + 2 < n && src.charAt(i + 1) == '.' && src.charAt(i + 2) == '.') {
                        out.add(Tok.Symbol.ELLIPSIS);
                        i += 3;
                    } else {
                        return null;
                    }
                }
                default -> {
                    if (Character.isWhitespace(c)) {
                        i++;
                    } else if (c >= '0' && c <= '9') {
                        int start = i;
                        while (i < n && src.charAt(i) >= '0' && src.charAt(i) <= '9') {
                            i++;
                        }
                        long num;
                        try {
                            num = Long.parseLong(src.substring(start, i));
                        } catch (NumberFormatException ignored) {
                            return null;
                        }
                        out.add(new Tok.IntLit(num));
                    } else if (isIdentStart(c)) {
                        int start = i++;
                        while (i < n && isIdentPart(src.charAt(i))) {
                            i++;
                        }
                        String word = src.substring(start, i);
                        if (UNSUPPORTED_TYPE_MODIFIERS.contains(word)) {
                            return null;
                        }
                        out.add(new Tok.Word(word));
                    } else {
                        return null;
                    }
                }
            }
        }
        return out;
    }

    private static boolean isIdentStart(char c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || c == '_' || c == '$' || Character.isLetter(c);
    }

    private static boolean isIdentPart(char c) {
        return (c >= 'a' && c <= 'z')
                || (c >= 'A' && c <= 'Z')
                || (c >= '0' && c <= '9')
                || c == '_'
                || c == '$'
                || Character.isLetterOrDigit(c);
    }

    private static boolean isAfterTagKeyword(List<Tok> out) {
        return !out.isEmpty() && out.getLast() instanceof Tok.Word(String text) && TAG_KEYWORDS.contains(text);
    }

    private static boolean startsWithWord(String text, String prefix) {
        if (!text.startsWith(prefix)) {
            return false;
        }
        if (text.length() == prefix.length()) {
            return true;
        }
        char next = text.charAt(prefix.length());
        return !Character.isLetterOrDigit(next) && next != '_';
    }

    private static int findMatchingParen(String src, int openIdx) {
        int depth = 0;
        for (int i = openIdx; i < src.length(); i++) {
            char ch = src.charAt(i);
            if (ch == '(') {
                depth++;
            } else if (ch == ')') {
                depth--;
                if (depth == 0) {
                    return i;
                }
            }
        }
        return -1;
    }
}
