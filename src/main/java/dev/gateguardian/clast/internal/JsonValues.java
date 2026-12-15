// SPDX-License-Identifier: Apache-2.0

package dev.gateguardian.clast.internal;

import dev.gateguardian.clast.ast.AccessSpecifier;
import dev.gateguardian.clast.ast.BaseSpecifier;
import dev.gateguardian.clast.ast.JsonNull;
import dev.gateguardian.clast.ast.NodeRef;
import dev.gateguardian.clast.ast.StorageClass;
import dev.gateguardian.clast.type.QualType;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.jspecify.annotations.Nullable;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.core.exc.InputCoercionException;

/** Jackson 3.x helpers for reading structured Clang JSON fields, raw values, and location-tracking skips. */
final class JsonValues {
    private JsonValues() {}

    static QualType readQualType(JsonParser parser, ParseContext ctx) {
        String qual = "";
        String desugared = null;
        long aliasDeclId = 0L;
        while (parser.nextToken() == JsonToken.PROPERTY_NAME) {
            String key = parser.currentName();
            JsonToken t = parser.nextToken();
            if ("qualType".equals(key) && t == JsonToken.VALUE_STRING) {
                qual = ctx.intern(parser.getString());
            } else if ("desugaredQualType".equals(key) && t == JsonToken.VALUE_STRING) {
                desugared = ctx.intern(parser.getString());
            } else if ("typeAliasDeclId".equals(key) && t == JsonToken.VALUE_STRING) {
                aliasDeclId = HexIdParser.parse(parser);
            } else {
                skipValue(parser);
            }
        }
        return new QualType(qual, desugared, aliasDeclId);
    }

    static NodeRef readNodeRef(JsonParser parser, ParseContext ctx) {
        long id = 0L;
        String kind = "";
        String name = null;
        QualType type = null;
        while (parser.nextToken() == JsonToken.PROPERTY_NAME) {
            String key = parser.currentName();
            JsonToken t = parser.nextToken();
            switch (key) {
                case "id" -> {
                    if (t == JsonToken.VALUE_STRING) {
                        id = HexIdParser.parse(parser);
                    } else {
                        skipValue(parser);
                    }
                }
                case "kind" -> {
                    if (t == JsonToken.VALUE_STRING) {
                        kind = ctx.intern(parser.getString());
                    } else {
                        skipValue(parser);
                    }
                }
                case "name" -> {
                    if (t == JsonToken.VALUE_STRING) {
                        name = parser.getString();
                    } else {
                        skipValue(parser);
                    }
                }
                case "type" -> {
                    if (t == JsonToken.START_OBJECT) {
                        type = readQualType(parser, ctx);
                    } else {
                        skipValue(parser);
                    }
                }
                default -> skipValue(parser);
            }
        }
        return new NodeRef(id, kind, name, type);
    }

    static List<BaseSpecifier> readBases(JsonParser parser, ParseContext ctx) {
        List<BaseSpecifier> list = new ArrayList<>(2);
        JsonToken elem;
        while ((elem = parser.nextToken()) != JsonToken.END_ARRAY) {
            if (elem != JsonToken.START_OBJECT) {
                skipValue(parser);
                continue;
            }
            AccessSpecifier access = AccessSpecifier.NONE;
            boolean isVirtual = false;
            QualType type = null;
            while (parser.nextToken() == JsonToken.PROPERTY_NAME) {
                String key = parser.currentName();
                JsonToken t = parser.nextToken();
                if ("access".equals(key) && t == JsonToken.VALUE_STRING) {
                    access = parseAccess(parser.getString());
                } else if ("isVirtual".equals(key) && (t == JsonToken.VALUE_TRUE || t == JsonToken.VALUE_FALSE)) {
                    isVirtual = t == JsonToken.VALUE_TRUE;
                } else if ("type".equals(key) && t == JsonToken.START_OBJECT) {
                    type = readQualType(parser, ctx);
                } else {
                    skipValue(parser);
                }
            }
            if (type != null) {
                list.add(new BaseSpecifier(access, isVirtual, type));
            }
        }
        return list;
    }

