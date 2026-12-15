// SPDX-License-Identifier: Apache-2.0

package dev.gateguardian.clast.internal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.gateguardian.clast.ast.AstNode;
import dev.gateguardian.clast.ast.DeclNode;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.core.ObjectReadContext;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.core.util.JsonParserDelegate;

class ParseContextTest {
    @Test
    void keepsStringDeduplicationCacheStrictlyBoundedAcrossStreamingManyUniquePathsAndTypes() {
        ParseContext ctx = new ParseContext(ParseOptions.DEFAULT);
        for (int i = 0; i < 20_000; i++) {
            ctx.resolveBareLocation("/tmp/file_" + i + ".c", i + 1, 1, -1, -1, null, -1);
            ctx.intern("struct UniqueType_" + i + " *");
        }
        int cached = ctx.stringCacheCountForTest();
        assertTrue(cached > 0 && cached <= ParseContext.STRING_CACHE_SIZE, "cached=" + cached);

        StringBuilder json = new StringBuilder(20_000 * 110);
        json.append("{\"id\":\"0x1\",\"kind\":\"TranslationUnitDecl\",\"inner\":[");
        for (int i = 0; i < 5_000; i++) {
            if (i > 0) {
                json.append(',');
            }
            json.append("{\"id\":\"0x")
                    .append(Integer.toHexString(i + 2))
                    .append("\",\"kind\":\"VarDecl\",\"loc\":{\"file\":\"/tmp/stream_")
                    .append(i)
                    .append(".c\",\"line\":1,\"col\":1},\"name\":\"v_")
                    .append(i)
                    .append("\",\"type\":{\"qualType\":\"struct S_")
                    .append(i)
                    .append("\"}}");
        }
        json.append("]}");

        AtomicInteger count = new AtomicInteger();
        try (AstDecoder decoder = AstDecoder.open(json.toString(), ParseOptions.DEFAULT);
                Stream<AstNode> stream = AstStream.open(decoder)) {
            stream.map(DeclNode.VarDecl.class::cast).forEach(v -> {
                assertNotNull(Objects.requireNonNull(v.loc()).effectiveFile());
                assertEquals("struct S_" + count.getAndIncrement(), v.type().qualType());
            });
        }
        assertEquals(5_000, count.get());
    }

    @Test
    void fallsBackToGetStringWhenHexIdParserHasNullStringCharacters() {
        JsonFactory factory = new JsonFactory();
        try (JsonParser base = factory.createParser(ObjectReadContext.empty(), "\"0x12ab\"");
                JsonParser delegate = new JsonParserDelegate(base) {
                    @Override
                    public char[] getStringCharacters() {
                        return null;
                    }
                }) {
            assertEquals(JsonToken.VALUE_STRING, delegate.nextToken());
            assertEquals(0x12abL, HexIdParser.parse(delegate));
        }

        try (JsonParser base = factory.createParser(ObjectReadContext.empty(), "\"0x12ab\"");
                JsonParser nullBoth = new JsonParserDelegate(base) {
                    @Override
                    public char[] getStringCharacters() {
                        return null;
                    }

                    @Override
                    public String getString() {
                        return null;
                    }
                }) {
            assertEquals(JsonToken.VALUE_STRING, nullBoth.nextToken());
            assertEquals(0L, HexIdParser.parse(nullBoth));
        }
    }
}
