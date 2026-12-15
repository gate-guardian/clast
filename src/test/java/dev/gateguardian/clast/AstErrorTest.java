// SPDX-License-Identifier: Apache-2.0

package dev.gateguardian.clast;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.gateguardian.clast.AstParseException.ErrorKind;
import dev.gateguardian.clast.ast.AstNode;
import dev.gateguardian.clast.internal.AstDecoder;
import java.io.IOException;
import java.io.Reader;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

class AstErrorTest {
    @Test
    void reportsStructuredParseExceptionsForIoMalformedJsonAndInvalidAst() {
        AstParseException malformed = assertThrows(
                AstParseException.class,
                () -> AstParser.DEFAULT.parse("{\"id\":\"0x1\",\"kind\":\"TranslationUnitDecl\",\"inner\":[{"));
        assertEquals(ErrorKind.MALFORMED_JSON, malformed.kind());
        assertTrue(malformed.line() >= 1);
        assertEquals("$.inner[0]", malformed.jsonPath());

        AstParseException invalidRoot = assertThrows(
                AstParseException.class, () -> AstParser.DEFAULT.parse("{\"id\":\"0x1\",\"kind\":\"FunctionDecl\"}"));
        assertEquals(ErrorKind.INVALID_AST, invalidRoot.kind());

        Reader brokenReader = new Reader() {
            @Override
            public int read(char[] cbuf, int off, int len) throws IOException {
                throw new IOException("read failed");
            }

            @Override
            public void close() {}
        };
        AstParseException ioEx = assertThrows(AstParseException.class, () -> AstParser.DEFAULT.parse(brokenReader));
        assertEquals(ErrorKind.IO, ioEx.kind());
    }

    @Test
    void enforcesConsistentValidationAcrossParseAndStream() {
        List<String> malformedCases = List.of(
                "",
                "{\"id\":\"0x1\",\"kind\":\"TranslationUnitDecl\",\"inner\":[]",
                "{\"id\":\"0x1\",\"kind\":\"TranslationUnitDecl\",\"inner\":[]} {}",
                "{\"id\":\"0x1\",\"kind\":\"TranslationUnitDecl\",\"inner\":[]}]",
                "{\"id\":\"0x1\",\"kind\":\"TranslationUnitDecl\",\"inner\":[]}, {}",
                "{\"id\":\"0x1\",\"kind\":\"TranslationUnitDecl\"} {}");
        for (String bad : malformedCases) {
            AstParseException parseEx = assertThrows(AstParseException.class, () -> AstParser.DEFAULT.parse(bad), bad);
            assertEquals(ErrorKind.MALFORMED_JSON, parseEx.kind(), bad);

            AstParseException streamEx = assertThrows(
                    AstParseException.class,
                    () -> {
                        try (Stream<AstNode> s = AstParser.DEFAULT.stream(bad)) {
                            s.forEach(n -> {});
                        }
                    },
                    bad);
            assertEquals(ErrorKind.MALFORMED_JSON, streamEx.kind(), bad);
        }

        List<String> invalidCases = List.of(
                "{\"id\":\"0x1\",\"inner\":[]}",
                "{\"id\":\"0x1\",\"inner\":[],\"kind\":\"FunctionDecl\"}",
                "{\"id\":\"0x1\",\"kind\":\"TranslationUnitDecl\",\"inner\":{}}",
                "{\"id\":\"0x1\",\"kind\":\"TranslationUnitDecl\",\"inner\":[7]}",
                "{\"id\":\"0x1\",\"kind\":\"TranslationUnitDecl\",\"inner\":[null]}",
                "{\"id\":\"0x1\",\"kind\":\"TranslationUnitDecl\",\"inner\":[{\"id\":\"0x2\",\"kind\":\"ForStmt\",\"inner\":[null,{},{},{},{\"kind\":\"BreakStmt\"}]}]}",
                "{\"id\":\"0x1\",\"kind\":\"TranslationUnitDecl\",\"inner\":[{\"id\":\"0x2\",\"kind\":\"InitListExpr\",\"array_filler\":[null]}]}",
                "{\"id\":\"0x1\",\"kind\":\"TranslationUnitDecl\",\"inner\":[{\"id\":\"0x2\",\"kind\":\"CompoundStmt\",\"inner\":{}}]}",
                "{\"id\":\"0x1\",\"kind\":\"TranslationUnitDecl\",\"inner\":[{\"id\":\"0x2\",\"kind\":\"CompoundStmt\",\"inner\":[7]}]}");
        for (String bad : invalidCases) {
            AstParseException parseEx = assertThrows(AstParseException.class, () -> AstParser.DEFAULT.parse(bad), bad);
            assertEquals(ErrorKind.INVALID_AST, parseEx.kind(), bad);

            AstParseException streamEx = assertThrows(
                    AstParseException.class,
                    () -> {
                        try (Stream<AstNode> s = AstParser.DEFAULT.stream(bad)) {
                            s.forEach(n -> {});
                        }
                    },
                    bad);
            assertEquals(ErrorKind.INVALID_AST, streamEx.kind(), bad);
        }
    }