    static List<String> readStringList(JsonParser parser, ParseContext ctx, boolean intern) {
        List<String> list = new ArrayList<>(4);
        JsonToken elem;
        while ((elem = parser.nextToken()) != JsonToken.END_ARRAY) {
            if (elem == JsonToken.VALUE_STRING) {
                String s = parser.getString();
                list.add(intern ? ctx.intern(s) : s);
            } else {
                skipValue(parser);
            }
        }
        return list;
    }

    static List<Integer> readIntList(JsonParser parser) {
        List<Integer> list = new ArrayList<>(4);
        JsonToken elem;
        while ((elem = parser.nextToken()) != JsonToken.END_ARRAY) {
            if (elem == JsonToken.VALUE_NUMBER_INT) {
                try {
                    list.add(parser.getIntValue());
                } catch (InputCoercionException ignored) {
                    // Omit out-of-int-range values from typed int lists (only retained in rawAttributes when
                    // retainRawAttributes is enabled).
                }
            } else {
                skipValue(parser);
            }
        }
        return list;
    }

    static List<Integer> extractInts(List<?> rawList) {
        if (rawList.isEmpty()) {
            return List.of();
        }
        List<Integer> list = new ArrayList<>(rawList.size());
        for (Object item : rawList) {
            if (item instanceof Long l && l >= Integer.MIN_VALUE && l <= Integer.MAX_VALUE) {
                list.add(l.intValue());
            }
        }
        return list;
    }

    static List<NodeRef> readNodeRefList(JsonParser parser, ParseContext ctx) {
        List<NodeRef> list = new ArrayList<>(2);
        JsonToken elem;
        while ((elem = parser.nextToken()) != JsonToken.END_ARRAY) {
            if (elem == JsonToken.START_OBJECT) {
                list.add(readNodeRef(parser, ctx));
            } else {
                skipValue(parser);
            }
        }
        return list;
    }

    static List<QualType> readQualTypeList(JsonParser parser, ParseContext ctx) {
        List<QualType> list = new ArrayList<>(2);
        JsonToken elem;
        while ((elem = parser.nextToken()) != JsonToken.END_ARRAY) {
            if (elem == JsonToken.START_OBJECT) {
                list.add(readQualType(parser, ctx));
            } else {
                skipValue(parser);
            }
        }
        return list;
    }

    private enum LocMode {
        UNTRACKED,
        NODE_CONTAINER,
        RANGE,
        LOC,
    }

    private sealed interface RawFrame {
        @Nullable
        String parentKey();

        final class Obj implements RawFrame {
            final Map<String, Object> map = new LinkedHashMap<>();
            final @Nullable String parentKey;
            final LocMode locMode;
            boolean hasChildMacro;
            boolean hasBareKey;

            @Nullable
            String file;

            @Nullable
            String presumedFile;

            int line = -1;
            int presumedLine = -1;

            Obj(@Nullable String parentKey, LocMode locMode) {
                this.parentKey = parentKey;
                this.locMode = locMode;
            }

            @Override
            public @Nullable String parentKey() {
                return parentKey;
            }
        }

        final class Arr implements RawFrame {
            final List<Object> list = new ArrayList<>();
            final @Nullable String parentKey;
            final boolean trackElements;

            Arr(@Nullable String parentKey, boolean trackElements) {
                this.parentKey = parentKey;
                this.trackElements = trackElements;
            }

            @Override
            public @Nullable String parentKey() {
                return parentKey;
            }
        }
    }

    static @Nullable Object readRawValue(JsonParser parser, ParseContext ctx) {
        return readRawValue(parser, ctx, false);
    }

