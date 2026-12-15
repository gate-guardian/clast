// SPDX-License-Identifier: Apache-2.0

package dev.gateguardian.clast;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.gateguardian.clast.AstParseException.ErrorKind;
import dev.gateguardian.clast.ast.AstNode;
import dev.gateguardian.clast.ast.CommentNode;
import dev.gateguardian.clast.ast.DeclNode;
import dev.gateguardian.clast.ast.ExprNode;
import dev.gateguardian.clast.ast.JsonNull;
import dev.gateguardian.clast.ast.TypeNode;
import dev.gateguardian.clast.ast.UnknownNode;
import dev.gateguardian.clast.type.CType;
import dev.gateguardian.clast.type.QualType;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.Reader;
import java.io.StringReader;
import java.lang.reflect.Modifier;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class AstParserTest {
    @Test
    void parsesFromPathAndStringWithoutClosingCallerStreams(@TempDir Path tempDir) throws IOException {
        String json = """
            {
              "id": "0x1",
              "kind": "TranslationUnitDecl",
              "inner": [
                { "id": "0x10", "kind": "FunctionDecl", "name": "fn_a", "type": { "qualType": "void ()" } },
                { "id": "0x20", "kind": "FunctionDecl", "name": "fn_b", "type": { "qualType": "void ()" } }
              ]
            }
            """;
        Path astFile = tempDir.resolve("ast.json");
        Files.writeString(astFile, json, StandardCharsets.UTF_8);

        DeclNode.TranslationUnitDecl fromPath = AstParser.DEFAULT.parse(astFile);
        assertEquals(2, fromPath.inner().size());

        DeclNode.TranslationUnitDecl fromString = AstParser.DEFAULT.parse(json);
        assertEquals(2, fromString.inner().size());

        AtomicBoolean inputStreamClosed = new AtomicBoolean(false);
        InputStream callerInput = new ByteArrayInputStream(json.getBytes(StandardCharsets.UTF_8)) {
            @Override
            public void close() throws IOException {
                inputStreamClosed.set(true);
                super.close();
            }
        };
        assertEquals(2, AstParser.DEFAULT.parse(callerInput).inner().size());
        assertFalse(inputStreamClosed.get(), "AstParser.parse(InputStream) must not close caller stream");

        AtomicBoolean readerClosed = new AtomicBoolean(false);
        Reader callerReader = new StringReader(json) {
            @Override
            public void close() {
                readerClosed.set(true);
                super.close();
            }
        };
        assertEquals(2, AstParser.DEFAULT.parse(callerReader).inner().size());
        assertFalse(readerClosed.get(), "AstParser.parse(Reader) must not close caller reader");

        Path missing = tempDir.resolve("missing.json");
        AstParseException parseMissing = assertThrows(AstParseException.class, () -> AstParser.DEFAULT.parse(missing));
        assertEquals(ErrorKind.IO, parseMissing.kind());
    }

    @Test
    void preservesKnownBufferAndUnknownFieldsLosslesslyWithOriginalJsonKeysWhenRetainEnabled() {
        String json = """
            {
              "id": "0x1",
              "kind": "TranslationUnitDecl",
              "inner": [
                {
                  "id": "0x10",
                  "kind": "ObjCInterfaceDecl",
                  "name": "Widget",
                  "type": { "qualType": "id" },
                  "storageClass": "extern",
                  "inline": true,
                  "tagUsed": "class",
                  "customObjCKey": "objcVal"
                },
                {
                  "id": "0x20",
                  "kind": "OMPParallelDirective",
                  "name": "parallel_region",
                  "customOmpFlag": true
                },
                {
                  "id": "0x30",
                  "kind": "CUDAKernelCallExpr",
                  "type": { "qualType": "void" },
                  "valueCategory": "prvalue",
                  "opcode": "<<<",
                  "referencedDecl": { "id": "0x10", "kind": "FunctionDecl", "name": "k" },
                  "customCudaGrid": 128
                }
              ]
            }
            """;

        AstIndex defaultIdx = AstIndex.of(AstParser.DEFAULT.parse(json));
        DeclNode.OtherDecl defaultDecl =
                defaultIdx.findById(0x10L, DeclNode.OtherDecl.class).orElseThrow();
        assertEquals(Map.of(), defaultDecl.rawAttributes());

        AstIndex retainedIdx =
                AstIndex.of(AstParser.builder().retainRawAttributes().build().parse(json));
        DeclNode.OtherDecl retainedDecl =
                retainedIdx.findById(0x10L, DeclNode.OtherDecl.class).orElseThrow();
        assertEquals("extern", retainedDecl.rawAttributes().get("storageClass"));
        assertEquals(true, retainedDecl.rawAttributes().get("inline"));
        assertEquals("class", retainedDecl.rawAttributes().get("tagUsed"));
        assertEquals("objcVal", retainedDecl.rawAttributes().get("customObjCKey"));
        assertEquals("Widget", retainedDecl.rawAttributes().get("name"));
        assertEquals("id", ((QualType) retainedDecl.rawAttributes().get("type")).qualType());

        UnknownNode ompDirective =
                retainedIdx.findById(0x20L, UnknownNode.class).orElseThrow();
        assertEquals("parallel_region", ompDirective.rawAttributes().get("name"));
        assertEquals(true, ompDirective.rawAttributes().get("customOmpFlag"));

        ExprNode.OtherExpr cudaExpr =
                retainedIdx.findById(0x30L, ExprNode.OtherExpr.class).orElseThrow();
        assertEquals("<<<", cudaExpr.rawAttributes().get("opcode"));
        assertNotNull(cudaExpr.rawAttributes().get("referencedDecl"));
        assertEquals(128L, cudaExpr.rawAttributes().get("customCudaGrid"));
        assertFalse(cudaExpr.rawAttributes().containsKey("valueCategory"));

        // Custom keys arriving BEFORE "kind" must still be retained on UnknownNode/Other* and discarded cleanly on
        // known kinds.
        String outOfOrderJson = """
            {
              "id": "0x1",
              "kind": "TranslationUnitDecl",
              "inner": [
                {
                  "customBeforeKind": "keepMe",
                  "id": "0x10",
                  "kind": "FutureCustomDirective"
                },
                {
                  "customKnownBeforeKind": "dropMe",
                  "name": "foo",
                  "type": { "qualType": "void ()" },
                  "id": "0x20",
                  "kind": "FunctionDecl"
                }
              ]
            }
            """;
        AstIndex outOfOrderIdx =
                AstIndex.of(AstParser.builder().retainRawAttributes().build().parse(outOfOrderJson));
        UnknownNode outOfOrderUnknown =
                outOfOrderIdx.findById(0x10L, UnknownNode.class).orElseThrow();
        assertEquals("keepMe", outOfOrderUnknown.rawAttributes().get("customBeforeKind"));
        DeclNode.FunctionDecl outOfOrderKnown =
                outOfOrderIdx.findById(0x20L, DeclNode.FunctionDecl.class).orElseThrow();
        assertEquals("foo", outOfOrderKnown.name());
        assertEquals("void ()", outOfOrderKnown.type().qualType());
    }

    @Test
    void preservesKeyOrderAndImmutabilityInRawAttributes() {
        String json = """
            {
              "id": "0x1",
              "kind": "TranslationUnitDecl",
              "inner": [
                {
                  "zKey": 1,
                  "aKey": "alpha",
                  "kind": "FutureCustomDirective",
                  "mNested": { "zeta": 1, "alpha": 2, "beta": 3, "delta": 4, "epsilon": 5 },
                  "id": "0x30",
                  "bTrailing": true,
                  "cExtra": "v"
                }
              ]
            }
            """;
        AstIndex index =
                AstIndex.of(AstParser.builder().retainRawAttributes().build().parse(json));
        UnknownNode unknown = index.findById(0x30L, UnknownNode.class).orElseThrow();
        assertEquals(
                List.of("zKey", "aKey", "mNested", "bTrailing", "cExtra"),
                List.copyOf(unknown.rawAttributes().keySet()));
        @SuppressWarnings("unchecked")
        Map<String, Object> nested =
                (Map<String, Object>) unknown.rawAttributes().get("mNested");
        assertEquals(List.of("zeta", "alpha", "beta", "delta", "epsilon"), List.copyOf(nested.keySet()));
        assertThrows(
                UnsupportedOperationException.class,
                () -> unknown.rawAttributes().put("x", 1));
        assertThrows(UnsupportedOperationException.class, () -> nested.put("x", 1));

        var mutableInput = new LinkedHashMap<String, Object>();
        mutableInput.put("z", 1);
        mutableInput.put("a", 2);
        mutableInput.put("m", 3);
        UnknownNode constructed =
                new UnknownNode(0x31L, "FutureCustomDirective", null, null, false, false, mutableInput, List.of());
        mutableInput.put("mutatedLater", 4);
        assertEquals(
                List.of("z", "a", "m"), List.copyOf(constructed.rawAttributes().keySet()));
        assertThrows(
                UnsupportedOperationException.class,
                () -> constructed.rawAttributes().put("x", 1));
    }

    @Test
    void mergesDuplicateRootInnerArraysConsistently() {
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
        List<String> names = AstParser.DEFAULT.parse(dupInnerJson).inner().stream()
                .map(DeclNode.class::cast)
                .map(DeclNode::name)
                .toList();
        assertEquals(List.of("first", "second"), names);
    }

    @Test
    void decodesQualTypeTagUsedBooleanDefaultsAndStrict64BitHexIds() {
        String json = """
            {
              "id": "0xffffffffffffffff",
              "kind": "TranslationUnitDecl",
              "inner": [
                {
                  "id": "0x00000000000000001",
                  "kind": "FunctionDecl",
                  "name": "typedFn",
                  "type": { "qualType": "AliasInt (int)", "desugaredQualType": "int (int)" },
                  "inner": [
                    {
                      "id": "0x10000000000000001",
                      "kind": "ParmVarDecl",
                      "name": "overflowParam",
                      "type": { "qualType": "int" }
                    }
                  ]
                },
                {
                  "id": "0x20",
                  "kind": "RecordDecl",
                  "name": "Point",
                  "tagUsed": "struct",
                  "completeDefinition": true
                },
                {
                  "id": "0x30",
                  "kind": "UnaryOperator",
                  "opcode": "-",
                  "type": { "qualType": "int" }
                },
                {
                  "id": "0x31",
                  "kind": "UnaryOperator",
                  "opcode": "~",
                  "canOverflow": false,
                  "type": { "qualType": "int" }
                },
                {
                  "id": "0x40",
                  "kind": "ObjCInterfaceDecl",
                  "name": "Widget",
                  "type": { "qualType": "id" }
                },
                {
                  "id": "0x50",
                  "kind": "CUDAKernelCallExpr",
                  "type": { "qualType": "void" }
                }
              ]
            }
            """;

        DeclNode.TranslationUnitDecl tu = AstParser.DEFAULT.parse(json);
        assertEquals(-1L, tu.id());

        AstIndex idx = AstIndex.of(tu);
        DeclNode.FunctionDecl fn = idx.findById(1L, DeclNode.FunctionDecl.class).orElseThrow();
        QualType fnType = fn.type();
        assertNotNull(fnType);
        assertEquals("AliasInt (int)", fnType.qualType());
        assertEquals("int (int)", fnType.desugaredQualType());
        assertEquals("AliasInt (int)", fnType.parse().orElseThrow().toCString());
        assertEquals("int (int)", fnType.parseDesugared().orElseThrow().toCString());

        DeclNode.ParmVarDecl param = (DeclNode.ParmVarDecl) fn.inner().getFirst();
        assertEquals(0L, param.id(), "65-bit hex ID must be rejected as 0L instead of wrapping");
        assertNotNull(param.type());
        assertEquals("int", param.type().qualType());
        assertEquals("int", param.type().parse().orElseThrow().toCString());

        DeclNode.RecordDecl point =
                idx.findById(0x20L, DeclNode.RecordDecl.class).orElseThrow();
        assertEquals("struct", point.tagUsed());
        assertTrue(point.isStruct());

        ExprNode.UnaryOperator omittedOverflow =
                idx.findById(0x30L, ExprNode.UnaryOperator.class).orElseThrow();
        assertTrue(omittedOverflow.canOverflow());
        assertNotNull(omittedOverflow.type());
        assertEquals("int", omittedOverflow.type().qualType());
        assertEquals("int", ((CType.Base) omittedOverflow.type().parse().orElseThrow()).rawName());

        ExprNode.UnaryOperator explicitNoOverflow =
                idx.findById(0x31L, ExprNode.UnaryOperator.class).orElseThrow();
        assertFalse(explicitNoOverflow.canOverflow());

        DeclNode.OtherDecl otherDecl =
                idx.findById(0x40L, DeclNode.OtherDecl.class).orElseThrow();
        assertEquals(Map.of(), otherDecl.rawAttributes());

        ExprNode.OtherExpr otherExpr =
                idx.findById(0x50L, ExprNode.OtherExpr.class).orElseThrow();
        assertNotNull(otherExpr.type());
        assertEquals("void", otherExpr.type().qualType());

        AstIndex retainedIdx =
                AstIndex.of(AstParser.builder().retainRawAttributes().build().parse(json));
        DeclNode.OtherDecl retainedOtherDecl =
                retainedIdx.findById(0x40L, DeclNode.OtherDecl.class).orElseThrow();
        assertEquals("Widget", retainedOtherDecl.rawAttributes().get("name"));
        assertEquals("id", ((QualType) retainedOtherDecl.rawAttributes().get("type")).qualType());
        ExprNode.OtherExpr retainedOtherExpr =
                retainedIdx.findById(0x50L, ExprNode.OtherExpr.class).orElseThrow();
        assertFalse(retainedOtherExpr.rawAttributes().containsKey("type"));
    }

    @Test
    void decodesArrayFillerAndInnerInitializersAcrossParseStreamAndNestedArrays() {
        String json = """
            {
              "id": "0x1",
              "kind": "TranslationUnitDecl",
              "inner": [
                {
                  "id": "0x10",
                  "kind": "VarDecl",
                  "name": "full",
                  "type": { "qualType": "int[2]" },
                  "inner": [
                    {
                      "id": "0x11",
                      "kind": "InitListExpr",
                      "type": { "qualType": "int[2]" },
                      "inner": [
                        { "id": "0x12", "kind": "IntegerLiteral", "type": { "qualType": "int" }, "value": "10" },
                        { "id": "0x13", "kind": "IntegerLiteral", "type": { "qualType": "int" }, "value": "20" }
                      ]
                    }
                  ]
                },
                {
                  "id": "0x20",
                  "kind": "VarDecl",
                  "name": "nums",
                  "type": { "qualType": "int[4]" },
                  "inner": [
                    {
                      "id": "0x21",
                      "kind": "InitListExpr",
                      "type": { "qualType": "int[4]" },
                      "array_filler": [
                        { "id": "0x22", "kind": "ImplicitValueInitExpr", "type": { "qualType": "int" } },
                        { "id": "0x23", "kind": "IntegerLiteral", "type": { "qualType": "int" }, "value": "1" },
                        { "id": "0x24", "kind": "IntegerLiteral", "type": { "qualType": "int" }, "value": "2" }
                      ]
                    }
                  ]
                },
                {
                  "id": "0x30",
                  "kind": "VarDecl",
                  "name": "designated",
                  "type": { "qualType": "int[10]" },
                  "inner": [
                    {
                      "id": "0x31",
                      "kind": "InitListExpr",
                      "type": { "qualType": "int[10]" },
                      "array_filler": [
                        { "id": "0x32", "kind": "ImplicitValueInitExpr", "type": { "qualType": "int" } },
                        { "id": "0x33", "kind": "IntegerLiteral", "type": { "qualType": "int" }, "value": "99" }
                      ]
                    }
                  ]
                },
                {
                  "id": "0x50",
                  "kind": "VarDecl",
                  "name": "zeroOnly",
                  "type": { "qualType": "int[4]" },
                  "inner": [
                    {
                      "id": "0x51",
                      "kind": "InitListExpr",
                      "type": { "qualType": "int[4]" },
                      "array_filler": [
                        { "id": "0x52", "kind": "ImplicitValueInitExpr", "type": { "qualType": "int" } }
                      ]
                    }
                  ]
                },
                {
                  "id": "0x40",
                  "kind": "VarDecl",
                  "name": "nestedParen",
                  "type": { "qualType": "int[2][2]" },
                  "inner": [
                    {
                      "id": "0x41",
                      "kind": "CXXParenListInitExpr",
                      "type": { "qualType": "int[2][2]" },
                      "array_filler": [
                        { "id": "0x42", "kind": "ImplicitValueInitExpr", "type": { "qualType": "int[2]" } },
                        {
                          "id": "0x43",
                          "kind": "InitListExpr",
                          "type": { "qualType": "int[2]" },
                          "array_filler": [
                            { "id": "0x44", "kind": "ImplicitValueInitExpr", "type": { "qualType": "int" } },
                            { "id": "0x45", "kind": "IntegerLiteral", "type": { "qualType": "int" }, "value": "77" }
                          ]
                        }
                      ]
                    }
                  ]
                }
              ]
            }
            """;

        DeclNode.TranslationUnitDecl root = AstParser.DEFAULT.parse(json);
        AstIndex idx = AstIndex.of(root);

        ExprNode.InitListExpr full =
                idx.findById(0x11L, ExprNode.InitListExpr.class).orElseThrow();
        assertNull(full.arrayFiller());
        assertEquals(2, full.inner().size());
        assertEquals(full.inner(), full.children());
        assertEquals(
                List.of("10", "20"),
                full.initializers().stream()
                        .map(ExprNode.IntegerLiteral.class::cast)
                        .map(ExprNode.IntegerLiteral::value)
                        .toList());

        ExprNode.InitListExpr partial =
                idx.findById(0x21L, ExprNode.InitListExpr.class).orElseThrow();
        AstNode partialFiller = partial.arrayFiller();
        assertNotNull(partialFiller);
        assertEquals("ImplicitValueInitExpr", partialFiller.kind());
        assertEquals(2, partial.inner().size());
        assertEquals(partial.inner(), partial.initializers());
        assertEquals(3, partial.children().size());
        assertSame(partialFiller, partial.children().getFirst());
        assertSame(partial, idx.parentOf(partialFiller).orElseThrow());
        assertTrue(partial.descendants().anyMatch(n -> n == partialFiller));
        assertEquals(
                List.of("1", "2"),
                partial.initializers().stream()
                        .map(ExprNode.IntegerLiteral.class::cast)
                        .map(ExprNode.IntegerLiteral::value)
                        .toList());

        ExprNode.InitListExpr zeroOnly =
                idx.findById(0x51L, ExprNode.InitListExpr.class).orElseThrow();
        assertNotNull(zeroOnly.arrayFiller());
        assertTrue(zeroOnly.inner().isEmpty());
        assertEquals(1, zeroOnly.children().size());
        assertSame(zeroOnly.arrayFiller(), zeroOnly.children().getFirst());
        assertSame(zeroOnly, idx.parentOf(zeroOnly.arrayFiller()).orElseThrow());
        assertEquals(
                List.of("1", "2", "99", "77"),
                List.of(
                        idx.findById(0x23L, ExprNode.IntegerLiteral.class)
                                .orElseThrow()
                                .value(),
                        idx.findById(0x24L, ExprNode.IntegerLiteral.class)
                                .orElseThrow()
                                .value(),
                        idx.findById(0x33L, ExprNode.IntegerLiteral.class)
                                .orElseThrow()
                                .value(),
                        idx.findById(0x45L, ExprNode.IntegerLiteral.class)
                                .orElseThrow()
                                .value()));
        assertSame(partial, idx.parentOf(idx.findById(0x23L).orElseThrow()).orElseThrow());

        ExprNode.CXXParenListInitExpr paren =
                idx.findById(0x41L, ExprNode.CXXParenListInitExpr.class).orElseThrow();
        assertNotNull(paren.arrayFiller());
        assertEquals(1, paren.initializers().size());
        ExprNode.InitListExpr nestedInit =
                (ExprNode.InitListExpr) paren.initializers().getFirst();
        assertNotNull(nestedInit.arrayFiller());
        assertEquals(1, nestedInit.initializers().size());

        DeclNode.TranslationUnitDecl retained =
                AstParser.builder().retainRawAttributes().build().parse(json);
        assertEquals(6L, retained.descendants(ExprNode.IntegerLiteral.class).count());

        try (Stream<AstNode> stream = AstParser.DEFAULT.stream(json)) {
            long streamedLits = stream.flatMap(AstNode::selfAndDescendants)
                    .filter(ExprNode.IntegerLiteral.class::isInstance)
                    .count();
            assertEquals(6L, streamedLits);
        }
    }

    @Test
    void preservesExplicitJsonNullsAndStaticAssertChildrenAndDefensiveRecordCopies() {
        String json = """
            {
              "id": "0x1",
              "kind": "TranslationUnitDecl",
              "inner": [
                {
                  "id": "0x10",
                  "kind": "FutureExpr",
                  "type": { "qualType": "int" },
                  "extra": [ 1, null, 3 ],
                  "info": { "a": null, "b": 1 },
                  "new": null
                },
                {
                  "id": "0x20",
                  "kind": "StaticAssertDecl",
                  "inner": [
                    { "id": "0x21", "kind": "CXXBoolLiteralExpr", "value": true },
                    { "id": "0x22", "kind": "StringLiteral", "value": "\\"ok\\"" }
                  ]
                },
                {
                  "id": "0x30",
                  "kind": "StaticAssertDecl",
                  "inner": [
                    { "id": "0x31", "kind": "CXXBoolLiteralExpr", "value": true }
                  ]
                }
              ]
            }
            """;

        DeclNode.TranslationUnitDecl root =
                AstParser.builder().retainRawAttributes().build().parse(json);
        AstIndex idx = AstIndex.of(root);

        ExprNode.OtherExpr future =
                idx.findById(0x10L, ExprNode.OtherExpr.class).orElseThrow();
        assertSame(JsonNull.INSTANCE, future.rawAttributes().get("new"));
        assertNull(future.rawAttributes().get("absent"));
        @SuppressWarnings("unchecked")
        List<Object> extra = (List<Object>) future.rawAttributes().get("extra");
        assertNotNull(extra);
        assertEquals(3, extra.size());
        assertEquals(1L, extra.get(0));
        assertSame(JsonNull.INSTANCE, extra.get(1));
        assertEquals(3L, extra.get(2));
        @SuppressWarnings("unchecked")
        Map<String, Object> info = (Map<String, Object>) future.rawAttributes().get("info");
        assertNotNull(info);
        assertSame(JsonNull.INSTANCE, info.get("a"));
        assertEquals(1L, info.get("b"));

        DeclNode.StaticAssertDecl saWithMsg =
                idx.findById(0x20L, DeclNode.StaticAssertDecl.class).orElseThrow();
        assertNotNull(saWithMsg.condition());
        assertNotNull(saWithMsg.messageExpr());
        assertEquals("\"ok\"", ((ExprNode.StringLiteral) saWithMsg.messageExpr()).value());

        DeclNode.StaticAssertDecl saNoMsg =
                idx.findById(0x30L, DeclNode.StaticAssertDecl.class).orElseThrow();
        assertNotNull(saNoMsg.condition());
        assertNull(saNoMsg.messageExpr());

        // UnknownNode defensively copies caller collections; generated implementations stay package-private.
        assertFalse(Modifier.isPublic(root.getClass().getModifiers()));
        assertFalse(Modifier.isPublic(saWithMsg.getClass().getModifiers()));
        assertFalse(Modifier.isPublic(future.getClass().getModifiers()));

        List<AstNode> mutableInner = new ArrayList<>();
        mutableInner.add(saWithMsg);
        Map<String, Object> mutableRaw = new HashMap<>();
        mutableRaw.put("k", "v");
        UnknownNode manualUnknown =
                new UnknownNode(20L, "CustomExpr", null, null, false, false, mutableRaw, mutableInner);
        mutableInner.clear();
        mutableRaw.put("k", "mutated");
        assertEquals(1, manualUnknown.inner().size());
        assertEquals("v", manualUnknown.rawAttributes().get("k"));
        assertTrue(AstIndex.of(manualUnknown).findById(0x20L).isPresent());
    }

    @Test
    void survivesLargeIntegersUnderNumericSchemaKeysAndPreservesArrayFillerOnAnyConcreteNode() {
        String json = """
            {
              "id": "0x1",
              "kind": "TranslationUnitDecl",
              "inner": [
                {
                  "id": "0x10",
                  "kind": "FutureCustomDirective",
                  "index": 4294967295,
                  "size": 18446744073709551615,
                  "value": 18446744073709551615,
                  "positions": [ 3, 4294967295, 7 ]
                },
                {
                  "id": "0x20",
                  "kind": "ConstantArrayType",
                  "type": { "qualType": "int[18446744073709551615]" },
                  "size": 18446744073709551615
                },
                {
                  "id": "0x30",
                  "kind": "TParamCommandComment",
                  "param": "T",
                  "positions": [ 1, 4294967295, 2 ]
                },
                {
                  "id": "0x40",
                  "kind": "IntegerLiteral",
                  "type": { "qualType": "unsigned long" },
                  "value": 18446744073709551615
                },
                {
                  "id": "0x50",
                  "kind": "CompoundLiteralExpr",
                  "type": { "qualType": "int[2]" },
                  "array_filler": [
                    { "id": "0x51", "kind": "ImplicitValueInitExpr", "type": { "qualType": "int" } },
                    { "id": "0x52", "kind": "IntegerLiteral", "type": { "qualType": "int" }, "value": "9" }
                  ]
                }
              ]
            }
            """;

        AstIndex defaultIdx = AstIndex.of(AstParser.DEFAULT.parse(json));
        assertNotNull(defaultIdx.findById(0x10L, UnknownNode.class).orElseThrow());
        TypeNode.ConstantArrayType arr =
                defaultIdx.findById(0x20L, TypeNode.ConstantArrayType.class).orElseThrow();
        assertNull(arr.size());
        assertEquals(
                List.of(1, 2),
                defaultIdx
                        .findById(0x30L, CommentNode.TParamCommandComment.class)
                        .orElseThrow()
                        .positions());
        assertEquals(
                "18446744073709551615",
                defaultIdx
                        .findById(0x40L, ExprNode.IntegerLiteral.class)
                        .orElseThrow()
                        .value());
        ExprNode.CompoundLiteralExpr compound =
                defaultIdx.findById(0x50L, ExprNode.CompoundLiteralExpr.class).orElseThrow();
        assertEquals(2, compound.inner().size());
        assertEquals("ImplicitValueInitExpr", compound.inner().get(0).kind());
        assertEquals("IntegerLiteral", compound.inner().get(1).kind());
        assertSame(compound, defaultIdx.parentOf(compound.inner().get(0)).orElseThrow());

        AstIndex retainedIdx =
                AstIndex.of(AstParser.builder().retainRawAttributes().build().parse(json));
        UnknownNode unknown = retainedIdx.findById(0x10L, UnknownNode.class).orElseThrow();
        assertEquals(4_294_967_295L, unknown.rawAttributes().get("index"));
        assertEquals(
                new BigInteger("18446744073709551615"), unknown.rawAttributes().get("size"));
        assertEquals(
                new BigInteger("18446744073709551615"), unknown.rawAttributes().get("value"));
        assertEquals(List.of(3L, 4_294_967_295L, 7L), unknown.rawAttributes().get("positions"));
        assertEquals(
                List.of(1, 2),
                retainedIdx
                        .findById(0x30L, CommentNode.TParamCommandComment.class)
                        .orElseThrow()
                        .positions());
    }
}
