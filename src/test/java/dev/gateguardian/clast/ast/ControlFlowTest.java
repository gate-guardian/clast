// SPDX-License-Identifier: Apache-2.0

package dev.gateguardian.clast.ast;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.gateguardian.clast.AstParser;
import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import org.junit.jupiter.api.Test;

class ControlFlowTest {
    @Test
    void resolvesControlFlowSlotsAndNullNodePlaceholdersFromClang22Snapshot() throws IOException {
        DeclNode.TranslationUnitDecl tu;
        try (InputStream in = ControlFlowTest.class.getResourceAsStream("/snapshots/clang-22/full_cpp20.json")) {
            assertNotNull(in);
            tu = AstParser.builder().skipImplicit().build().parse(in);
        }

        DeclNode.FunctionDecl evalAll = tu.descendants(DeclNode.FunctionDecl.class)
                .filter(f -> "eval_all".equals(f.name())
                        && f.descendants(StmtNode.CompoundStmt.class).findAny().isPresent())
                .findFirst()
                .orElseThrow();

        List<StmtNode.ForStmt> fors =
                evalAll.descendants(StmtNode.ForStmt.class).toList();
        assertEquals(2, fors.size());
        StmtNode.ForStmt emptyFor = fors.getFirst();
        assertEquals(5, emptyFor.inner().size());
        assertSame(NullNode.INSTANCE, emptyFor.inner().get(0));
        assertSame(NullNode.INSTANCE, emptyFor.inner().get(1));
        assertNull(emptyFor.init());
        assertNull(emptyFor.conditionVariable());
        assertNull(emptyFor.condition());
        assertNull(emptyFor.increment());
        assertInstanceOf(StmtNode.CompoundStmt.class, emptyFor.body());

        StmtNode.ForStmt countedFor = fors.get(1);
        assertInstanceOf(StmtNode.DeclStmt.class, countedFor.init());
        assertNull(countedFor.conditionVariable());
        assertInstanceOf(ExprNode.BinaryOperator.class, countedFor.condition());
        assertInstanceOf(ExprNode.UnaryOperator.class, countedFor.increment());
        assertInstanceOf(StmtNode.CompoundStmt.class, countedFor.body());

        StmtNode.CXXForRangeStmt forRange =
                evalAll.descendants(StmtNode.CXXForRangeStmt.class).findFirst().orElseThrow();
        assertInstanceOf(StmtNode.DeclStmt.class, forRange.init());
        assertNotNull(forRange.rangeStmt());
        assertNotNull(forRange.loopVariable());
        assertInstanceOf(StmtNode.CompoundStmt.class, forRange.body());

        List<StmtNode.IfStmt> ifs = evalAll.descendants(StmtNode.IfStmt.class).toList();
        StmtNode.IfStmt constexprIf =
                ifs.stream().filter(StmtNode.IfStmt::isConstexpr).findFirst().orElseThrow();
        assertTrue(constexprIf.hasElse());
        assertNotNull(constexprIf.condition());
        assertNotNull(constexprIf.thenBranch());
        assertNotNull(constexprIf.elseBranch());

        StmtNode.IfStmt initVarIf =
                ifs.stream().filter(StmtNode.IfStmt::hasInit).findFirst().orElseThrow();
        assertTrue(initVarIf.hasVar());
        assertInstanceOf(StmtNode.DeclStmt.class, initVarIf.init());
        assertInstanceOf(StmtNode.DeclStmt.class, initVarIf.conditionVariable());
        assertNotNull(initVarIf.condition());
        assertNotNull(initVarIf.thenBranch());
        assertNull(initVarIf.elseBranch());

        StmtNode.SwitchStmt sw =
                evalAll.descendants(StmtNode.SwitchStmt.class).findFirst().orElseThrow();
        assertTrue(sw.hasInit());
        assertInstanceOf(StmtNode.DeclStmt.class, sw.init());
        assertNotNull(sw.condition());
        assertInstanceOf(StmtNode.CompoundStmt.class, sw.body());

        StmtNode.CaseStmt rangeCase =
                sw.descendants(StmtNode.CaseStmt.class).findFirst().orElseThrow();
        assertTrue(rangeCase.isGNURange());
        assertNotNull(rangeCase.lhs());
        assertNotNull(rangeCase.rhs());
        assertInstanceOf(ExprNode.CompoundAssignOperator.class, rangeCase.subStmt());

        StmtNode.WhileStmt whileStmt =
                evalAll.descendants(StmtNode.WhileStmt.class).findFirst().orElseThrow();
        assertTrue(whileStmt.hasVar());
        assertInstanceOf(StmtNode.DeclStmt.class, whileStmt.conditionVariable());
        assertNotNull(whileStmt.condition());
        assertInstanceOf(StmtNode.CompoundStmt.class, whileStmt.body());

        StmtNode.DoStmt doStmt =
                evalAll.descendants(StmtNode.DoStmt.class).findFirst().orElseThrow();
        assertInstanceOf(StmtNode.CompoundStmt.class, doStmt.body());
        assertInstanceOf(ExprNode.BinaryOperator.class, doStmt.condition());
    }

