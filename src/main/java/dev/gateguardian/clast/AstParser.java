// SPDX-License-Identifier: Apache-2.0

package dev.gateguardian.clast;

import dev.gateguardian.clast.ast.AstNode;
import dev.gateguardian.clast.ast.DeclNode;
import dev.gateguardian.clast.internal.AstDecoder;
import dev.gateguardian.clast.internal.AstStream;
import dev.gateguardian.clast.internal.ParseOptions;
import dev.gateguardian.clast.internal.SourcePaths;
import java.io.InputStream;
import java.io.Reader;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;

/**
 * Immutable, thread-safe parser for Clang {@code -ast-dump=json} output, supporting full-document parsing into
 * {@link DeclNode.TranslationUnitDecl} and lazy sequential top-level {@link Stream} parsing (returned streams are
 * single-use and not thread-safe; a single very large top-level container, such as a huge {@code namespace} or
 * template block, still materializes that top-level subtree in memory).
 *
 * <p>Resource ownership: Clast closes streams opened for {@link Path} and {@link String} inputs, and never closes
 * caller-provided {@link InputStream} or {@link Reader} instances. Callers must close returned {@link Stream}s with
 * try-with-resources.
 */
public final class AstParser {
    public static final AstParser DEFAULT = builder().build();

    private final ParseOptions options;

    private AstParser(ParseOptions options) {
        this.options = options;
    }

    public static Builder builder() {
        return new Builder();
    }

    public DeclNode.TranslationUnitDecl parse(Path path) {
        Objects.requireNonNull(path, "path");
        try (AstDecoder decoder = AstDecoder.open(path, options)) {
            return decoder.parseDocument();
        }
    }

    public DeclNode.TranslationUnitDecl parse(String json) {
        Objects.requireNonNull(json, "json");
        try (AstDecoder decoder = AstDecoder.open(json, options)) {
            return decoder.parseDocument();
        }
    }

    public DeclNode.TranslationUnitDecl parse(InputStream input) {
        Objects.requireNonNull(input, "input");
        try (AstDecoder decoder = AstDecoder.open(input, options)) {
            return decoder.parseDocument();
        }
    }

    public DeclNode.TranslationUnitDecl parse(Reader reader) {
        Objects.requireNonNull(reader, "reader");
        try (AstDecoder decoder = AstDecoder.open(reader, options)) {
            return decoder.parseDocument();
        }
    }

    /**
     * Lazily parses and yields the direct children of the top-level {@code TranslationUnitDecl} one at a time. The
     * returned stream is sequential, single-use, and not thread-safe ({@code trySplit()} returns {@code null}, so
     * {@link Stream#parallel()} still executes sequentially). Always close it with try-with-resources.
     */
    public Stream<AstNode> stream(Path path) {
        Objects.requireNonNull(path, "path");
        return AstStream.open(AstDecoder.open(path, options));
    }

    /** See {@link #stream(Path)}. */
    public Stream<AstNode> stream(String json) {
        Objects.requireNonNull(json, "json");
        return AstStream.open(AstDecoder.open(json, options));
    }

    /** See {@link #stream(Path)}. */
    public Stream<AstNode> stream(InputStream input) {
        Objects.requireNonNull(input, "input");
        return AstStream.open(AstDecoder.open(input, options));
    }

    /** See {@link #stream(Path)}. */
    public Stream<AstNode> stream(Reader reader) {
        Objects.requireNonNull(reader, "reader");
        return AstStream.open(AstDecoder.open(reader, options));
    }

    /** Builder for configuring an immutable {@link AstParser}. */
    public static final class Builder {
        private final List<Path> includedFiles = new ArrayList<>();
        private final List<Path> includedDirectories = new ArrayList<>();
        private final List<TopLevelFilter> filters = new ArrayList<>();
        private boolean skipImplicit;
        private boolean retainRawAttributes;
        private boolean filterByPhysicalFile;

        private Builder() {}

        /**
         * Includes top-level declarations whose matched source file matches {@code file} (unioned with other includes).
         *
         * <p>Declarations without an associated source file (such as implicit builtins with {@code loc: {}}) never
         * match file filters. By default, matching uses the logical {@code #line}-resolved path
         * ({@link dev.gateguardian.clast.ast.SourceLocation#effectiveFile()}); enable {@link #filterByPhysicalFile()}
         * to match physical source files instead.
         */
        public Builder includeFile(Path file) {
            includedFiles.add(
                    Objects.requireNonNull(file, "file").toAbsolutePath().normalize());
            return this;
        }

        /**
         * Includes top-level declarations under {@code directory} (unioned with other includes); declarations without
         * an associated source file never match.
         */
        public Builder includeDirectory(Path directory) {
            includedDirectories.add(Objects.requireNonNull(directory, "directory")
                    .toAbsolutePath()
                    .normalize());
            return this;
        }

