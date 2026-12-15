// SPDX-License-Identifier: Apache-2.0

package dev.gateguardian.clast.internal;

import dev.gateguardian.clast.ast.SourceLocation;
import dev.gateguardian.clast.ast.SourceRange;
import java.util.ArrayDeque;
import java.util.Deque;
import org.jspecify.annotations.Nullable;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;

/**
 * Iterative, stack-safe reader and zero-allocation sticky-state tracker for Clang {@code loc} and {@code range}
 * objects separating physical and presumed coordinates.
 */
final class LocationReader {
    private LocationReader() {}

    enum Slot {
        ROOT,
        EXPANSION,
        SPELLING,
    }

    static final class LocFrame {
        final Slot parentSlot;
        boolean hasBareKey;
        boolean hasChildMacro;

        @Nullable
        String file;

        @Nullable
        String presumedFile;

        int line = -1;
        int presumedLine = -1;
        int col = -1;
        int offset = -1;
        int tokLen = -1;

        @Nullable
        SourceLocation expLoc;

        @Nullable
        SourceLocation spellLoc;

        LocFrame(Slot parentSlot) {
            this.parentSlot = parentSlot;
        }

        void reset() {
            hasBareKey = false;
            hasChildMacro = false;
            file = null;
            presumedFile = null;
            line = -1;
            presumedLine = -1;
            col = -1;
            offset = -1;
            tokLen = -1;
            expLoc = null;
            spellLoc = null;
        }
    }

    static @Nullable SourceLocation readLocation(JsonParser parser, ParseContext ctx) {
        return processLocation(parser, ctx, true);
    }

    static void skipAndTrackLocation(JsonParser parser, ParseContext ctx) {
        processLocation(parser, ctx, false);
    }

    private static @Nullable SourceLocation processLocation(JsonParser parser, ParseContext ctx, boolean buildModel) {
        LocFrame root = ctx.scratchLoc;
        root.reset();
        while (parser.nextToken() == JsonToken.PROPERTY_NAME) {
            Slot childSlot = readLocProperty(parser, root, buildModel);
            if (childSlot != null) {
                return processMacroLocation(parser, ctx, root, childSlot, buildModel);
            }
        }
        SourceLocation built = root.hasBareKey ? finishFrame(root, ctx, buildModel) : null;
        root.reset();
        return built;
    }

    private static @Nullable SourceLocation processMacroLocation(
            JsonParser parser, ParseContext ctx, LocFrame root, Slot firstChildSlot, boolean buildModel) {
        try {
            Deque<LocFrame> stack = new ArrayDeque<>(4);
            stack.push(root);
            stack.push(new LocFrame(firstChildSlot));

            while (!stack.isEmpty()) {
                LocFrame f = stack.peek();
                JsonToken token = parser.nextToken();
                if (token == JsonToken.PROPERTY_NAME) {
                    Slot childSlot = readLocProperty(parser, f, buildModel);
                    if (childSlot != null) {
                        stack.push(new LocFrame(childSlot));
                    }
                } else {
                    stack.pop();
                    boolean builtNonNull = f.hasChildMacro || f.hasBareKey;
                    SourceLocation built = null;
                    if (f.expLoc != null || f.spellLoc != null) {
                        built = new SourceLocation.Macro(f.expLoc, f.spellLoc);
                    } else if (!f.hasChildMacro && f.hasBareKey) {
                        built = finishFrame(f, ctx, buildModel);
                    }
                    if (stack.isEmpty()) {
                        return built;
                    }
                    LocFrame parent = stack.peek();
                    if (builtNonNull) {
                        parent.hasChildMacro = true;
                    }
                    if (buildModel) {
                        if (f.parentSlot == Slot.EXPANSION) {
                            parent.expLoc = built;
                        } else {
                            parent.spellLoc = built;
                        }
                    }
                }
            }
            return null;
        } finally {
            root.reset();
        }
    }

    private static @Nullable Slot readLocProperty(JsonParser parser, LocFrame f, boolean captureDetails) {
        String key = parser.currentName();
        JsonToken t = parser.nextToken();
        switch (key) {
            case "file" -> {
                f.hasBareKey = true;
                if (t == JsonToken.VALUE_STRING) {
                    f.file = parser.getString();
                } else {
                    JsonValues.skipValue(parser);
                }
            }
            case "presumedFile" -> {
                f.hasBareKey = true;
                if (t == JsonToken.VALUE_STRING) {
                    f.presumedFile = parser.getString();
                } else {
                    JsonValues.skipValue(parser);
                }
            }
            case "line" -> {
                f.hasBareKey = true;
                if (t == JsonToken.VALUE_NUMBER_INT) {
                    f.line = parser.getIntValue();
                } else {
                    JsonValues.skipValue(parser);
                }
            }
            case "presumedLine" -> {
                f.hasBareKey = true;
                if (t == JsonToken.VALUE_NUMBER_INT) {
                    f.presumedLine = parser.getIntValue();
                } else {
                    JsonValues.skipValue(parser);
                }
            }
            case "col", "offset", "tokLen" -> {
                f.hasBareKey = true;
                if (captureDetails && t == JsonToken.VALUE_NUMBER_INT) {
                    int val = parser.getIntValue();
                    switch (key) {
                        case "col" -> f.col = val;
                        case "offset" -> f.offset = val;
                        default -> f.tokLen = val;
                    }
                } else {
                    JsonValues.skipValue(parser);
                }
            }
            case "expansionLoc" -> {
                if (t == JsonToken.START_OBJECT) {
                    return Slot.EXPANSION;
                }
                JsonValues.skipValue(parser);
            }
            case "spellingLoc" -> {
                if (t == JsonToken.START_OBJECT) {
                    return Slot.SPELLING;
                }
                JsonValues.skipValue(parser);
            }
            default -> JsonValues.skipValue(parser);
        }
        return null;
    }

    private static @Nullable SourceLocation finishFrame(LocFrame f, ParseContext ctx, boolean buildModel) {
        if (buildModel) {
            return ctx.resolveBareLocation(f.file, f.line, f.col, f.offset, f.tokLen, f.presumedFile, f.presumedLine);
        }
        ctx.trackBareLocation(f.file, f.line, f.presumedFile, f.presumedLine);
        return null;
    }

    static void skipAndTrackRange(JsonParser parser, ParseContext ctx) {
        while (parser.nextToken() == JsonToken.PROPERTY_NAME) {
            String key = parser.currentName();
            JsonToken t = parser.nextToken();
            if (("begin".equals(key) || "end".equals(key)) && t == JsonToken.START_OBJECT) {
                skipAndTrackLocation(parser, ctx);
            } else {
                JsonValues.skipValue(parser);
            }
        }
    }

    static @Nullable SourceRange readRange(JsonParser parser, ParseContext ctx) {
        SourceLocation begin = null;
        SourceLocation end = null;
        while (parser.nextToken() == JsonToken.PROPERTY_NAME) {
            String key = parser.currentName();
            JsonToken t = parser.nextToken();
            if ("begin".equals(key) && t == JsonToken.START_OBJECT) {
                begin = readLocation(parser, ctx);
            } else if ("end".equals(key) && t == JsonToken.START_OBJECT) {
                end = readLocation(parser, ctx);
            } else {
                JsonValues.skipValue(parser);
            }
        }
        if (begin == null && end == null) {
            return null;
        }
        return new SourceRange(begin, end);
    }
}