    @Test
    void resolvesConstevalIfStmtWithoutConditionSlotAcrossNormalNegatedAndElseVariants() {
        String json = """
            {
              "id": "0x1",
              "kind": "TranslationUnitDecl",
              "inner": [
                {
                  "id": "0x10",
                  "kind": "IfStmt",
                  "isConsteval": true,
                  "hasElse": true,
                  "inner": [
                    {
                      "id": "0x11",
                      "kind": "CompoundStmt",
                      "inner": [{ "id": "0x12", "kind": "ReturnStmt", "inner": [{ "id": "0x13", "kind": "IntegerLiteral", "value": "1" }] }]
                    },
                    {
                      "id": "0x14",
                      "kind": "CompoundStmt",
                      "inner": [{ "id": "0x15", "kind": "ReturnStmt", "inner": [{ "id": "0x16", "kind": "IntegerLiteral", "value": "2" }] }]
                    }
                  ]
                },
                {
                  "id": "0x20",
                  "kind": "IfStmt",
                  "isConsteval": true,
                  "inner": [
                    {
                      "id": "0x21",
                      "kind": "CompoundStmt",
                      "inner": [{ "id": "0x22", "kind": "ReturnStmt", "inner": [{ "id": "0x23", "kind": "IntegerLiteral", "value": "3" }] }]
                    }
                  ]
                },
                {
                  "id": "0x30",
                  "kind": "IfStmt",
                  "isConsteval": true,
                  "constevalIsNegated": true,
                  "hasElse": true,
                  "inner": [
                    {
                      "id": "0x31",
                      "kind": "CompoundStmt",
                      "inner": [{ "id": "0x32", "kind": "ReturnStmt", "inner": [{ "id": "0x33", "kind": "IntegerLiteral", "value": "4" }] }]
                    },
                    {
                      "id": "0x34",
                      "kind": "CompoundStmt",
                      "inner": [{ "id": "0x35", "kind": "ReturnStmt", "inner": [{ "id": "0x36", "kind": "IntegerLiteral", "value": "5" }] }]
                    }
                  ]
                },
                {
                  "id": "0x40",
                  "kind": "IfStmt",
                  "isConsteval": true,
                  "constevalIsNegated": true,
                  "inner": [
                    {
                      "id": "0x41",
                      "kind": "CompoundStmt",
                      "inner": [{ "id": "0x42", "kind": "ReturnStmt", "inner": [{ "id": "0x43", "kind": "IntegerLiteral", "value": "6" }] }]
                    }
                  ]
                }
              ]
            }
            """;

        List<StmtNode.IfStmt> ifs = AstParser.DEFAULT.parse(json).inner().stream()
                .map(StmtNode.IfStmt.class::cast)
                .toList();
        assertEquals(4, ifs.size());

        StmtNode.IfStmt withElse = ifs.get(0);
        assertTrue(withElse.isConsteval());
        assertNull(withElse.condition());
        assertEquals("1", firstLiteralValue(withElse.thenBranch()));
        assertEquals("2", firstLiteralValue(withElse.elseBranch()));

        StmtNode.IfStmt noElse = ifs.get(1);
        assertTrue(noElse.isConsteval());
        assertNull(noElse.condition());
        assertEquals("3", firstLiteralValue(noElse.thenBranch()));
        assertNull(noElse.elseBranch());

        StmtNode.IfStmt negatedWithElse = ifs.get(2);
        assertTrue(negatedWithElse.isConsteval());
        assertTrue(negatedWithElse.constevalIsNegated());
        assertNull(negatedWithElse.condition());
        assertEquals("4", firstLiteralValue(negatedWithElse.thenBranch()));
        assertEquals("5", firstLiteralValue(negatedWithElse.elseBranch()));

        StmtNode.IfStmt negatedNoElse = ifs.get(3);
        assertTrue(negatedNoElse.isConsteval());
        assertTrue(negatedNoElse.constevalIsNegated());
        assertNull(negatedNoElse.condition());
        assertEquals("6", firstLiteralValue(negatedNoElse.thenBranch()));
        assertNull(negatedNoElse.elseBranch());
    }

    private static String firstLiteralValue(AstNode branch) {
        assertNotNull(branch);
        return branch.descendants(ExprNode.IntegerLiteral.class)
                .findFirst()
                .orElseThrow()
                .value();
    }
}