    @Test
    void reportsAccurateJsonPathsForArrayFillerAndResetInnerIndices() {
        String directFillerBad =
                "{\"id\":\"0x1\",\"kind\":\"TranslationUnitDecl\",\"inner\":[{\"id\":\"0x2\",\"kind\":\"InitListExpr\",\"array_filler\":[{},7]}]}";
        AstParseException directEx =
                assertThrows(AstParseException.class, () -> AstParser.DEFAULT.parse(directFillerBad));
        assertEquals(ErrorKind.INVALID_AST, directEx.kind());
        assertEquals("$.inner[0].array_filler[1]", directEx.jsonPath());

        String nestedInsideFillerBad =
                "{\"id\":\"0x1\",\"kind\":\"TranslationUnitDecl\",\"inner\":[{\"id\":\"0x2\",\"kind\":\"InitListExpr\",\"array_filler\":[{\"id\":\"0x3\",\"kind\":\"CompoundStmt\",\"inner\":[{},8]}]}]}";
        AstParseException nestedEx =
                assertThrows(AstParseException.class, () -> AstParser.DEFAULT.parse(nestedInsideFillerBad));
        assertEquals(ErrorKind.INVALID_AST, nestedEx.kind());
        assertEquals("$.inner[0].array_filler[0].inner[1]", nestedEx.jsonPath());

        String fillerThenBadInner =
                "{\"id\":\"0x1\",\"kind\":\"TranslationUnitDecl\",\"inner\":[{\"id\":\"0x2\",\"kind\":\"InitListExpr\",\"array_filler\":[{},{}],\"inner\":[9]}]}";
        AstParseException innerEx =
                assertThrows(AstParseException.class, () -> AstParser.DEFAULT.parse(fillerThenBadInner));
        assertEquals(ErrorKind.INVALID_AST, innerEx.kind());
        assertEquals("$.inner[0].inner[0]", innerEx.jsonPath());
    }

    @Test
    void rejectsOverflowingIntegersAndDuplicateInvalidRootKind() {
        String overflowJson =
                "{\"id\":\"0x1\",\"kind\":\"TranslationUnitDecl\",\"inner\":[{\"id\":\"0x2\",\"kind\":\"FunctionDecl\",\"loc\":{\"line\":99999999999999}}]}";
        assertBothPathsThrow(ErrorKind.MALFORMED_JSON, overflowJson);

        String dupKindJson = "{\"id\":\"0x1\",\"kind\":\"FunctionDecl\",\"inner\":[],\"kind\":\"TranslationUnitDecl\"}";
        assertBothPathsThrow(ErrorKind.INVALID_AST, dupKindJson);
    }

    @Test
    void rejectsJsonExceedingMaxNestingDepthGuard() {
        int excessDepth = AstDecoder.MAX_JSON_NESTING_DEPTH + 10;
        StringBuilder deepJson = new StringBuilder(excessDepth * 2 + 128);
        deepJson.append("{\"id\":\"0x1\",\"kind\":\"TranslationUnitDecl\",\"inner\":[");
        deepJson.append("{\"id\":\"0x2\",\"kind\":\"VarDecl\",\"extra\":[");
        deepJson.append("[".repeat(excessDepth));
        deepJson.append("]".repeat(excessDepth));
        deepJson.append("]}]}");

        assertBothPathsThrow(ErrorKind.MALFORMED_JSON, deepJson.toString());
    }

    private static void assertBothPathsThrow(ErrorKind expectedKind, String json) {
        assertEquals(
                expectedKind,
                assertThrows(AstParseException.class, () -> AstParser.DEFAULT.parse(json))
                        .kind());
        assertEquals(
                expectedKind,
                assertThrows(AstParseException.class, () -> {
                            try (Stream<AstNode> s = AstParser.DEFAULT.stream(json)) {
                                s.forEach(n -> {});
                            }
                        })
                        .kind());
    }
}
