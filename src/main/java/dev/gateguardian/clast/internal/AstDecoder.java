// SPDX-License-Identifier: Apache-2.0

package dev.gateguardian.clast.internal;

import dev.gateguardian.clast.AstParseException;
import dev.gateguardian.clast.AstParseException.ErrorKind;
import dev.gateguardian.clast.ast.AstNode;
import dev.gateguardian.clast.ast.DeclNode;
import dev.gateguardian.clast.ast.NullNode;
import dev.gateguardian.clast.ast.SourceLocation;
import dev.gateguardian.clast.internal.ParseContext.DecodeFrame;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.Reader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;
import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.core.ObjectReadContext;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.TokenStreamLocation;
import tools.jackson.core.exc.JacksonIOException;
import tools.jackson.core.json.JsonFactory;

/**
 * Unified iterative pull-based Clang JSON AST decoder backing both full-document {@code parse()} and lazy top-level
 * {@code stream()}.
 */
public final class AstDecoder implements AutoCloseable {
    public static final int MAX_JSON_NESTING_DEPTH = 65_536;

    private static final JsonFactory JSON_FACTORY = JsonFactory.builder()
            .streamReadConstraints(StreamReadConstraints.builder()
                    .maxNestingDepth(MAX_JSON_NESTING_DEPTH)
                    .maxStringLength(Integer.MAX_VALUE)
                    .maxNumberLength(10_000)
                    .build())
            .disable(StreamReadFeature.AUTO_CLOSE_SOURCE)
            .build();

    private final JsonParser parser;
    private final ParseContext ctx;
    private final @Nullable Closeable ownedResource;
    private final NodeBuffer rootBuf = new NodeBuffer();

    private int decodeDepth;
    private boolean rootKindValid;
    private boolean inRootInnerArray;
    private int topLevelIndex;
    private boolean finished;
    private boolean closed;

    private AstDecoder(JsonParser parser, ParseContext ctx, @Nullable Closeable ownedResource) {
        this.parser = parser;
        this.ctx = ctx;
        this.ownedResource = ownedResource;
    }

    public static AstDecoder open(Path path, ParseOptions options) {
        InputStream in;
        try {
            in = Files.newInputStream(path);
        } catch (IOException e) {
            throw new AstParseException(
                    ErrorKind.IO, "Failed to open Clang AST JSON file " + path + ": " + e.getMessage(), -1, -1, "$", e);
        }
        return openInternal(() -> JSON_FACTORY.createParser(ObjectReadContext.empty(), in), in, options);
    }

    public static AstDecoder open(String json, ParseOptions options) {
        return openInternal(() -> JSON_FACTORY.createParser(ObjectReadContext.empty(), json), null, options);
    }

    public static AstDecoder open(InputStream input, ParseOptions options) {
        return openInternal(() -> JSON_FACTORY.createParser(ObjectReadContext.empty(), input), null, options);
    }

    public static AstDecoder open(Reader reader, ParseOptions options) {
        return openInternal(() -> JSON_FACTORY.createParser(ObjectReadContext.empty(), reader), null, options);
    }

    private static AstDecoder openInternal(
            Supplier<JsonParser> parserSupplier, @Nullable Closeable owned, ParseOptions options) {
        ParseContext ctx = new ParseContext(options);
        JsonParser parser = null;
        try {
            parser = parserSupplier.get();
            openRootObject(parser);
            return new AstDecoder(parser, ctx, owned);
        } catch (RuntimeException e) {
            closeQuietly(parser, owned);
            throw mapRuntimeFailure(e, "$");
        }
    }

    private static void openRootObject(JsonParser parser) {
        JsonToken first = parser.nextToken();
        if (first == null) {
            throw new AstParseException(ErrorKind.MALFORMED_JSON, "Empty Clang AST JSON input", 1, 1, "$", null);
        }
        if (first != JsonToken.START_OBJECT) {
            throw invalidAst("Expected root TranslationUnit JSON object, found " + first, "$");
        }
    }

    /** Decodes the entire document into a {@link DeclNode.TranslationUnitDecl} and verifies strict EOF. */
    public DeclNode.TranslationUnitDecl parseDocument() {
        try {
            AstNode child;
            while ((child = nextTopLevelInternal()) != null) {
                rootBuf.addInner(child);
            }
            AstNode rootNode = AstNodeBridge.create(rootBuf, ctx.retainRawAttributes());
            if (!(rootNode instanceof DeclNode.TranslationUnitDecl tu)) {
                throw invalidAst("Expected root TranslationUnitDecl, found " + rootNode.kind(), "$");
            }
            return tu;
        } finally {
            rootBuf.reset();
        }
    }