    static @Nullable Object readRawValue(JsonParser parser, ParseContext ctx, boolean trackLocations) {
        JsonToken rootType = parser.currentToken();
        if (rootType == null) {
            return null;
        }
        switch (rootType) {
            case VALUE_STRING -> {
                return parser.getString();
            }
            case VALUE_NUMBER_INT -> {
                return readRawIntegral(parser);
            }
            case VALUE_NUMBER_FLOAT -> {
                return parser.getDoubleValue();
            }
            case VALUE_TRUE -> {
                return true;
            }
            case VALUE_FALSE -> {
                return false;
            }
            case VALUE_NULL -> {
                return JsonNull.INSTANCE;
            }
            case START_OBJECT, START_ARRAY -> {}
            default -> {
                return null;
            }
        }

        Deque<RawFrame> stack = new ArrayDeque<>();
        if (rootType == JsonToken.START_OBJECT) {
            stack.push(new RawFrame.Obj(null, trackLocations ? LocMode.NODE_CONTAINER : LocMode.UNTRACKED));
        } else {
            stack.push(new RawFrame.Arr(null, trackLocations));
        }

        while (!stack.isEmpty()) {
            RawFrame top = stack.peek();
            JsonToken t = parser.nextToken();
            if (t == JsonToken.END_OBJECT || t == JsonToken.END_ARRAY || t == null) {
                stack.pop();
                if (top instanceof RawFrame.Obj obj && obj.locMode == LocMode.LOC) {
                    boolean builtNonNull = obj.hasChildMacro || obj.hasBareKey;
                    if (!obj.hasChildMacro && obj.hasBareKey) {
                        ctx.trackBareLocation(obj.file, obj.line, obj.presumedFile, obj.presumedLine);
                    }
                    if (!stack.isEmpty()
                            && builtNonNull
                            && stack.peek() instanceof RawFrame.Obj parentObj
                            && parentObj.locMode == LocMode.LOC) {
                        parentObj.hasChildMacro = true;
                    }
                }
                Object frozen = switch (top) {
                    case RawFrame.Obj obj -> obj.map.isEmpty() ? Map.of() : Collections.unmodifiableMap(obj.map);
                    case RawFrame.Arr arr -> List.copyOf(arr.list);
                };
                if (stack.isEmpty()) {
                    return frozen;
                }
                addRawScalar(stack.peek(), top.parentKey(), frozen);
                continue;
            }

            String key = null;
            if (top instanceof RawFrame.Obj) {
                key = parser.currentName();
                t = parser.nextToken();
            }
            switch (t) {
                case START_OBJECT -> {
                    LocMode childMode = childObjectLocMode(top, key);
                    stack.push(new RawFrame.Obj(key, childMode));
                }
                case START_ARRAY -> {
                    boolean childTrack = childArrayTrackElements(top, key);
                    stack.push(new RawFrame.Arr(key, childTrack));
                }
                case VALUE_STRING -> {
                    String s = parser.getString();
                    if (top instanceof RawFrame.Obj obj && obj.locMode == LocMode.LOC && key != null) {
                        if ("file".equals(key)) {
                            obj.hasBareKey = true;
                            obj.file = s;
                        } else if ("presumedFile".equals(key)) {
                            obj.hasBareKey = true;
                            obj.presumedFile = s;
                        }
                    }
                    addRawScalar(top, key, s);
                }
                case VALUE_NUMBER_INT -> {
                    Number n = readRawIntegral(parser);
                    if (top instanceof RawFrame.Obj obj && obj.locMode == LocMode.LOC && key != null) {
                        if ("line".equals(key)) {
                            obj.hasBareKey = true;
                            if (n instanceof Long l && l >= Integer.MIN_VALUE && l <= Integer.MAX_VALUE) {
                                obj.line = l.intValue();
                            }
                        } else if ("presumedLine".equals(key)) {
                            obj.hasBareKey = true;
                            if (n instanceof Long l && l >= Integer.MIN_VALUE && l <= Integer.MAX_VALUE) {
                                obj.presumedLine = l.intValue();
                            }
                        } else if ("col".equals(key) || "offset".equals(key) || "tokLen".equals(key)) {
                            obj.hasBareKey = true;
                        }
                    }
                    addRawScalar(top, key, n);
                }
                case VALUE_NUMBER_FLOAT -> addRawScalar(top, key, parser.getDoubleValue());
                case VALUE_TRUE -> {
                    recordRawLocScalarPresence(top, key);
                    addRawScalar(top, key, true);
                }
                case VALUE_FALSE -> {
                    recordRawLocScalarPresence(top, key);
                    addRawScalar(top, key, false);
                }
                case VALUE_NULL -> {
                    recordRawLocScalarPresence(top, key);
                    addRawScalar(top, key, JsonNull.INSTANCE);
                }
                default -> {}
            }
        }
        return null;
    }

