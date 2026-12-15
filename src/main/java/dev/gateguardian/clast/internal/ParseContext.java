// SPDX-License-Identifier: Apache-2.0

package dev.gateguardian.clast.internal;

import dev.gateguardian.clast.TopLevelFilter;
import dev.gateguardian.clast.ast.SourceLocation;
import java.util.ArrayList;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * Per-parse state holding a fixed-capacity string deduplication cache, Clang-mirrored physical/presumed sticky location
 * state, and depth-indexed decoding frame pool.
 *
 * <p>String deduplication uses a fixed direct-mapped table rather than an unbounded map so streaming huge translation
 * units with arbitrary unique file paths or template spellings retains strictly bounded memory.
 */
final class ParseContext {
    static final int STRING_CACHE_SIZE = 4096;
    private static final int STRING_CACHE_MASK = STRING_CACHE_SIZE - 1;

    static final class DecodeFrame {
        final NodeBuffer buf = new NodeBuffer();
        boolean topLevelChild;
        int pathIndex;
        boolean pathFromArrayFiller;

        @Nullable
        String inheritedFile;

        boolean inChildArray;
        boolean activeArrayIsFiller;
        boolean readingArrayFillerFirst;
        boolean pruned;
        boolean topLevelDecided;
        int activeArrayCount;

        void init(
                boolean topLevelChild,
                int pathIndex,
                boolean pathFromArrayFiller,
                @Nullable String inheritedFile,
                boolean retainRaw) {
            this.topLevelChild = topLevelChild;
            this.pathIndex = pathIndex;
            this.pathFromArrayFiller = pathFromArrayFiller;
            this.inheritedFile = inheritedFile;
            this.inChildArray = false;
            this.activeArrayIsFiller = false;
            this.readingArrayFillerFirst = false;
            this.pruned = false;
            this.topLevelDecided = false;
            this.activeArrayCount = 0;
            this.buf.retainRaw = retainRaw;
        }

        void reset() {
            buf.reset();
            inheritedFile = null;
        }
    }

    final LocationReader.LocFrame scratchLoc = new LocationReader.LocFrame(LocationReader.Slot.ROOT);
    private final @Nullable String[] stringCache = new String[STRING_CACHE_SIZE];
    private final List<DecodeFrame> framePool = new ArrayList<>(64);
    private final ParseOptions options;

    private @Nullable String lastFile;
    private int lastLine = -1;
    private @Nullable String lastPresumedFile;
    private int lastPresumedLine = -1;

    ParseContext(ParseOptions options) {
        this.options = options;
    }

    String intern(String value) {
        int h = value.hashCode();
        int slot = (h ^ (h >>> 16)) & STRING_CACHE_MASK;
        String cached = stringCache[slot];
        if (cached != null && cached.equals(value)) {
            return cached;
        }
        stringCache[slot] = value;
        return value;
    }

    int stringCacheCountForTest() {
        int count = 0;
        for (String entry : stringCache) {
            if (entry != null) {
                count++;
            }
        }
        return count;
    }

    @Nullable
    String currentFile() {
        return lastPresumedFile != null ? lastPresumedFile : lastFile;
    }

    @Nullable
    String currentFilterFile() {
        return options.filterByPhysicalFile() ? lastFile : currentFile();
    }

    /**
     * Updates Clang-mirrored physical/presumed sticky location state without allocating a {@link SourceLocation}.
     */
    void trackBareLocation(
            @Nullable String explicitFile,
            int explicitLine,
            @Nullable String explicitPresumedFile,
            int explicitPresumedLine) {
        String normFile = normalizeString(explicitFile);
        String normPresumedFile = normalizeString(explicitPresumedFile);

        boolean fileChanged = normFile != null && !normFile.equals(lastFile);
        String physFile = normFile != null ? normFile : lastFile;
        int physLine = explicitLine >= 0 ? explicitLine : (fileChanged ? -1 : lastLine);

        String presFile;
        if (normPresumedFile != null) {
            presFile = normPresumedFile;
        } else if (normFile != null) {
            presFile = null;
        } else {
            presFile = lastPresumedFile;
        }
        if (presFile != null && presFile.equals(physFile)) {
            presFile = null;
        }

        int presLine;
        if (explicitPresumedLine >= 0) {
            presLine = explicitPresumedLine;
        } else if (normFile != null || explicitLine >= 0) {
            presLine = -1;
        } else {
            presLine = lastPresumedLine;
        }
        if (presLine >= 0 && presLine == physLine) {
            presLine = -1;
        }

        lastFile = physFile;
        lastLine = physLine;
        lastPresumedFile = presFile;
        lastPresumedLine = presLine;
    }

    /**
     * Resolves a bare {@code loc} object using the exact delta-compression rules of Clang's {@code
     * JSONNodeDumper::writeBareSourceLocation} (separating physical {@code file}/{@code line} from logical {@code
     * presumedFile}/{@code presumedLine}).
     */
    SourceLocation.Bare resolveBareLocation(
            @Nullable String explicitFile,
            int explicitLine,
            int col,
            int offset,
            int tokLen,
            @Nullable String explicitPresumedFile,
            int explicitPresumedLine) {
        trackBareLocation(explicitFile, explicitLine, explicitPresumedFile, explicitPresumedLine);
        return new SourceLocation.Bare(lastFile, lastLine, col, offset, tokLen, lastPresumedFile, lastPresumedLine);
    }

    private @Nullable String normalizeString(@Nullable String s) {
        return s == null || s.isEmpty() ? null : intern(s);
    }

    TopLevelFilter topLevelFilter() {
        return options.topLevelFilter();
    }

    boolean skipImplicit() {
        return options.skipImplicit();
    }

    boolean retainRawAttributes() {
        return options.retainRawAttributes();
    }

    boolean filterByPhysicalFile() {
        return options.filterByPhysicalFile();
    }

    DecodeFrame acquireFrame(
            int depth,
            boolean topLevelChild,
            int pathIndex,
            boolean pathFromArrayFiller,
            @Nullable String inheritedFile) {
        DecodeFrame frame;
        if (depth < framePool.size()) {
            frame = framePool.get(depth);
        } else {
            frame = new DecodeFrame();
            framePool.add(frame);
        }
        frame.init(topLevelChild, pathIndex, pathFromArrayFiller, inheritedFile, options.retainRawAttributes());
        return frame;
    }

    DecodeFrame frameAt(int depth) {
        return framePool.get(depth);
    }
}
