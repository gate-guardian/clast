// SPDX-License-Identifier: Apache-2.0

package dev.gateguardian.clast.ast;

import dev.gateguardian.clast.internal.SourcePaths;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Deque;
import org.jspecify.annotations.Nullable;

/**
 * Normalized Clang source location modeled as a sealed sum type: either a {@link Bare} file/line/column location (with
 * independent physical and {@code #line}-mapped coordinates) or a {@link Macro} expansion/spelling location chain.
 *
 * <p>Physical coordinates ({@link #physicalFile()}, {@link #physicalLine()}) are faithfully reconstructed across
 * Clang's delta-encoded stream, whereas {@code #line}-presumed coordinates ({@link #effectiveFile()},
 * {@link #effectiveLine()}) are reconstructed best-effort because Clang's {@code JSONNodeDumper} omits
 * {@code presumedFile}/{@code presumedLine} whenever they match either the preceding presumed value or the physical
 * coordinate.
 */
public sealed interface SourceLocation permits SourceLocation.Bare, SourceLocation.Macro {
    /** Resolves the effective logical file path from the highest-priority bare location (expansion before spelling). */
    @Nullable
    String effectiveFile();

    /** Resolves the effective logical line number paired with {@link #effectiveFile()}, or {@code -1} if absent. */
    int effectiveLine();

    /** Resolves the column number paired with {@link #effectiveFile()}, or {@code -1} if absent. */
    int effectiveCol();

    /** Resolves the physical source file path bypassing {@code #line} directives, or {@code null} if absent. */
    @Nullable
    String physicalFile();

    /** Resolves the physical source line number bypassing {@code #line} directives, or {@code -1} if absent. */
    int physicalLine();

    /** Returns {@link Path} for {@link #effectiveFile()}, or {@code null} for synthetic names like {@code <built-in>}. */
    default @Nullable Path effectivePath() {
        Path path = SourcePaths.parseOrNull(effectiveFile());
        return path != null ? path.normalize() : null;
    }

    /** Returns {@link Path} for {@link #physicalFile()}, or {@code null} for synthetic names like {@code <built-in>}. */
    default @Nullable Path physicalPath() {
        Path path = SourcePaths.parseOrNull(physicalFile());
        return path != null ? path.normalize() : null;
    }

    /**
     * Direct bare source coordinate tuple separating physical locations from best-effort {@code #line} presumed
     * locations, together with Clang byte {@code offset} and {@code tokLen} ({@code -1} when absent).
     */
    record Bare(
            @Nullable String file,
            int line,
            int col,
            int offset,
            int tokLen,
            @Nullable String presumedFile,
            int presumedLine)
            implements SourceLocation {

        @Override
        public @Nullable String effectiveFile() {
            return presumedFile != null ? presumedFile : file;
        }

        @Override
        public int effectiveLine() {
            return presumedLine >= 0 ? presumedLine : line;
        }

        @Override
        public int effectiveCol() {
            return col;
        }

        @Override
        public @Nullable String physicalFile() {
            return file;
        }

        @Override
        public int physicalLine() {
            return line;
        }

        boolean hasCoordinate() {
            return presumedFile != null
                    || file != null
                    || presumedLine >= 0
                    || line >= 0
                    || col >= 0
                    || offset >= 0
                    || tokLen >= 0;
        }

        @Override
        public String toString() {
            return "SourceLocation.Bare[file=" + effectiveFile() + ", line=" + effectiveLine() + ", col=" + col + "]";
        }
    }

    /** Macro source location pointing to expansion and/or spelling locations with stack-safe equality and hashing. */
    record Macro(
            @Nullable SourceLocation expansionLoc, @Nullable SourceLocation spellingLoc) implements SourceLocation {
        public Macro {
            if (expansionLoc == null && spellingLoc == null) {
                throw new IllegalArgumentException("Macro SourceLocation requires expansionLoc or spellingLoc");
            }
        }

        /** Resolves the primary bare location iteratively, prioritizing {@link #expansionLoc()} before {@link #spellingLoc()}. */
        public @Nullable Bare primaryBare() {
            Deque<SourceLocation> stack = new ArrayDeque<>(4);
            if (spellingLoc != null) {
                stack.push(spellingLoc);
            }
            if (expansionLoc != null) {
                stack.push(expansionLoc);
            }
            while (!stack.isEmpty()) {
                SourceLocation cur = stack.pop();
                if (cur instanceof Bare bare) {
                    if (bare.hasCoordinate()) {
                        return bare;
                    }
                } else if (cur instanceof Macro macro) {
                    SourceLocation spell = macro.spellingLoc();
                    if (spell != null) {
                        stack.push(spell);
                    }
                    SourceLocation exp = macro.expansionLoc();
                    if (exp != null) {
                        stack.push(exp);
                    }
                }
            }
            return null;
        }

        @Override
        public @Nullable String effectiveFile() {
            Bare bare = primaryBare();
            return bare != null ? bare.effectiveFile() : null;
        }

        @Override
        public int effectiveLine() {
            Bare bare = primaryBare();
            return bare != null ? bare.effectiveLine() : -1;
        }

        @Override
        public int effectiveCol() {
            Bare bare = primaryBare();
            return bare != null ? bare.effectiveCol() : -1;
        }

        @Override
        public @Nullable String physicalFile() {
            Bare bare = primaryBare();
            return bare != null ? bare.physicalFile() : null;
        }

        @Override
        public int physicalLine() {
            Bare bare = primaryBare();
            return bare != null ? bare.physicalLine() : -1;
        }

        @Override
        public String toString() {
            return "SourceLocation.Macro[file="
                    + effectiveFile()
                    + ", line="
                    + effectiveLine()
                    + ", col="
                    + effectiveCol()
                    + "]";
        }

        @Override
        public int hashCode() {
            Bare bare = primaryBare();
            int h = bare != null ? bare.hashCode() : 0;
            h = 31 * h + (expansionLoc != null ? 1 : 0);
            return 31 * h + (spellingLoc != null ? 1 : 0);
        }

        @Override
        @SuppressWarnings("ReferenceEquality")
        public boolean equals(@Nullable Object other) {
            if (this == other) {
                return true;
            }
            if (!(other instanceof Macro that)) {
                return false;
            }
            Deque<SourceLocation> leftStack = new ArrayDeque<>(4);
            Deque<SourceLocation> rightStack = new ArrayDeque<>(4);
            leftStack.push(this);
            rightStack.push(that);
            while (!leftStack.isEmpty()) {
                SourceLocation a = leftStack.pop();
                SourceLocation b = rightStack.pop();
                if (a == b) {
                    continue;
                }
                if (a instanceof Bare ba && b instanceof Bare bb) {
                    if (!ba.equals(bb)) {
                        return false;
                    }
                } else if (a instanceof Macro ma && b instanceof Macro mb) {
                    SourceLocation maExp = ma.expansionLoc();
                    SourceLocation mbExp = mb.expansionLoc();
                    SourceLocation maSpell = ma.spellingLoc();
                    SourceLocation mbSpell = mb.spellingLoc();
                    if ((maExp == null) != (mbExp == null) || (maSpell == null) != (mbSpell == null)) {
                        return false;
                    }
                    if (maExp != null && mbExp != null) {
                        leftStack.push(maExp);
                        rightStack.push(mbExp);
                    }
                    if (maSpell != null && mbSpell != null) {
                        leftStack.push(maSpell);
                        rightStack.push(mbSpell);
                    }
                } else {
                    return false;
                }
            }
            return true;
        }
    }
}