    /** Advances to and returns the next retained top-level node, or {@code null} when finished (after strict EOF). */
    public @Nullable AstNode nextTopLevel() {
        AstNode next = nextTopLevelInternal();
        if (next == null) {
            rootBuf.reset();
        }
        return next;
    }

    private @Nullable AstNode nextTopLevelInternal() {
        if (finished || closed) {
            return null;
        }
        try {
            while (true) {
                if (!inRootInnerArray) {
                    if (!advanceRootToInner()) {
                        finished = true;
                        return null;
                    }
                    inRootInnerArray = true;
                }
                while (true) {
                    JsonToken elem = parser.nextToken();
                    if (elem == JsonToken.END_ARRAY || elem == null) {
                        inRootInnerArray = false;
                        break;
                    }
                    if (elem != JsonToken.START_OBJECT) {
                        throw invalidAst(
                                "Expected declaration object in inner array, found " + elem,
                                "$.inner[" + topLevelIndex + "]");
                    }
                    int idx = topLevelIndex++;
                    ctx.acquireFrame(decodeDepth++, true, idx, false, ctx.currentFilterFile());
                    AstNode decoded = runDecodeLoop();
                    if (decoded != null) {
                        return decoded;
                    }
                }
            }
        } catch (RuntimeException e) {
            finished = true;
            String errPath = formatJsonPath();
            resetActiveFrames();
            throw mapRuntimeFailure(e, errPath);
        }
    }

    private boolean advanceRootToInner() {
        while (true) {
            JsonToken t = parser.nextToken();
            if (t == JsonToken.END_OBJECT || t == null) {
                if (!rootKindValid) {
                    throw invalidAst("Expected root kind TranslationUnitDecl, found <missing>", "$");
                }
                ensureEof();
                return false;
            }
            if (t == JsonToken.PROPERTY_NAME) {
                String key = parser.currentName();
                JsonToken val = parser.nextToken();
                if ("kind".equals(key)) {
                    validateRootKind(val);
                    rootKindValid = true;
                    rootBuf.hasNonIdKey = true;
                    rootBuf.kind = "TranslationUnitDecl";
                } else if ("inner".equals(key)) {
                    if (val != JsonToken.START_ARRAY) {
                        throw invalidAst("Expected array for TranslationUnitDecl.inner, found " + val, "$.inner");
                    }
                    return true;
                } else {
                    if (!"id".equals(key)) {
                        rootBuf.hasNonIdKey = true;
                    }
                    readField(key, val, rootBuf);
                }
            }
        }
    }

    private @Nullable AstNode runDecodeLoop() {
        while (decodeDepth > 0) {
            DecodeFrame frame = ctx.frameAt(decodeDepth - 1);
            if (frame.inChildArray) {
                JsonToken elem = parser.nextToken();
                if (elem == JsonToken.END_ARRAY || elem == null) {
                    frame.inChildArray = false;
                    frame.activeArrayIsFiller = false;
                    frame.readingArrayFillerFirst = false;
                } else if (elem == JsonToken.START_OBJECT) {
                    int childIdx = frame.activeArrayCount++;
                    ctx.acquireFrame(decodeDepth++, false, childIdx, frame.activeArrayIsFiller, null);
                } else {
                    int childIdx = frame.activeArrayCount;
                    String arrayName = frame.activeArrayIsFiller ? "array_filler" : "inner";
                    throw invalidAst(
                            "Expected node object in " + arrayName + " array, found " + elem,
                            formatJsonPath() + "." + arrayName + "[" + childIdx + "]");
                }
                continue;
            }

            JsonToken tok = parser.nextToken();
            if (tok == JsonToken.PROPERTY_NAME) {
                String key = parser.currentName();
                JsonToken val = parser.nextToken();
                if (!"id".equals(key)) {
                    frame.buf.hasNonIdKey = true;
                }
                if ("inner".equals(key) || "array_filler".equals(key)) {
                    if (val != JsonToken.START_ARRAY) {
                        throw invalidAst("Expected array for " + key, formatJsonPath() + "." + key);
                    }
                    boolean isFiller = "array_filler".equals(key);
                    if (frame.topLevelChild && shouldPruneTopLevelEarly(frame)) {
                        JsonValues.skipAndTrackLocations(parser, ctx);
                    } else {
                        frame.inChildArray = true;
                        frame.activeArrayIsFiller = isFiller;
                        frame.readingArrayFillerFirst = isFiller;
                        frame.activeArrayCount = 0;
                    }
                } else {
                    readField(key, val, frame.buf);
                }
            } else {
                decodeDepth--;
                if (frame.topLevelChild && !frame.pruned) {
                    if (ctx.skipImplicit() && frame.buf.isImplicit) {
                        frame.pruned = true;
                    } else if (!frame.topLevelDecided) {
                        frame.topLevelDecided = true;
                        if (!ctx.topLevelFilter().test(frame.buf.kind, effectiveFileOf(frame))) {
                            frame.pruned = true;
                        }
                    }
                }
                AstNode decoded = null;
                if (!frame.pruned) {
                    decoded = AstNodeBridge.create(frame.buf, ctx.retainRawAttributes());
                }
                frame.reset();
                if (decodeDepth > 0) {
                    if (decoded != null) {
                        DecodeFrame parent = ctx.frameAt(decodeDepth - 1);
                        if (parent.readingArrayFillerFirst) {
                            parent.readingArrayFillerFirst = false;
                            parent.buf.arrayFiller = decoded instanceof NullNode ? null : decoded;
                        } else {
                            parent.buf.addInner(decoded);
                        }
                    }
                } else {
                    return decoded;
                }
            }
        }
        return null;
    }