        /** Adds a top-level filter predicate composed via logical AND with path includes and other filters. */
        public Builder filter(TopLevelFilter filter) {
            filters.add(Objects.requireNonNull(filter, "filter"));
            return this;
        }

        /** Matches top-level includes and filters against physical files bypassing {@code #line} directives. */
        public Builder filterByPhysicalFile() {
            return filterByPhysicalFile(true);
        }

        /**
         * Selects whether top-level includes and filters match {@link dev.gateguardian.clast.ast.SourceLocation#physicalFile()}
         * instead of {@link dev.gateguardian.clast.ast.SourceLocation#effectiveFile()} (defaults to {@code false}).
         */
        public Builder filterByPhysicalFile(boolean filterByPhysicalFile) {
            this.filterByPhysicalFile = filterByPhysicalFile;
            return this;
        }

        /** Drops top-level Clang-synthesized implicit declarations. */
        public Builder skipImplicit() {
            return skipImplicit(true);
        }

        /**
         * Drops top-level Clang-synthesized implicit declarations when {@code true}.
         *
         * <p>Nested implicit declarations inside retained definitions are preserved so semantic cross-node
         * references remain resolvable.
         */
        public Builder skipImplicit(boolean skipImplicit) {
            this.skipImplicit = skipImplicit;
            return this;
        }

        /**
         * Retains unmodeled JSON fields on {@code UnknownNode} and {@code Other*} fallback nodes.
         *
         * <p>Known modeled kinds skip raw attribute capture. On fallback nodes, keys matching known Clast schema keys
         * hold decoded Clast representations ({@link dev.gateguardian.clast.type.QualType},
         * {@link dev.gateguardian.clast.ast.NodeRef}, {@link dev.gateguardian.clast.ast.SourceLocation}, etc.), while
         * unrecognized keys hold raw JSON values with explicit JSON {@code null} represented as
         * {@link dev.gateguardian.clast.ast.JsonNull#INSTANCE}.
         */
        public Builder retainRawAttributes() {
            return retainRawAttributes(true);
        }

        /**
         * Retains unmodeled JSON fields on {@code UnknownNode} and {@code Other*} fallback nodes (defaults to
         * {@code false}). See {@link #retainRawAttributes()} for attribute representation details.
         */
        public Builder retainRawAttributes(boolean retainRawAttributes) {
            this.retainRawAttributes = retainRawAttributes;
            return this;
        }

        public AstParser build() {
            List<TopLevelFilter> active = new ArrayList<>();
            if (!includedFiles.isEmpty() || !includedDirectories.isEmpty()) {
                active.add(new PathFilter(List.copyOf(includedFiles), List.copyOf(includedDirectories)));
            }
            active.addAll(filters);

            TopLevelFilter combined;
            if (active.isEmpty()) {
                combined = TopLevelFilter.ALL;
            } else if (active.size() == 1) {
                combined = active.getFirst();
            } else {
                List<TopLevelFilter> frozen = List.copyOf(active);
                combined = (kind, effectiveFile) -> {
                    for (TopLevelFilter filter : frozen) {
                        if (!filter.test(kind, effectiveFile)) {
                            return false;
                        }
                    }
                    return true;
                };
            }
            return new AstParser(new ParseOptions(combined, skipImplicit, retainRawAttributes, filterByPhysicalFile));
        }

        private static final class PathFilter implements TopLevelFilter {
            private record CacheEntry(String rawFile, boolean matched) {}

            private final List<Path> files;
            private final List<Path> dirs;
            private volatile @Nullable CacheEntry last;

            private PathFilter(List<Path> files, List<Path> dirs) {
                this.files = files;
                this.dirs = dirs;
            }

            @Override
            public boolean test(String kind, @Nullable String effectiveFile) {
                if (effectiveFile == null) {
                    return false;
                }
                CacheEntry cached = last;
                if (cached != null && cached.rawFile().equals(effectiveFile)) {
                    return cached.matched();
                }
                boolean matched = matchesUncached(effectiveFile);
                last = new CacheEntry(effectiveFile, matched);
                return matched;
            }

            private boolean matchesUncached(String effectiveFile) {
                Path candidate = SourcePaths.parseOrNull(effectiveFile);
                if (candidate == null) {
                    return false;
                }
                Path norm = candidate.toAbsolutePath().normalize();
                for (Path file : files) {
                    if (norm.equals(file)) {
                        return true;
                    }
                }
                for (Path dir : dirs) {
                    if (norm.startsWith(dir)) {
                        return true;
                    }
                }
                return false;
            }
        }
    }
}
