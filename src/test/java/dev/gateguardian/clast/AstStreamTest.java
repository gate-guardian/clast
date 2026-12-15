// SPDX-License-Identifier: Apache-2.0

package dev.gateguardian.clast;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.gateguardian.clast.AstParseException.ErrorKind;
import dev.gateguardian.clast.ast.AstNode;
import dev.gateguardian.clast.ast.DeclNode;
import dev.gateguardian.clast.ast.ExprNode;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.Reader;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Spliterator;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class AstStreamTest {
    @Test
    void streamsTopLevelNodesSupportsEarlyCloseAndDoesNotCloseCallerStreams(@TempDir Path tempDir) throws IOException {
        String json = """
            {
              "id": "0x1",
              "kind": "TranslationUnitDecl",
              "inner": [
                { "id": "0x2", "kind": "FunctionDecl", "name": "a", "type": { "qualType": "void ()" } },
                { "id": "0x3", "kind": "FunctionDecl", "name": "b", "type": { "qualType": "void ()" } },
                { "id": "0x4", "kind": "FunctionDecl", "name": "c", "type": { "qualType": "void ()" } }
              ]
            }
            """;
        Path astFile = tempDir.resolve("stream.json");
        Files.writeString(astFile, json, StandardCharsets.UTF_8);

        List<String> streamedAll;
        try (Stream<AstNode> stream = AstParser.DEFAULT.stream(astFile)) {
            streamedAll = stream.map(DeclNode.class::cast).map(DeclNode::name).toList();
        }
        assertEquals(List.of("a", "b", "c"), streamedAll);

        List<String> limitedNames;
        try (Stream<AstNode> stream = AstParser.DEFAULT.stream(json)) {
            limitedNames = stream.map(DeclNode.class::cast)
                    .map(DeclNode::name)
                    .limit(1)
                    .toList();
        }
        assertEquals(List.of("a"), limitedNames);

        AtomicBoolean inputClosed = new AtomicBoolean(false);
        InputStream callerInput = new ByteArrayInputStream(json.getBytes(StandardCharsets.UTF_8)) {
            @Override
            public void close() throws IOException {
                inputClosed.set(true);
                super.close();
            }
        };
        try (Stream<AstNode> stream = AstParser.DEFAULT.stream(callerInput)) {
            assertEquals(3, stream.count());
        }
        assertFalse(inputClosed.get(), "AstParser.stream(InputStream).close() must not close caller stream");

        AtomicBoolean readerClosed = new AtomicBoolean(false);
        Reader callerReader = new StringReader(json) {
            @Override
            public void close() {
                readerClosed.set(true);
                super.close();
            }
        };
        try (Stream<AstNode> stream = AstParser.DEFAULT.stream(callerReader)) {
            assertEquals(3, stream.count());
        }
        assertFalse(readerClosed.get(), "AstParser.stream(Reader).close() must not close caller reader");

        Path missing = tempDir.resolve("missing.json");
        AstParseException streamMissing =
                assertThrows(AstParseException.class, () -> AstParser.DEFAULT.stream(missing));
        assertEquals(ErrorKind.IO, streamMissing.kind());
    }

    @Test
    void allowsEarlyCloseBeforeTrailingContentAndIndexesStreamedSubtree() {
        String earlyCloseJson = """
            {
              "id": "0x1",
              "kind": "TranslationUnitDecl",
              "inner": [
                { "id": "0x2", "kind": "FunctionDecl", "name": "first", "type": { "qualType": "void (void)" } },
                { "id": "0x3", "kind": "FunctionDecl", "name": "second", "type": { "qualType": "void (void)" } }
              ]
            } {"trailing": "ignored_on_early_close"
            """;
        List<String> earlyNames;
        try (Stream<AstNode> stream = AstParser.DEFAULT.stream(earlyCloseJson)) {
            earlyNames = stream.map(DeclNode.class::cast).map(DeclNode::name).findFirst().stream()
                    .toList();
        }
        assertEquals(List.of("first"), earlyNames);

        String subtreeJson = """
            {
              "id": "0x1",
              "kind": "TranslationUnitDecl",
              "inner": [
                {
                  "id": "0x10",
                  "kind": "FunctionDecl",
                  "name": "target",
                  "type": { "qualType": "int (int)" },
                  "inner": [
                    { "id": "0x11", "kind": "ParmVarDecl", "name": "x", "type": { "qualType": "int" } },
                    {
                      "id": "0x12",
                      "kind": "CompoundStmt",
                      "inner": [
                        {
                          "id": "0x13",
                          "kind": "ReturnStmt",
                          "inner": [
                            {
                              "id": "0x14",
                              "kind": "DeclRefExpr",
                              "referencedDecl": { "id": "0x11", "kind": "ParmVarDecl", "name": "x" }
                            }
                          ]
                        }
                      ]
                    }
                  ]
                }
              ]
            }
            """;
        DeclNode.FunctionDecl streamedFn;
        try (Stream<AstNode> stream = AstParser.DEFAULT.stream(subtreeJson)) {
            streamedFn = stream.filter(DeclNode.FunctionDecl.class::isInstance)
                    .map(DeclNode.FunctionDecl.class::cast)
                    .findFirst()
                    .orElseThrow();
        }
        AstIndex fnIndex = AstIndex.of(streamedFn);
        ExprNode.DeclRefExpr ref =
                streamedFn.descendants(ExprNode.DeclRefExpr.class).findFirst().orElseThrow();
        DeclNode.ParmVarDecl resolvedParam = fnIndex.resolve(ref.referencedDecl(), DeclNode.ParmVarDecl.class)
                .orElseThrow();
        assertEquals("x", resolvedParam.name());
        assertTrue(fnIndex.parentOf(streamedFn).isEmpty());

        String dupInnerJson = """
            {
              "id": "0x1",
              "kind": "TranslationUnitDecl",
              "inner": [
                { "id": "0x2", "kind": "FunctionDecl", "name": "first", "type": { "qualType": "void ()" } }
              ],
              "inner": [
                { "id": "0x3", "kind": "FunctionDecl", "name": "second", "type": { "qualType": "void ()" } }
              ]
            }
            """;
        List<String> streamedNames;
        try (Stream<AstNode> s = AstParser.DEFAULT.stream(dupInnerJson)) {
            streamedNames = s.map(DeclNode.class::cast).map(DeclNode::name).toList();
        }
        assertEquals(List.of("first", "second"), streamedNames);
    }

    @Test
    void leavesCallerStreamsOpenWhenExhaustedOrFailingWithoutTryWithResources() {
        String validJson = """
            {
              "id": "0x1",
              "kind": "TranslationUnitDecl",
              "inner": [
                { "id": "0x2", "kind": "FunctionDecl", "name": "ok", "type": { "qualType": "void ()" } }
              ]
            }
            """;
        AtomicBoolean inputClosedOnExhaust = new AtomicBoolean(false);
        InputStream callerInput = new ByteArrayInputStream(validJson.getBytes(StandardCharsets.UTF_8)) {
            @Override
            public void close() throws IOException {
                inputClosedOnExhaust.set(true);
                super.close();
            }
        };
        assertEquals(1, AstParser.DEFAULT.stream(callerInput).count());
        assertFalse(inputClosedOnExhaust.get());

        String brokenJson = """
            {
              "id": "0x1",
              "kind": "TranslationUnitDecl",
              "inner": [
                { "id": "0x2", "kind": "FunctionDecl", "name": "ok", "type": { "qualType": "void ()" } },
                42
              ]
            }
            """;
        AtomicBoolean readerClosedOnError = new AtomicBoolean(false);
        Reader callerReader = new StringReader(brokenJson) {
            @Override
            public void close() {
                readerClosedOnError.set(true);
                super.close();
            }
        };
        assertThrows(
                AstParseException.class,
                () -> AstParser.DEFAULT.stream(callerReader).count());
        assertFalse(readerClosedOnError.get());
    }

    @Test
    @SuppressWarnings("NullAway")
    void enforcesSpliteratorNonNullActionContractWhenOpenExhaustedEmptyOrClosed() {
        String json = """
            {
              "id": "0x1",
              "kind": "TranslationUnitDecl",
              "inner": [
                { "id": "0x2", "kind": "FunctionDecl", "name": "ok", "type": { "qualType": "void ()" } }
              ]
            }
            """;

        try (Stream<AstNode> openStream = AstParser.DEFAULT.stream(json)) {
            Spliterator<AstNode> sp = openStream.spliterator();
            assertThrows(NullPointerException.class, () -> sp.tryAdvance(null));
            assertThrows(NullPointerException.class, () -> sp.forEachRemaining(null));
            assertTrue(sp.tryAdvance(n -> {}));
            assertFalse(sp.tryAdvance(n -> {}));
            assertThrows(NullPointerException.class, () -> sp.tryAdvance(null));
            assertThrows(NullPointerException.class, () -> sp.forEachRemaining(null));
        }

        Stream<AstNode> closedStream = AstParser.DEFAULT.stream("{\"id\":\"0x1\",\"kind\":\"TranslationUnitDecl\"}");
        Spliterator<AstNode> emptySp = closedStream.spliterator();
        assertThrows(NullPointerException.class, () -> emptySp.tryAdvance(null));
        closedStream.close();
        assertThrows(NullPointerException.class, () -> emptySp.tryAdvance(null));
        assertThrows(NullPointerException.class, () -> emptySp.forEachRemaining(null));
    }

    @Test
    void disablesParallelSplittingAndRunsParallelStreamsSequentially() {
        String json = """
            {
              "id": "0x1",
              "kind": "TranslationUnitDecl",
              "inner": [
                { "id": "0x2", "kind": "FunctionDecl", "name": "a", "type": { "qualType": "void ()" } },
                { "id": "0x3", "kind": "FunctionDecl", "name": "b", "type": { "qualType": "void ()" } },
                { "id": "0x4", "kind": "FunctionDecl", "name": "c", "type": { "qualType": "void ()" } },
                { "id": "0x5", "kind": "FunctionDecl", "name": "d", "type": { "qualType": "void ()" } }
              ]
            }
            """;
        try (Stream<AstNode> stream = AstParser.DEFAULT.stream(json)) {
            assertNull(stream.spliterator().trySplit());
        }

        try (Stream<AstNode> parallel = AstParser.DEFAULT.stream(json).parallel()) {
            List<String> names = parallel.map(DeclNode.FunctionDecl.class::cast)
                    .map(DeclNode.FunctionDecl::name)
                    .toList();
            assertEquals(List.of("a", "b", "c", "d"), names);
        }
    }
}