    private void readField(String key, JsonToken t, NodeBuffer buf) {
        switch (key) {
            case "id" -> {
                if (t == JsonToken.VALUE_STRING) {
                    buf.id = HexIdParser.parse(parser);
                } else {
                    JsonValues.skipValue(parser);
                }
            }
            case "kind" -> {
                if (t == JsonToken.VALUE_STRING) {
                    String kind = ctx.intern(parser.getString());
                    buf.kind = kind;
                    if (buf.retainRaw && AstNodeBridge.isKnownKind(kind)) {
                        buf.retainRaw = false;
                        if (buf.rawAttributes != null) {
                            buf.rawAttributes.clear();
                        }
                    }
                } else {
                    JsonValues.skipValue(parser);
                }
            }
            case "loc" -> {
                if (t == JsonToken.START_OBJECT) {
                    buf.loc = LocationReader.readLocation(parser, ctx);
                } else {
                    JsonValues.skipValue(parser);
                }
            }
            case "range" -> {
                if (t == JsonToken.START_OBJECT) {
                    buf.range = LocationReader.readRange(parser, ctx);
                } else {
                    JsonValues.skipValue(parser);
                }
            }
            case "isImplicit", "implicit" -> {
                if (t == JsonToken.VALUE_TRUE || t == JsonToken.VALUE_FALSE) {
                    buf.isImplicit = t == JsonToken.VALUE_TRUE;
                } else {
                    JsonValues.skipValue(parser);
                }
            }
            case "isInvalid" -> {
                if (t == JsonToken.VALUE_TRUE || t == JsonToken.VALUE_FALSE) {
                    buf.isInvalid = t == JsonToken.VALUE_TRUE;
                } else {
                    JsonValues.skipValue(parser);
                }
            }
            default -> FieldDecoder.readField(parser, key, buf, ctx);
        }
    }

    private boolean shouldPruneTopLevelEarly(DecodeFrame frame) {
        NodeBuffer buf = frame.buf;
        if (ctx.skipImplicit() && buf.isImplicit) {
            frame.topLevelDecided = true;
            frame.pruned = true;
            return true;
        }
        if (frame.topLevelDecided) {
            return frame.pruned;
        }
        // Only prune eagerly once the highest-priority source (explicit loc) is known so JSON key order cannot change
        // the decision relative to an end-of-object loc override.
        String locFile = locationFileOf(buf.loc, ctx.filterByPhysicalFile());
        if (buf.kind.isEmpty() || locFile == null) {
            return false;
        }
        frame.topLevelDecided = true;
        if (!ctx.topLevelFilter().test(buf.kind, locFile)) {
            frame.pruned = true;
            return true;
        }
        return false;
    }

    private void validateRootKind(JsonToken token) {
        if (token != JsonToken.VALUE_STRING) {
            throw invalidAst("Expected root kind TranslationUnitDecl, found " + token, "$.kind");
        }
        String kind = parser.getString();
        if (!"TranslationUnitDecl".equals(kind)) {
            throw invalidAst("Expected root kind TranslationUnitDecl, found " + kind, "$.kind");
        }
    }