    private static LocMode childObjectLocMode(RawFrame parent, @Nullable String key) {
        return switch (parent) {
            case RawFrame.Arr arr -> arr.trackElements ? LocMode.NODE_CONTAINER : LocMode.UNTRACKED;
            case RawFrame.Obj obj -> {
                if (key == null) {
                    yield LocMode.UNTRACKED;
                }
                yield switch (obj.locMode) {
                    case NODE_CONTAINER -> {
                        if ("loc".equals(key) || FieldDecoder.isLocationKey(key)) {
                            yield LocMode.LOC;
                        }
                        if ("range".equals(key)) {
                            yield LocMode.RANGE;
                        }
                        if (FieldDecoder.isLocationContainerKey(key)) {
                            yield LocMode.NODE_CONTAINER;
                        }
                        yield LocMode.UNTRACKED;
                    }
                    case RANGE -> ("begin".equals(key) || "end".equals(key)) ? LocMode.LOC : LocMode.UNTRACKED;
                    case LOC ->
                        ("expansionLoc".equals(key) || "spellingLoc".equals(key)) ? LocMode.LOC : LocMode.UNTRACKED;
                    default -> LocMode.UNTRACKED;
                };
            }
        };
    }

    private static boolean childArrayTrackElements(RawFrame parent, @Nullable String key) {
        return parent instanceof RawFrame.Obj obj
                && obj.locMode == LocMode.NODE_CONTAINER
                && key != null
                && ("inner".equals(key) || "array_filler".equals(key) || FieldDecoder.isLocationContainerKey(key));
    }

    private static void recordRawLocScalarPresence(RawFrame top, @Nullable String key) {
        if (top instanceof RawFrame.Obj obj && obj.locMode == LocMode.LOC && key != null) {
            switch (key) {
                case "file", "presumedFile", "line", "presumedLine", "col", "offset", "tokLen" -> obj.hasBareKey = true;
                default -> {}
            }
        }
    }

    private static Number readRawIntegral(JsonParser parser) {
        try {
            return parser.getLongValue();
        } catch (InputCoercionException ignored) {
            return parser.getBigIntegerValue();
        }
    }

    private static void addRawScalar(RawFrame container, @Nullable String key, Object value) {
        switch (container) {
            case RawFrame.Obj obj -> obj.map.put(Objects.requireNonNull(key), value);
            case RawFrame.Arr arr -> arr.list.add(value);
        }
    }

    static void skipValue(JsonParser parser) {
        JsonToken t = parser.currentToken();
        if (t == JsonToken.START_OBJECT || t == JsonToken.START_ARRAY) {
            parser.skipChildren();
        }
    }

