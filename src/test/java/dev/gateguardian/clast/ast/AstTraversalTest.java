// SPDX-License-Identifier: Apache-2.0

package dev.gateguardian.clast.ast;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.gateguardian.clast.AstIndex;
import dev.gateguardian.clast.AstParser;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.RandomAccess;
import java.util.Spliterator;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class AstTraversalTest {
    @Test
    void decodesAndTraversesFiveThousandDeepNestedExpressionAndRawAttributesWithoutStackOverflow() {
        int depth = 5_000;
        StringBuilder json = new StringBuilder(depth * 80);
        json.append("{\"id\":\"0x1\",\"kind\":\"TranslationUnitDecl\",\"inner\":[");
        json.append(
                "{\"id\":\"0x2\",\"kind\":\"VarDecl\",\"name\":\"big\",\"type\":{\"qualType\":\"int\"},\"inner\":[");
        for (int i = 0; i < depth; i++) {
            json.append("{\"id\":\"0x")
                    .append(Integer.toHexString(0x100 + i))
                    .append("\",\"kind\":\"BinaryOperator\",\"opcode\":\"+\",\"inner\":[");
        }
        json.append("{\"id\":\"0x99999\",\"kind\":\"IntegerLiteral\",\"value\":\"1\"}");
        for (int i = 0; i < depth; i++) {
            json.append("]}");
        }
        json.append("]}]}");

        DeclNode.TranslationUnitDecl root = AstParser.DEFAULT.parse(json.toString());
        AstIndex index = AstIndex.of(root);
        assertEquals(depth + 1L, root.descendants(ExprNode.class).count());

        ExprNode.IntegerLiteral firstLiteral =
                root.descendants(ExprNode.IntegerLiteral.class).findFirst().orElseThrow();
        assertEquals("1", firstLiteral.value());

        List<AstNode> ancestors = index.ancestorsOf(firstLiteral).toList();
        assertEquals(depth + 2, ancestors.size());
        assertEquals("TranslationUnitDecl", ancestors.getLast().kind());

        AtomicInteger enters = new AtomicInteger();
        AtomicInteger exits = new AtomicInteger();
        root.walk(AstWalker.of(
                n -> {
                    enters.incrementAndGet();
                    return AstWalker.Action.CONTINUE;
                },
                n -> exits.incrementAndGet()));
        assertEquals(depth + 3, enters.get());
        assertEquals(depth + 3, exits.get());

        StringBuilder rawJson = new StringBuilder(depth * 14);
        rawJson.append("{\"id\":\"0x1\",\"kind\":\"TranslationUnitDecl\",\"inner\":[");
        rawJson.append("{\"id\":\"0x2\",\"kind\":\"CustomUnknown\",\"deep\":");
        for (int i = 0; i < depth; i++) {
            rawJson.append("{\"a\":[");
        }
        rawJson.append("42");
        for (int i = 0; i < depth; i++) {
            rawJson.append("]}");
        }
        rawJson.append("}]}");

        AstIndex rawIdx =
                AstIndex.of(AstParser.builder().retainRawAttributes().build().parse(rawJson.toString()));
        UnknownNode unk = rawIdx.findById(0x2L, UnknownNode.class).orElseThrow();
        assertInstanceOf(Map.class, unk.rawAttributes().get("deep"));
    }

    @Test
    void walkSupportsContinueSkipChildrenAndStopActions() {
        String json = """
            {
              "id": "0x1",
              "kind": "TranslationUnitDecl",
              "inner": [
                {
                  "id": "0x2",
                  "kind": "NamespaceDecl",
                  "name": "keep",
                  "inner": [
                    { "id": "0x3", "kind": "VarDecl", "name": "v1", "type": { "qualType": "int" } }
                  ]
                },
                {
                  "id": "0x4",
                  "kind": "NamespaceDecl",
                  "name": "skip",
                  "inner": [
                    { "id": "0x5", "kind": "VarDecl", "name": "v2", "type": { "qualType": "int" } }
                  ]
                },
                {
                  "id": "0x6",
                  "kind": "NamespaceDecl",
                  "name": "stopHere",
                  "inner": [
                    { "id": "0x7", "kind": "VarDecl", "name": "v3", "type": { "qualType": "int" } }
                  ]
                },
                {
                  "id": "0x8",
                  "kind": "NamespaceDecl",
                  "name": "afterStop"
                }
              ]
            }
            """;

        DeclNode.TranslationUnitDecl root = AstParser.DEFAULT.parse(json);
        List<String> events = new ArrayList<>();
        root.walk(new AstWalker() {
            @Override
            public Action enter(AstNode node) {
                if (node instanceof DeclNode.NamespaceDecl ns) {
                    if ("skip".equals(ns.name())) {
                        events.add("prune:skip");
                        return Action.SKIP_CHILDREN;
                    }
                    if ("stopHere".equals(ns.name())) {
                        events.add("stop:stopHere");
                        return Action.STOP;
                    }
                }
                events.add("enter:" + node.kind());
                return Action.CONTINUE;
            }

            @Override
            public void exit(AstNode node) {
                events.add("exit:" + node.kind());
            }
        });

        assertEquals(
                List.of(
                        "enter:TranslationUnitDecl",
                        "enter:NamespaceDecl",
                        "enter:VarDecl",
                        "exit:VarDecl",
                        "exit:NamespaceDecl",
                        "prune:skip",
                        "stop:stopHere"),
                events);
        assertFalse(events.stream().anyMatch(e -> e.contains("afterStop")));
        assertNotNull(root.descendants(DeclNode.VarDecl.class)
                .filter(v -> "v1".equals(v.name()))
                .findFirst()
                .orElse(null));
    }

    @Test
    void skipsNullNodePlaceholdersInTraversalAndAstIndexParentLookup() {
        String json = """
            {
              "id": "0x1",
              "kind": "TranslationUnitDecl",
              "inner": [
                {
                  "id": "0x10",
                  "kind": "FunctionDecl",
                  "name": "loop_fn",
                  "type": { "qualType": "void ()" },
                  "inner": [
                    {
                      "id": "0x20",
                      "kind": "ForStmt",
                      "inner": [
                        {},
                        {},
                        {},
                        {},
                        { "id": "0x30", "kind": "CompoundStmt" }
                      ]
                    }
                  ]
                }
              ]
            }
            """;

        DeclNode.TranslationUnitDecl root = AstParser.DEFAULT.parse(json);
        AstIndex index = AstIndex.of(root);
        StmtNode.ForStmt forStmt =
                root.descendants(StmtNode.ForStmt.class).findFirst().orElseThrow();
        assertEquals(5, forStmt.inner().size());
        assertSame(NullNode.INSTANCE, forStmt.inner().get(0));
        assertTrue(index.parentOf(NullNode.INSTANCE).isEmpty());

        List<AstNode> desc = forStmt.descendants().toList();
        assertEquals(1, desc.size());
        assertEquals("CompoundStmt", desc.getFirst().kind());

        assertEquals(List.of(), NullNode.INSTANCE.selfAndDescendants().toList());

        List<String> visited = new ArrayList<>();
        forStmt.walk(node -> {
            visited.add(node.kind());
            return AstWalker.Action.CONTINUE;
        });
        assertEquals(List.of("ForStmt", "CompoundStmt"), visited);
    }

    @Test
    void executesToStringHashCodeAndEqualsWithoutStackOverflowOnFiveThousandDeepTrees() {
        int depth = 5_000;
        StringBuilder deepStmt = new StringBuilder(depth * 48);
        deepStmt.append("{\"id\":\"0x1\",\"kind\":\"TranslationUnitDecl\",\"inner\":[");
        for (int i = 0; i < depth; i++) {
            deepStmt.append("{\"id\":\"0x")
                    .append(Integer.toHexString(0x100 + i))
                    .append("\",\"kind\":\"CompoundStmt\",\"inner\":[");
        }
        deepStmt.append("{\"id\":\"0x99999\",\"kind\":\"ReturnStmt\"}");
        for (int i = 0; i < depth; i++) {
            deepStmt.append("]}");
        }
        deepStmt.append("]}");

        DeclNode.TranslationUnitDecl parsedA = AstParser.DEFAULT.parse(deepStmt.toString());
        DeclNode.TranslationUnitDecl parsedB = AstParser.DEFAULT.parse(deepStmt.toString());
        StmtNode rootA = (StmtNode) parsedA.inner().getFirst();
        StmtNode rootB = (StmtNode) parsedB.inner().getFirst();

        assertTrue(rootA.toString().contains("children=1"), rootA.toString());
        assertEquals(rootA, rootA);
        assertEquals(rootA.hashCode(), rootA.hashCode());
        assertNotEquals(rootA, rootB);

        // Deep nested rawAttributes map must also handle identity toString/hashCode/equals without StackOverflowError.
        StringBuilder deepRaw = new StringBuilder(depth * 14);
        deepRaw.append("{\"id\":\"0x1\",\"kind\":\"TranslationUnitDecl\",\"inner\":[");
        deepRaw.append("{\"id\":\"0x2\",\"kind\":\"CustomUnknown\",\"deep\":");
        for (int i = 0; i < depth; i++) {
            deepRaw.append("{\"a\":[");
        }
        deepRaw.append("42");
        for (int i = 0; i < depth; i++) {
            deepRaw.append("]}");
        }
        deepRaw.append("}]}");

        AstNode rawA = AstParser.builder()
                .retainRawAttributes()
                .build()
                .parse(deepRaw.toString())
                .inner()
                .getFirst();
        AstNode rawB = AstParser.builder()
                .retainRawAttributes()
                .build()
                .parse(deepRaw.toString())
                .inner()
                .getFirst();
        assertEquals(rawA, rawA);
        assertEquals(rawA.hashCode(), rawA.hashCode());
        assertNotEquals(rawA, rawB);
        assertNotNull(rawA.toString());
    }

    @Test
    @SuppressWarnings("NullAway")
    void enforcesSpliteratorNonNullActionContractOnDfsStreams() {
        DeclNode.TranslationUnitDecl root = AstParser.DEFAULT.parse(
                "{\"id\":\"0x1\",\"kind\":\"TranslationUnitDecl\",\"inner\":[{\"id\":\"0x2\",\"kind\":\"VarDecl\",\"name\":\"x\"}]}");

        Spliterator<AstNode> desc = root.descendants().spliterator();
        assertThrows(NullPointerException.class, () -> desc.tryAdvance(null));
        assertThrows(NullPointerException.class, () -> desc.forEachRemaining(null));
        assertTrue(desc.tryAdvance(n -> {}));
        assertFalse(desc.tryAdvance(n -> {}));
        assertThrows(NullPointerException.class, () -> desc.tryAdvance(null));
        assertThrows(NullPointerException.class, () -> desc.forEachRemaining(null));

        Spliterator<AstNode> empty = NullNode.INSTANCE.selfAndDescendants().spliterator();
        assertThrows(NullPointerException.class, () -> empty.tryAdvance(null));
        assertThrows(NullPointerException.class, () -> empty.forEachRemaining(null));
    }

    @Test
    void providesZeroCopyRandomAccessChildrenViewWhenArrayFillerIsPresent() {
        int initCount = 200;
        StringBuilder json = new StringBuilder(initCount * 60);
        json.append("{\"id\":\"0x1\",\"kind\":\"TranslationUnitDecl\",\"inner\":[")
                .append("{\"id\":\"0x10\",\"kind\":\"InitListExpr\",\"type\":{\"qualType\":\"int[201]\"},")
                .append(
                        "\"array_filler\":[{\"id\":\"0x11\",\"kind\":\"ImplicitValueInitExpr\",\"type\":{\"qualType\":\"int\"}}");
        for (int i = 0; i < initCount; i++) {
            json.append(",{\"id\":\"0x")
                    .append(Integer.toHexString(0x100 + i))
                    .append("\",\"kind\":\"IntegerLiteral\",\"type\":{\"qualType\":\"int\"},\"value\":\"")
                    .append(i)
                    .append("\"}");
        }
        json.append("]}]}");

        DeclNode.TranslationUnitDecl root = AstParser.DEFAULT.parse(json.toString());
        ExprNode.InitListExpr initList = (ExprNode.InitListExpr) root.inner().getFirst();
        List<AstNode> children = initList.children();
        assertInstanceOf(RandomAccess.class, children);
        assertEquals(initCount + 1, children.size());
        assertSame(initList.arrayFiller(), children.getFirst());
        assertSame(initList.inner().get(0), children.get(1));
        assertSame(initList.inner().get(initCount - 1), children.get(initCount));
        assertThrows(UnsupportedOperationException.class, () -> children.add(NullNode.INSTANCE));
        assertThrows(UnsupportedOperationException.class, () -> children.remove(0));

        assertEquals(initCount + 1L, initList.descendants().count());
        assertSame(initList, AstIndex.of(root).parentOf(initList.arrayFiller()).orElseThrow());
    }
}