    private void ensureEof() {
        if (parser.nextToken() != null) {
            TokenStreamLocation loc = parser.currentTokenLocation();
            throw new AstParseException(
                    ErrorKind.MALFORMED_JSON,
                    "Unexpected trailing content after root Clang AST JSON object",
                    loc != null ? loc.getLineNr() : -1,
                    loc != null ? loc.getColumnNr() : -1,
                    "$",
                    null);
        }
    }

    private static @Nullable String locationFileOf(@Nullable SourceLocation loc, boolean physical) {
        if (loc == null) {
            return null;
        }
        return physical ? loc.physicalFile() : loc.effectiveFile();
    }

    private @Nullable String effectiveFileOf(DecodeFrame frame) {
        NodeBuffer buf = frame.buf;
        boolean physical = ctx.filterByPhysicalFile();
        String locFile = locationFileOf(buf.loc, physical);
        if (locFile != null) {
            return locFile;
        }
        if (buf.range != null) {
            String rangeFile = locationFileOf(buf.range.begin(), physical);
            if (rangeFile != null) {
                return rangeFile;
            }
        }
        return frame.inheritedFile;
    }

    private void resetActiveFrames() {
        while (decodeDepth > 0) {
            ctx.frameAt(--decodeDepth).reset();
        }
    }

    boolean isClosed() {
        return closed;
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        Throwable firstError = null;
        try {
            parser.close();
        } catch (RuntimeException e) {
            firstError = e;
        }
        if (ownedResource != null) {
            try {
                ownedResource.close();
            } catch (IOException e) {
                if (firstError == null) {
                    firstError =
                            new AstParseException(ErrorKind.IO, "Failed to close Clang AST source", -1, -1, null, e);
                } else {
                    firstError.addSuppressed(e);
                }
            }
        }
        rootBuf.reset();
        resetActiveFrames();
        if (firstError != null) {
            throw mapRuntimeFailure(firstError, "$");
        }
    }

    private static void closeQuietly(@Nullable JsonParser parser, @Nullable Closeable owned) {
        if (parser != null) {
            try {
                parser.close();
            } catch (RuntimeException ignored) {
                // Preserve primary failure.
            }
        }
        if (owned != null) {
            try {
                owned.close();
            } catch (IOException ignored) {
                // Preserve primary failure.
            }
        }
    }

    private static AstParseException invalidAst(String message, String jsonPath) {
        return new AstParseException(ErrorKind.INVALID_AST, message, -1, -1, jsonPath, null);
    }

    private String formatJsonPath() {
        if (decodeDepth <= 0) {
            return "$";
        }
        StringBuilder sb = new StringBuilder("$");
        for (int i = 0; i < decodeDepth; i++) {
            DecodeFrame f = ctx.frameAt(i);
            if (f.pathIndex >= 0) {
                sb.append(f.pathFromArrayFiller ? ".array_filler[" : ".inner[")
                        .append(f.pathIndex)
                        .append(']');
            }
        }
        return sb.toString();
    }

    private static RuntimeException mapRuntimeFailure(Throwable e, String jsonPath) {
        switch (e) {
            case AstParseException ape -> {
                return ape;
            }
            case JacksonIOException jio -> {
                TokenStreamLocation loc = jio.getLocation();
                return new AstParseException(
                        ErrorKind.IO,
                        "I/O failure while reading Clang AST JSON: " + jio.getOriginalMessage(),
                        loc != null ? loc.getLineNr() : -1,
                        loc != null ? loc.getColumnNr() : -1,
                        jsonPath,
                        jio);
            }
            case JacksonException je -> {
                TokenStreamLocation loc = je.getLocation();
                int line = loc != null ? loc.getLineNr() : -1;
                int col = loc != null ? loc.getColumnNr() : -1;
                return new AstParseException(
                        ErrorKind.MALFORMED_JSON,
                        "Malformed Clang AST JSON at line "
                                + line
                                + ", column "
                                + col
                                + " ("
                                + jsonPath
                                + "): "
                                + je.getOriginalMessage(),
                        line,
                        col,
                        jsonPath,
                        je);
            }
            case RuntimeException re -> {
                return re;
            }
            default -> {}
        }
        return new AstParseException(ErrorKind.MALFORMED_JSON, String.valueOf(e.getMessage()), -1, -1, jsonPath, e);
    }
}