    /**
     * Skips a pruned top-level JSON AST node/array or location-carrying container iteratively while walking only
     * AST-like node objects and tracked child containers ({@code inner}, {@code array_filler}, and schema-derived
     * {@link FieldDecoder#isLocationContainerKey(String)} keys) so sticky location state matches the non-pruned path.
     */
    static void skipAndTrackLocations(JsonParser parser, ParseContext ctx) {
        JsonToken initial = parser.currentToken();
        if (initial != JsonToken.START_OBJECT && initial != JsonToken.START_ARRAY) {
            return;
        }
        long bits = initial == JsonToken.START_OBJECT ? 1L : 0L;
        int depth = 1;
        long[] overflow = null;
        while (depth > 0) {
            int topIdx = depth - 1;
            boolean inAstNodeObject = topIdx < 64
                    ? ((bits >>> topIdx) & 1L) != 0L
                    : overflow != null && ((overflow[(topIdx - 64) >>> 6] >>> ((topIdx - 64) & 63)) & 1L) != 0L;
            JsonToken t = parser.nextToken();
            if (t == null) {
                return;
            }
            if (inAstNodeObject) {
                if (t == JsonToken.END_OBJECT) {
                    depth--;
                } else if (t == JsonToken.PROPERTY_NAME) {
                    String key = parser.currentName();
                    JsonToken child = parser.nextToken();
                    if (child == JsonToken.START_OBJECT) {
                        if ("loc".equals(key) || FieldDecoder.isLocationKey(key)) {
                            LocationReader.skipAndTrackLocation(parser, ctx);
                        } else if ("range".equals(key)) {
                            LocationReader.skipAndTrackRange(parser, ctx);
                        } else if (FieldDecoder.isLocationContainerKey(key)) {
                            if (depth < 64) {
                                bits |= (1L << depth);
                            } else {
                                int off = depth - 64;
                                int word = off >>> 6;
                                overflow = ensureWordCapacity(overflow, word);
                                overflow[word] |= (1L << (off & 63));
                            }
                            depth++;
                        } else {
                            skipValue(parser);
                        }
                    } else if (child == JsonToken.START_ARRAY) {
                        if ("inner".equals(key)
                                || "array_filler".equals(key)
                                || FieldDecoder.isLocationContainerKey(key)) {
                            if (depth < 64) {
                                bits &= ~(1L << depth);
                            } else {
                                int off = depth - 64;
                                int word = off >>> 6;
                                overflow = ensureWordCapacity(overflow, word);
                                overflow[word] &= ~(1L << (off & 63));
                            }
                            depth++;
                        } else {
                            skipValue(parser);
                        }
                    }
                }
            } else {
                if (t == JsonToken.END_ARRAY) {
                    depth--;
                } else if (t == JsonToken.START_OBJECT) {
                    if (depth < 64) {
                        bits |= (1L << depth);
                    } else {
                        int off = depth - 64;
                        int word = off >>> 6;
                        overflow = ensureWordCapacity(overflow, word);
                        overflow[word] |= (1L << (off & 63));
                    }
                    depth++;
                } else if (t == JsonToken.START_ARRAY) {
                    skipValue(parser);
                }
            }
        }
    }

    private static long[] ensureWordCapacity(long @Nullable [] arr, int wordIdx) {
        if (arr == null) {
            return new long[Math.max(4, wordIdx + 1)];
        }
        if (wordIdx >= arr.length) {
            return Arrays.copyOf(arr, Math.max(arr.length << 1, wordIdx + 1));
        }
        return arr;
    }

    static StorageClass parseStorageClass(@Nullable String raw) {
        if (raw == null) {
            return StorageClass.NONE;
        }
        return switch (raw) {
            case "extern" -> StorageClass.EXTERN;
            case "static" -> StorageClass.STATIC;
            case "register" -> StorageClass.REGISTER;
            case "auto" -> StorageClass.AUTO;
            default -> StorageClass.NONE;
        };
    }

    static AccessSpecifier parseAccess(@Nullable String raw) {
        if (raw == null) {
            return AccessSpecifier.NONE;
        }
        return switch (raw) {
            case "public" -> AccessSpecifier.PUBLIC;
            case "protected" -> AccessSpecifier.PROTECTED;
            case "private" -> AccessSpecifier.PRIVATE;
            default -> AccessSpecifier.NONE;
        };
    }
}
