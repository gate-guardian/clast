// SPDX-License-Identifier: Apache-2.0

package dev.gateguardian.clast;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.gateguardian.clast.ast.AstNode;
import dev.gateguardian.clast.ast.DeclNode;
import dev.gateguardian.clast.ast.NodeRef;
import dev.gateguardian.clast.ast.UnknownNode;
import dev.gateguardian.clast.internal.Long2ObjectMap;
import dev.gateguardian.clast.internal.LongHashSet;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class AstIndexTest {
    @Test
    void handlesHighBitIdsZeroSentinelAndRehashInLong2ObjectMapAndLongHashSet() {
        Long2ObjectMap<AstNode> map = new Long2ObjectMap<>(16);
        LongHashSet set = new LongHashSet(16);
        List<AstNode> nodes = new ArrayList<>();
        for (int i = 1; i <= 10_000; i++) {
            long id = 0x8000_0000_0000_0000L | (i * 17L);
            AstNode node = new UnknownNode(id, "Stub", null, null, false, false, Map.of(), List.of());
            nodes.add(node);
            assertNull(map.putIfAbsent(id, node));
            assertTrue(set.add(id));
            assertFalse(set.add(id));
        }
        assertNull(map.get(0L));
        assertNull(map.get(999_999_999L));
        assertFalse(set.contains(0L));
        assertFalse(set.add(0L));
        assertEquals(10_000, map.size());
        assertEquals(10_000, set.size());
        for (int i = 1; i <= 10_000; i++) {
            long id = 0x8000_0000_0000_0000L | (i * 17L);
            AstNode expected = nodes.get(i - 1);
            assertSame(expected, map.get(id));
            assertSame(expected, map.putIfAbsent(id, nodes.getFirst()));
            assertTrue(set.contains(id));
        }
        AstNode sentinelOverride = nodes.getFirst();
        map.replaceAll(v -> v.id() == (0x8000_0000_0000_0000L | 34L) ? sentinelOverride : v);
        assertSame(sentinelOverride, map.get(0x8000_0000_0000_0000L | 34L));
    }

    @Test
    void indexesStructurallyEqualRecordChildrenResolvesOptionalsAndBuildsRedeclChains() {
        String json = """
            {
              "id": "0x1",
              "kind": "TranslationUnitDecl",
              "inner": [
                {
                  "id": "0x10",
                  "kind": "FunctionDecl",
                  "name": "f1",
                  "type": { "qualType": "void (int)" },
                  "inner": [
                    { "id": "0x0", "kind": "ParmVarDecl", "name": "x", "type": { "qualType": "int" } }
                  ]
                },
                {
                  "id": "0x20",
                  "kind": "FunctionDecl",
                  "previousDecl": "0x10",
                  "name": "f1",
                  "type": { "qualType": "void (int)" },
                  "inner": [
                    { "id": "0x0", "kind": "ParmVarDecl", "name": "x", "type": { "qualType": "int" } }
                  ]
                },
                {
                  "id": "0x30",
                  "kind": "FunctionDecl",
                  "name": "singleton",
                  "type": { "qualType": "void ()" }
                }
              ]
            }
            """;

        DeclNode.TranslationUnitDecl root = AstParser.DEFAULT.parse(json);
        AstIndex index = AstIndex.of(root);
        DeclNode.FunctionDecl f1First =
                index.findById(0x10L, DeclNode.FunctionDecl.class).orElseThrow();
        DeclNode.FunctionDecl f1Second =
                index.findById(0x20L, DeclNode.FunctionDecl.class).orElseThrow();
        DeclNode.FunctionDecl singleton =
                index.findById(0x30L, DeclNode.FunctionDecl.class).orElseThrow();
        assertTrue(index.findById(0L).isEmpty());
        assertTrue(index.findById(0x10L, DeclNode.RecordDecl.class).isEmpty());

        AstNode p1 = f1First.inner().getFirst();
        AstNode p2 = f1Second.inner().getFirst();
        assertEquals(p1, p1);
        assertNotEquals(p1, p2);
        assertSame(f1First, index.parentOf(p1).orElseThrow());
        assertSame(f1Second, index.parentOf(p2).orElseThrow());
        assertTrue(index.parentOf(index.root()).isEmpty());
        assertEquals(List.of(f1First, index.root()), index.ancestorsOf(p1).toList());

        assertSame(f1First, index.firstDeclarationOf(f1First));
        assertSame(f1First, index.firstDeclarationOf(f1Second));
        assertTrue(index.definitionOf(f1First).isEmpty());
        assertTrue(index.definitionOf(f1Second).isEmpty());
        assertEquals(List.of(f1First, f1Second), index.redeclarationsOf(f1First));
        assertSame(singleton, index.firstDeclarationOf(singleton));
        assertTrue(index.definitionOf(singleton).isEmpty());
        assertEquals(List.of(singleton), index.redeclarationsOf(singleton));

        NodeRef ref = new NodeRef(0x20L, "FunctionDecl", "f1", null);
        assertSame(f1Second, index.resolve(ref).orElseThrow());
        assertSame(f1Second, index.resolve(ref, DeclNode.FunctionDecl.class).orElseThrow());
        assertTrue(index.resolve(ref, DeclNode.RecordDecl.class).isEmpty());
        assertTrue(index.resolve(null).isEmpty());
        assertNotNull(index.root());
    }

    @Test
    void assemblesOutOfOrderRedeclarationChainsAndPrefersDefiningFunctionOverTrailingPrototype() {
        String json = """
            {
              "id": "0x1",
              "kind": "TranslationUnitDecl",
              "inner": [
                {
                  "id": "0x20",
                  "kind": "FunctionDecl",
                  "previousDecl": "0x10",
                  "name": "compute",
                  "type": { "qualType": "int ()" },
                  "inner": [
                    { "id": "0x21", "kind": "CompoundStmt" }
                  ]
                },
                {
                  "id": "0x30",
                  "kind": "FunctionDecl",
                  "previousDecl": "0x20",
                  "name": "compute",
                  "type": { "qualType": "int ()" }
                },
                {
                  "id": "0x10",
                  "kind": "FunctionDecl",
                  "name": "compute",
                  "type": { "qualType": "int ()" }
                }
              ]
            }
            """;

        AstIndex index = AstIndex.of(AstParser.DEFAULT.parse(json));
        DeclNode.FunctionDecl first =
                index.findById(0x10L, DeclNode.FunctionDecl.class).orElseThrow();
        DeclNode.FunctionDecl def =
                index.findById(0x20L, DeclNode.FunctionDecl.class).orElseThrow();
        DeclNode.FunctionDecl trailingProto =
                index.findById(0x30L, DeclNode.FunctionDecl.class).orElseThrow();

        assertEquals(List.of(first, def, trailingProto), index.redeclarationsOf(first));
        assertEquals(List.of(first, def, trailingProto), index.redeclarationsOf(def));
        assertEquals(List.of(first, def, trailingProto), index.redeclarationsOf(trailingProto));
        assertSame(first, index.firstDeclarationOf(first));
        assertSame(first, index.firstDeclarationOf(def));
        assertSame(first, index.firstDeclarationOf(trailingProto));
        assertSame(def, index.definitionOf(first).orElseThrow());
        assertSame(def, index.definitionOf(def).orElseThrow());
        assertSame(def, index.definitionOf(trailingProto).orElseThrow());
    }

    @Test
    void recognizesVarInitAndDefaultedOrDeletedFunctionDefinitions() {
        String json = """
            {
              "id": "0x1",
              "kind": "TranslationUnitDecl",
              "inner": [
                { "id": "0x10", "kind": "VarDecl", "name": "g", "storageClass": "extern", "type": { "qualType": "int" } },
                { "id": "0x11", "kind": "VarDecl", "previousDecl": "0x10", "name": "g", "init": "cinit", "type": { "qualType": "int" } },
                { "id": "0x20", "kind": "CXXMethodDecl", "name": "d", "type": { "qualType": "void ()" } },
                { "id": "0x21", "kind": "CXXMethodDecl", "previousDecl": "0x20", "name": "d", "explicitlyDefaulted": "default", "type": { "qualType": "void ()" } },
                { "id": "0x30", "kind": "FunctionDecl", "name": "x", "type": { "qualType": "void ()" } },
                { "id": "0x31", "kind": "FunctionDecl", "previousDecl": "0x30", "name": "x", "explicitlyDeleted": true, "type": { "qualType": "void ()" } }
              ]
            }
            """;

        AstIndex idx = AstIndex.of(AstParser.DEFAULT.parse(json));
        DeclNode.VarDecl gDecl = idx.findById(0x10L, DeclNode.VarDecl.class).orElseThrow();
        DeclNode.VarDecl gDef = idx.findById(0x11L, DeclNode.VarDecl.class).orElseThrow();
        assertSame(gDecl, idx.firstDeclarationOf(gDef));
        assertSame(gDef, idx.definitionOf(gDecl).orElseThrow());

        DeclNode.CXXMethodDecl dDecl =
                idx.findById(0x20L, DeclNode.CXXMethodDecl.class).orElseThrow();
        DeclNode.CXXMethodDecl dDef =
                idx.findById(0x21L, DeclNode.CXXMethodDecl.class).orElseThrow();
        assertSame(dDef, idx.definitionOf(dDecl).orElseThrow());

        DeclNode.FunctionDecl xDecl =
                idx.findById(0x30L, DeclNode.FunctionDecl.class).orElseThrow();
        DeclNode.FunctionDecl xDef =
                idx.findById(0x31L, DeclNode.FunctionDecl.class).orElseThrow();
        assertSame(xDef, idx.definitionOf(xDecl).orElseThrow());
    }

    @Test
    void resolvesOutOfLineQualifiedNamesAndIndexesNonRootSubtrees() throws IOException {
        String json = """
            {
              "id": "0x1",
              "kind": "TranslationUnitDecl",
              "inner": [
                {
                  "id": "0x3",
                  "kind": "NamespaceDecl",
                  "name": "A",
                  "inner": [
                    {
                      "id": "0x4",
                      "kind": "CXXRecordDecl",
                      "name": "X",
                      "tagUsed": "struct",
                      "completeDefinition": true,
                      "inner": [
                        {
                          "id": "0x5",
                          "kind": "CXXMethodDecl",
                          "name": "run",
                          "type": { "qualType": "void ()" }
                        }
                      ]
                    }
                  ]
                },
                {
                  "id": "0x6",
                  "kind": "CXXMethodDecl",
                  "parentDeclContextId": "0x4",
                  "previousDecl": "0x5",
                  "name": "run",
                  "type": { "qualType": "void ()" },
                  "inner": [
                    { "id": "0x7", "kind": "CompoundStmt" }
                  ]
                }
              ]
            }
            """;

        AstIndex fullIndex = AstIndex.of(AstParser.DEFAULT.parse(json));
        DeclNode.CXXMethodDecl inlineDecl =
                fullIndex.findById(0x5L, DeclNode.CXXMethodDecl.class).orElseThrow();
        DeclNode.CXXMethodDecl outOfLineDef =
                fullIndex.findById(0x6L, DeclNode.CXXMethodDecl.class).orElseThrow();
        assertEquals(0x4L, outOfLineDef.parentDeclContextId());
        assertEquals("A::X::run", fullIndex.qualifiedNameOf(inlineDecl));
        assertEquals("A::X::run", fullIndex.qualifiedNameOf(outOfLineDef));

        // Indexing an arbitrary non-TranslationUnitDecl subtree (e.g. NamespaceDecl)
        DeclNode.NamespaceDecl ns =
                fullIndex.findById(0x3L, DeclNode.NamespaceDecl.class).orElseThrow();
        AstIndex subIndex = AstIndex.of(ns);
        assertSame(ns, subIndex.root());
        assertTrue(subIndex.parentOf(ns).isEmpty());
        assertEquals("A::X::run", subIndex.qualifiedNameOf(inlineDecl));
        assertTrue(subIndex.findById(0x6L).isEmpty());

        try (InputStream in = AstIndexTest.class.getResourceAsStream("/snapshots/clang-22/full_cpp20.json")) {
            assertNotNull(in);
            DeclNode.TranslationUnitDecl cpp22Root =
                    AstParser.builder().skipImplicit().build().parse(in);
            AstIndex cpp22 = AstIndex.of(cpp22Root);
            DeclNode.FunctionDecl inspect = cpp22Root
                    .descendants(DeclNode.FunctionDecl.class)
                    .filter(f -> "inspect".equals(f.name()) && f.parentDeclContextId() != 0L)
                    .findFirst()
                    .orElseThrow();
            assertEquals("api::v1::inspect", cpp22.qualifiedNameOf(inspect));
        }
    }

    @Test
    void returnsEmptyQualifiedNameForUnnamedDeclsAndStopsOnCyclicDeclContexts() {
        String json = """
            {
              "id": "0x1",
              "kind": "TranslationUnitDecl",
              "inner": [
                {
                  "id": "0x10",
                  "kind": "NamespaceDecl",
                  "name": "ns",
                  "inner": [
                    {
                      "id": "0x20",
                      "kind": "CXXRecordDecl",
                      "name": "Box",
                      "tagUsed": "struct",
                      "completeDefinition": true,
                      "inner": [
                        { "id": "0x21", "kind": "AccessSpecDecl", "access": "public" },
                        { "id": "0x22", "kind": "StaticAssertDecl" }
                      ]
                    },
                    {
                      "id": "0x30",
                      "kind": "CXXRecordDecl",
                      "tagUsed": "struct",
                      "completeDefinition": true
                    },
                    {
                      "id": "0x40",
                      "kind": "NamespaceDecl"
                    },
                    {
                      "id": "0x50",
                      "kind": "FunctionDecl",
                      "name": "fn",
                      "type": { "qualType": "void (int)" },
                      "inner": [
                        { "id": "0x51", "kind": "ParmVarDecl", "type": { "qualType": "int" } }
                      ]
                    },
                    {
                      "id": "0x60",
                      "kind": "FunctionDecl",
                      "name": "selfCycle",
                      "parentDeclContextId": "0x60",
                      "type": { "qualType": "void ()" }
                    },
                    {
                      "id": "0x70",
                      "kind": "NamespaceDecl",
                      "name": "A",
                      "parentDeclContextId": "0x71"
                    },
                    {
                      "id": "0x71",
                      "kind": "NamespaceDecl",
                      "name": "B",
                      "parentDeclContextId": "0x70",
                      "inner": [
                        {
                          "id": "0x72",
                          "kind": "FunctionDecl",
                          "name": "leaf",
                          "parentDeclContextId": "0x71",
                          "type": { "qualType": "void ()" }
                        }
                      ]
                    }
                  ]
                }
              ]
            }
            """;

        AstIndex idx = AstIndex.of(AstParser.DEFAULT.parse(json));
        assertEquals("", idx.qualifiedNameOf(idx.findById(0x21L, DeclNode.class).orElseThrow()));
        assertEquals("", idx.qualifiedNameOf(idx.findById(0x22L, DeclNode.class).orElseThrow()));
        assertEquals("", idx.qualifiedNameOf(idx.findById(0x30L, DeclNode.class).orElseThrow()));
        assertEquals("", idx.qualifiedNameOf(idx.findById(0x40L, DeclNode.class).orElseThrow()));
        assertEquals("", idx.qualifiedNameOf(idx.findById(0x51L, DeclNode.class).orElseThrow()));

        assertEquals(
                "selfCycle",
                idx.qualifiedNameOf(idx.findById(0x60L, DeclNode.class).orElseThrow()));
        assertEquals(
                "A::B::leaf",
                idx.qualifiedNameOf(idx.findById(0x72L, DeclNode.class).orElseThrow()));
    }

    @Test
    void prefersRichestDefinitionWhenSameIdAppearsMultipleTimesAndExposesAllOccurrences() throws IOException {
        try (InputStream in = AstIndexTest.class.getResourceAsStream("/snapshots/clang-22/full_cpp20.json")) {
            assertNotNull(in);
            DeclNode.TranslationUnitDecl root =
                    AstParser.builder().skipImplicit().build().parse(in);
            AstIndex index = AstIndex.of(root);

            DeclNode.ClassTemplateSpecializationDecl resolvedBox = index.findById(
                            0xf5035e8L, DeclNode.ClassTemplateSpecializationDecl.class)
                    .orElseThrow();
            assertTrue(resolvedBox.completeDefinition());
            assertEquals(3, resolvedBox.inner().size());

            DeclNode.ClassTemplateSpecializationDecl viaRef = index.resolve(
                            new NodeRef(0xf5035e8L, "ClassTemplateSpecializationDecl", "Box", null),
                            DeclNode.ClassTemplateSpecializationDecl.class)
                    .orElseThrow();
            assertSame(resolvedBox, viaRef);

            List<AstNode> occurrences = index.findAllById(0xf5035e8L);
            assertEquals(3, occurrences.size());
            DeclNode.ClassTemplateSpecializationDecl stubOccurrence =
                    (DeclNode.ClassTemplateSpecializationDecl) occurrences.getFirst();
            assertFalse(stubOccurrence.completeDefinition());
            assertSame(resolvedBox, index.definitionOf(stubOccurrence).orElseThrow());
        }

        try (InputStream in = AstIndexTest.class.getResourceAsStream("/snapshots/clang-22/full_cpp20.json")) {
            assertNotNull(in);
            AstIndex defaultIdx = AstIndex.of(AstParser.DEFAULT.parse(in));
            DeclNode.ClassTemplateSpecializationDecl resolvedDefault = defaultIdx
                    .findById(0xf5035e8L, DeclNode.ClassTemplateSpecializationDecl.class)
                    .orElseThrow();
            assertTrue(resolvedDefault.completeDefinition());
            assertEquals(4, defaultIdx.findAllById(0xf5035e8L).size());
        }

        String scrambledJson = """
            {
              "id": "0x1",
              "kind": "TranslationUnitDecl",
              "inner": [
                {
                  "id": "0x10",
                  "kind": "ClassTemplateDecl",
                  "name": "Box",
                  "inner": [
                    { "id": "0x200", "kind": "ClassTemplateSpecializationDecl", "name": "Box" },
                    { "id": "0x200", "kind": "ClassTemplateSpecializationDecl", "name": "Box" }
                  ]
                },
                {
                  "id": "0x200",
                  "kind": "ClassTemplateSpecializationDecl",
                  "loc": { "line": 10, "col": 8 },
                  "name": "Box",
                  "tagUsed": "struct",
                  "completeDefinition": true,
                  "inner": [
                    { "id": "0x201", "kind": "FieldDecl", "name": "value", "type": { "qualType": "int" } }
                  ]
                },
                {
                  "id": "0x30",
                  "kind": "FunctionDecl",
                  "name": "trailing",
                  "inner": [
                    { "id": "0x200", "kind": "ClassTemplateSpecializationDecl", "name": "Box" }
                  ]
                }
              ]
            }
            """;

        AstIndex scrambledIdx = AstIndex.of(AstParser.DEFAULT.parse(scrambledJson));
        DeclNode.ClassTemplateSpecializationDecl best = scrambledIdx
                .findById(0x200L, DeclNode.ClassTemplateSpecializationDecl.class)
                .orElseThrow();
        assertTrue(best.completeDefinition());
        assertEquals(1, best.inner().size());
        assertEquals(4, scrambledIdx.findAllById(0x200L).size());
        assertSame(
                best,
                scrambledIdx
                        .resolve(
                                new NodeRef(0x200L, "ClassTemplateSpecializationDecl", "Box", null),
                                DeclNode.ClassTemplateSpecializationDecl.class)
                        .orElseThrow());
    }

    @Test
    void recognizesVarTemplatesUninitializedGlobalsAndInClassStaticDataMemberDefinitions() throws IOException {
        String json = """
            {
              "id": "0x1",
              "kind": "TranslationUnitDecl",
              "inner": [
                { "id": "0x10", "kind": "VarDecl", "name": "counter", "storageClass": "extern", "type": { "qualType": "int" } },
                { "id": "0x11", "kind": "VarDecl", "previousDecl": "0x10", "name": "counter", "type": { "qualType": "int" } },
                { "id": "0x12", "kind": "VarDecl", "name": "onlyExtern", "storageClass": "extern", "type": { "qualType": "int" } },
                { "id": "0x20", "kind": "VarDecl", "name": "tentativeFirst", "type": { "qualType": "int" } },
                { "id": "0x21", "kind": "VarDecl", "previousDecl": "0x20", "name": "tentativeFirst", "init": "cinit", "type": { "qualType": "int" } },
                { "id": "0x22", "kind": "VarDecl", "name": "initFirst", "init": "cinit", "type": { "qualType": "int" } },
                { "id": "0x23", "kind": "VarDecl", "previousDecl": "0x22", "name": "initFirst", "type": { "qualType": "int" } },
                {
                  "id": "0x30",
                  "kind": "CXXRecordDecl",
                  "name": "Limits",
                  "tagUsed": "struct",
                  "completeDefinition": true,
                  "inner": [
                    { "id": "0x31", "kind": "VarDecl", "name": "kMax", "storageClass": "static", "init": "cinit", "type": { "qualType": "const int" } },
                    { "id": "0x33", "kind": "VarDecl", "name": "kExpr", "storageClass": "static", "constexpr": true, "init": "cinit", "type": { "qualType": "const int" } },
                    { "id": "0x35", "kind": "VarDecl", "name": "kInline", "storageClass": "static", "inline": true, "init": "cinit", "type": { "qualType": "int" } }
                  ]
                },
                { "id": "0x32", "kind": "VarDecl", "parentDeclContextId": "0x30", "previousDecl": "0x31", "name": "kMax", "type": { "qualType": "const int" } },
                { "id": "0x34", "kind": "VarDecl", "parentDeclContextId": "0x30", "previousDecl": "0x33", "name": "kExpr", "type": { "qualType": "const int" } },
                {
                  "id": "0x40",
                  "kind": "FunctionTemplateDecl",
                  "name": "tmplFn",
                  "inner": [
                    { "id": "0x41", "kind": "TemplateTypeParmDecl", "name": "T" },
                    { "id": "0x42", "kind": "FunctionDecl", "name": "tmplFn", "type": { "qualType": "void (T)" } },
                    {
                      "id": "0x43",
                      "kind": "FunctionDecl",
                      "name": "tmplFn",
                      "TemplateInstantiationPattern": "0x42",
                      "type": { "qualType": "void (int)" },
                      "inner": [ { "id": "0x44", "kind": "CompoundStmt" } ]
                    }
                  ]
                },
                {
                  "id": "0x45",
                  "kind": "FunctionTemplateDecl",
                  "previousDecl": "0x40",
                  "name": "tmplFn",
                  "inner": [
                    { "id": "0x46", "kind": "TemplateTypeParmDecl", "name": "T" },
                    {
                      "id": "0x47",
                      "kind": "FunctionDecl",
                      "name": "tmplFn",
                      "type": { "qualType": "void (T)" },
                      "inner": [ { "id": "0x48", "kind": "CompoundStmt" } ]
                    }
                  ]
                },
                {
                  "id": "0x50",
                  "kind": "VarTemplateDecl",
                  "name": "pi",
                  "inner": [
                    { "id": "0x51", "kind": "TemplateTypeParmDecl", "name": "T" },
                    { "id": "0x52", "kind": "VarDecl", "name": "pi", "storageClass": "extern", "type": { "qualType": "const T" } },
                    { "id": "0x53", "kind": "VarTemplateSpecializationDecl", "name": "pi", "init": "cinit", "type": { "qualType": "const double" } }
                  ]
                },
                {
                  "id": "0x54",
                  "kind": "VarTemplateDecl",
                  "previousDecl": "0x50",
                  "name": "pi",
                  "inner": [
                    { "id": "0x55", "kind": "TemplateTypeParmDecl", "name": "T" },
                    { "id": "0x56", "kind": "VarDecl", "name": "pi", "init": "cinit", "type": { "qualType": "const T" } }
                  ]
                },
                {
                  "id": "0x60",
                  "kind": "TypeAliasTemplateDecl",
                  "name": "Vec",
                  "inner": [
                    { "id": "0x61", "kind": "TemplateTypeParmDecl", "name": "T" },
                    { "id": "0x62", "kind": "TypeAliasDecl", "name": "Vec", "type": { "qualType": "T" } }
                  ]
                }
              ]
            }
            """;

        AstIndex idx = AstIndex.of(AstParser.DEFAULT.parse(json));

        DeclNode.VarDecl counterDecl =
                idx.findById(0x10L, DeclNode.VarDecl.class).orElseThrow();
        DeclNode.VarDecl counterDef =
                idx.findById(0x11L, DeclNode.VarDecl.class).orElseThrow();
        assertSame(counterDef, idx.definitionOf(counterDecl).orElseThrow());
        assertTrue(idx.definitionOf(idx.findById(0x12L, DeclNode.VarDecl.class).orElseThrow())
                .isEmpty());

        DeclNode.VarDecl tentativeFirstDef =
                idx.findById(0x21L, DeclNode.VarDecl.class).orElseThrow();
        assertSame(
                tentativeFirstDef,
                idx.definitionOf(idx.findById(0x20L, DeclNode.VarDecl.class).orElseThrow())
                        .orElseThrow());
        DeclNode.VarDecl initFirstDef =
                idx.findById(0x22L, DeclNode.VarDecl.class).orElseThrow();
        assertSame(
                initFirstDef,
                idx.definitionOf(idx.findById(0x23L, DeclNode.VarDecl.class).orElseThrow())
                        .orElseThrow());

        DeclNode.VarDecl inClassConst =
                idx.findById(0x31L, DeclNode.VarDecl.class).orElseThrow();
        DeclNode.VarDecl outOfLineConst =
                idx.findById(0x32L, DeclNode.VarDecl.class).orElseThrow();
        assertSame(outOfLineConst, idx.definitionOf(inClassConst).orElseThrow());
        DeclNode.VarDecl inClassConstexpr =
                idx.findById(0x33L, DeclNode.VarDecl.class).orElseThrow();
        DeclNode.VarDecl outOfLineConstexpr =
                idx.findById(0x34L, DeclNode.VarDecl.class).orElseThrow();
        assertSame(inClassConstexpr, idx.definitionOf(outOfLineConstexpr).orElseThrow());
        DeclNode.VarDecl inClassInline =
                idx.findById(0x35L, DeclNode.VarDecl.class).orElseThrow();
        assertSame(inClassInline, idx.definitionOf(inClassInline).orElseThrow());

        DeclNode.FunctionTemplateDecl fnFwd =
                idx.findById(0x40L, DeclNode.FunctionTemplateDecl.class).orElseThrow();
        DeclNode.FunctionTemplateDecl fnDef =
                idx.findById(0x45L, DeclNode.FunctionTemplateDecl.class).orElseThrow();
        assertSame(fnDef, idx.definitionOf(fnFwd).orElseThrow());

        DeclNode.VarTemplateDecl varFwd =
                idx.findById(0x50L, DeclNode.VarTemplateDecl.class).orElseThrow();
        DeclNode.VarTemplateDecl varDef =
                idx.findById(0x54L, DeclNode.VarTemplateDecl.class).orElseThrow();
        assertSame(varDef, idx.definitionOf(varFwd).orElseThrow());

        DeclNode.TypeAliasTemplateDecl aliasTmpl =
                idx.findById(0x60L, DeclNode.TypeAliasTemplateDecl.class).orElseThrow();
        assertSame(aliasTmpl, idx.definitionOf(aliasTmpl).orElseThrow());

        try (InputStream in = AstIndexTest.class.getResourceAsStream("/snapshots/clang-22/full_cpp20.json")) {
            assertNotNull(in);
            AstIndex cpp22 = AstIndex.of(AstParser.DEFAULT.parse(in));
            DeclNode.ClassTemplateDecl boxFwd =
                    cpp22.findById(0xf5030f8L, DeclNode.ClassTemplateDecl.class).orElseThrow();
            DeclNode.ClassTemplateDecl boxDef =
                    cpp22.findById(0xf5032b0L, DeclNode.ClassTemplateDecl.class).orElseThrow();
            assertSame(boxDef, cpp22.definitionOf(boxFwd).orElseThrow());
            assertSame(boxFwd, cpp22.firstDeclarationOf(boxDef));
            assertEquals(List.of(boxFwd, boxDef), cpp22.redeclarationsOf(boxFwd));

            List<AstNode> boxSpecOccurrences = cpp22.findAllById(0xf5035e8L);
            assertEquals(4, boxSpecOccurrences.size());
            List<DeclNode> distinctFirst = boxSpecOccurrences.stream()
                    .map(DeclNode.class::cast)
                    .map(cpp22::firstDeclarationOf)
                    .distinct()
                    .toList();
            assertEquals(1, distinctFirst.size());
            assertEquals(
                    1,
                    boxSpecOccurrences.stream()
                            .map(DeclNode.class::cast)
                            .map(cpp22::redeclarationsOf)
                            .distinct()
                            .count());
        }
    }

    @Test
    void respectsLinkageSpecVarDeclarationsTemplateWrappersEmptyEnumsAndSubtreeBoundaries() {
        String json = """
            {
              "id": "0x1",
              "kind": "TranslationUnitDecl",
              "inner": [
                {
                  "id": "0x10",
                  "kind": "LinkageSpecDecl",
                  "language": "C",
                  "inner": [
                    { "id": "0x11", "kind": "VarDecl", "name": "foo", "type": { "qualType": "int" } }
                  ]
                },
                {
                  "id": "0x20",
                  "kind": "LinkageSpecDecl",
                  "language": "C",
                  "hasBraces": true,
                  "inner": [
                    { "id": "0x21", "kind": "VarDecl", "name": "bar", "type": { "qualType": "int" } },
                    { "id": "0x22", "kind": "VarDecl", "name": "qux", "storageClass": "extern", "type": { "qualType": "int" } }
                  ]
                },
                {
                  "id": "0x30",
                  "kind": "LinkageSpecDecl",
                  "language": "C",
                  "inner": [
                    { "id": "0x31", "kind": "VarDecl", "name": "baz", "init": "cinit", "type": { "qualType": "int" } }
                  ]
                },
                {
                  "id": "0x40",
                  "kind": "CXXRecordDecl",
                  "name": "X",
                  "tagUsed": "struct",
                  "completeDefinition": true,
                  "inner": [
                    {
                      "id": "0x41",
                      "kind": "VarTemplateDecl",
                      "name": "data",
                      "inner": [
                        { "id": "0x42", "kind": "TemplateTypeParmDecl", "name": "T" },
                        { "id": "0x43", "kind": "VarDecl", "name": "data", "storageClass": "static", "type": { "qualType": "T" } }
                      ]
                    },
                    {
                      "id": "0x44",
                      "kind": "VarTemplateDecl",
                      "name": "inlineData",
                      "inner": [
                        { "id": "0x45", "kind": "TemplateTypeParmDecl", "name": "T" },
                        { "id": "0x46", "kind": "VarDecl", "name": "inlineData", "storageClass": "static", "inline": true, "init": "cinit", "type": { "qualType": "T" } }
                      ]
                    }
                  ]
                },
                {
                  "id": "0x47",
                  "kind": "VarTemplateDecl",
                  "parentDeclContextId": "0x40",
                  "previousDecl": "0x41",
                  "name": "data",
                  "inner": [
                    { "id": "0x48", "kind": "TemplateTypeParmDecl", "name": "T" },
                    { "id": "0x49", "kind": "VarDecl", "name": "data", "init": "list", "type": { "qualType": "T" } }
                  ]
                },
                { "id": "0x50", "kind": "EnumDecl", "name": "Empty", "scopedEnumTag": "class" },
                { "id": "0x51", "kind": "EnumDecl", "previousDecl": "0x50", "name": "Empty", "scopedEnumTag": "class" }
              ]
            }
            """;

        AstIndex idx = AstIndex.of(AstParser.DEFAULT.parse(json));

        assertTrue(idx.definitionOf(idx.findById(0x11L, DeclNode.VarDecl.class).orElseThrow())
                .isEmpty());
        DeclNode.VarDecl bar = idx.findById(0x21L, DeclNode.VarDecl.class).orElseThrow();
        assertSame(bar, idx.definitionOf(bar).orElseThrow());
        assertTrue(idx.definitionOf(idx.findById(0x22L, DeclNode.VarDecl.class).orElseThrow())
                .isEmpty());
        DeclNode.VarDecl baz = idx.findById(0x31L, DeclNode.VarDecl.class).orElseThrow();
        assertSame(baz, idx.definitionOf(baz).orElseThrow());

        DeclNode.VarTemplateDecl inClassDataTmpl =
                idx.findById(0x41L, DeclNode.VarTemplateDecl.class).orElseThrow();
        DeclNode.VarDecl inClassDataVar =
                idx.findById(0x43L, DeclNode.VarDecl.class).orElseThrow();
        DeclNode.VarTemplateDecl outOfLineDataTmpl =
                idx.findById(0x47L, DeclNode.VarTemplateDecl.class).orElseThrow();
        DeclNode.VarDecl outOfLineDataVar =
                idx.findById(0x49L, DeclNode.VarDecl.class).orElseThrow();

        assertSame(outOfLineDataTmpl, idx.definitionOf(inClassDataTmpl).orElseThrow());
        assertTrue(idx.definitionOf(inClassDataVar).isEmpty());
        assertSame(outOfLineDataVar, idx.definitionOf(outOfLineDataVar).orElseThrow());

        // Indexing record X directly preserves class scope; indexing inClassDataVar alone loses enclosing RecordDecl.
        DeclNode.CXXRecordDecl recordX =
                idx.findById(0x40L, DeclNode.CXXRecordDecl.class).orElseThrow();
        AstIndex recordSubIdx = AstIndex.of(recordX);
        assertTrue(recordSubIdx.definitionOf(inClassDataTmpl).isEmpty());
        assertTrue(recordSubIdx.definitionOf(inClassDataVar).isEmpty());
        AstIndex isolatedVarIdx = AstIndex.of(inClassDataVar);
        assertTrue(isolatedVarIdx.parentOf(inClassDataVar).isEmpty());

        DeclNode.VarTemplateDecl inlineDataTmpl =
                idx.findById(0x44L, DeclNode.VarTemplateDecl.class).orElseThrow();
        DeclNode.VarDecl inlineDataVar =
                idx.findById(0x46L, DeclNode.VarDecl.class).orElseThrow();
        assertSame(inlineDataTmpl, idx.definitionOf(inlineDataTmpl).orElseThrow());
        assertSame(inlineDataVar, idx.definitionOf(inlineDataVar).orElseThrow());

        DeclNode.EnumDecl emptyFwd =
                idx.findById(0x50L, DeclNode.EnumDecl.class).orElseThrow();
        DeclNode.EnumDecl emptyDef =
                idx.findById(0x51L, DeclNode.EnumDecl.class).orElseThrow();
        assertTrue(idx.definitionOf(emptyFwd).isEmpty());
        assertTrue(idx.definitionOf(emptyDef).isEmpty());

        // Broken redeclaration chain after filtering still reports visible chain with previousDeclId() != 0L.
        String filteredJson = """
            {
              "id": "0x1",
              "kind": "TranslationUnitDecl",
              "inner": [
                { "id": "0x200", "kind": "FunctionDecl", "previousDecl": "0x100", "loc": { "file": "b.h", "line": 1, "col": 1 }, "name": "f", "type": { "qualType": "void ()" }, "inner": [ { "id": "0x201", "kind": "CompoundStmt" } ] }
              ]
            }
            """;
        AstIndex filteredIdx = AstIndex.of(AstParser.DEFAULT.parse(filteredJson));
        DeclNode.FunctionDecl partial =
                filteredIdx.findById(0x200L, DeclNode.FunctionDecl.class).orElseThrow();
        assertSame(partial, filteredIdx.firstDeclarationOf(partial));
        assertNotEquals(0L, filteredIdx.firstDeclarationOf(partial).previousDeclId());
    }
}
