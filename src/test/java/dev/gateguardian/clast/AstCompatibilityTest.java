// SPDX-License-Identifier: Apache-2.0

package dev.gateguardian.clast;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.gateguardian.clast.ast.AccessSpecifier;
import dev.gateguardian.clast.ast.AstNode;
import dev.gateguardian.clast.ast.AttrNode;
import dev.gateguardian.clast.ast.CommentNode;
import dev.gateguardian.clast.ast.DeclNode;
import dev.gateguardian.clast.ast.ExprNode;
import dev.gateguardian.clast.ast.StmtNode;
import dev.gateguardian.clast.ast.TypeNode;
import dev.gateguardian.clast.ast.UnknownNode;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.core.ObjectReadContext;
import tools.jackson.core.json.JsonFactory;

class AstCompatibilityTest {
    @Test
    void parsesRealClangCSnapshotIncludingStmtExprTypeCommentAndDeclNodes() throws IOException {
        DeclNode.TranslationUnitDecl root;
        try (InputStream in = resource("/snapshots/clang-19/sample_c.json")) {
            root = AstParser.builder().skipImplicit().build().parse(in);
        }
        AstIndex index = AstIndex.of(root);

        DeclNode.RecordDecl point = root.descendants(DeclNode.RecordDecl.class)
                .filter(r -> "Point".equals(r.name()) && r.completeDefinition())
                .findFirst()
                .orElseThrow();
        assertTrue(point.isStruct());
        assertTrue(point.inner().stream().anyMatch(CommentNode.FullComment.class::isInstance));
        assertTrue(point.inner().stream().anyMatch(DeclNode.FieldDecl.class::isInstance));

        DeclNode.TypedefDecl pointTd = root.descendants(DeclNode.TypedefDecl.class)
                .filter(td -> "Point".equals(td.name()))
                .findFirst()
                .orElseThrow();
        TypeNode.RecordType recType =
                pointTd.descendants(TypeNode.RecordType.class).findFirst().orElseThrow();
        DeclNode.RecordDecl resolvedPoint =
                index.resolve(recType.decl(), DeclNode.RecordDecl.class).orElseThrow();
        assertEquals(point.id(), index.definitionOf(resolvedPoint).orElseThrow().id());

        DeclNode.FunctionDecl addFn = root.descendants(DeclNode.FunctionDecl.class)
                .filter(f -> "add_values".equals(f.name()))
                .findFirst()
                .orElseThrow();
        assertTrue(addFn.descendants(StmtNode.CompoundStmt.class).findAny().isPresent());
        assertTrue(addFn.descendants(StmtNode.IfStmt.class).findAny().isPresent());
        assertTrue(addFn.descendants(StmtNode.ReturnStmt.class).findAny().isPresent());
        assertTrue(addFn.descendants(ExprNode.BinaryOperator.class).findAny().isPresent());
        assertTrue(addFn.descendants(CommentNode.ParamCommandComment.class)
                .findAny()
                .isPresent());

        ExprNode.DeclRefExpr sumRef = addFn.descendants(ExprNode.DeclRefExpr.class)
                .filter(r -> r.referencedDecl() != null
                        && "sum".equals(r.referencedDecl().name()))
                .findFirst()
                .orElseThrow();
        DeclNode.VarDecl sumVar =
                index.resolve(sumRef.referencedDecl(), DeclNode.VarDecl.class).orElseThrow();
        assertEquals("sum", sumVar.name());
    }

    @Test
    void parsesRealClangCpp20SnapshotWithNamespacesClassesTemplatesAndMethods() throws IOException {
        DeclNode.TranslationUnitDecl root;
        try (InputStream in = resource("/snapshots/clang-19/sample_cpp20.json")) {
            root = AstParser.builder().skipImplicit().build().parse(in);
        }
        AstIndex index = AstIndex.of(root);

        DeclNode.LinkageSpecDecl externC =
                root.descendants(DeclNode.LinkageSpecDecl.class).findFirst().orElseThrow();
        assertEquals("C", externC.language());

        DeclNode.NamespaceDecl demoNs = root.descendants(DeclNode.NamespaceDecl.class)
                .filter(ns -> "demo".equals(ns.name()))
                .findFirst()
                .orElseThrow();

        DeclNode.EnumDecl colorEnum =
                demoNs.descendants(DeclNode.EnumDecl.class).findFirst().orElseThrow();
        assertTrue(colorEnum.isScoped());
        assertEquals("class", colorEnum.scopedEnumTag());
        assertEquals("unsigned char", colorEnum.fixedUnderlyingType().qualType());
        assertEquals("demo::Color", index.qualifiedNameOf(colorEnum));

        DeclNode.RecordDecl boxClass = demoNs.descendants(DeclNode.RecordDecl.class)
                .filter(r -> "Box".equals(r.name()) && r.completeDefinition())
                .findFirst()
                .orElseThrow();
        assertTrue(boxClass.isCxx());
        assertTrue(boxClass.isClass());
        assertEquals(1, boxClass.bases().size());
        assertEquals(AccessSpecifier.PUBLIC, boxClass.bases().getFirst().access());
        assertEquals("demo::Box", index.qualifiedNameOf(boxClass));

        DeclNode.CXXMethodDecl runMethod = boxClass.descendants(DeclNode.CXXMethodDecl.class)
                .filter(m -> "run".equals(m.name()))
                .findFirst()
                .orElseThrow();
        assertEquals("demo::Box::run", index.qualifiedNameOf(runMethod));
        assertTrue(runMethod.descendants(StmtNode.ForStmt.class).findAny().isPresent());
        assertTrue(runMethod.descendants(ExprNode.CallExpr.class).findAny().isPresent());
    }

    @Test
    void supportsClang16And18Snapshots() throws IOException {
        DeclNode.TranslationUnitDecl root16;
        try (InputStream in = resource("/snapshots/clang-16/compat.json")) {
            root16 = AstParser.builder().retainRawAttributes().build().parse(in);
        }
        AstIndex idx16 = AstIndex.of(root16);
        DeclNode.EnumDecl mode =
                root16.descendants(DeclNode.EnumDecl.class).findFirst().orElseThrow();
        assertEquals("class", mode.scopedEnumTag());
        assertEquals("unsigned short", mode.fixedUnderlyingType().qualType());

        DeclNode.ConceptDecl concept = root16.descendants(DeclNode.ConceptDecl.class)
                .filter(d -> "Integral".equals(d.name()))
                .findFirst()
                .orElseThrow();
        assertEquals("Integral", concept.name());
        assertEquals(Path.of("/tmp/clang16/api.hpp"), concept.loc().effectivePath());
        assertEquals("Integral", idx16.qualifiedNameOf(concept));

        AstIndex idx18;
        try (InputStream in = resource("/snapshots/clang-18/compat.json")) {
            idx18 = AstIndex.of(AstParser.DEFAULT.parse(in));
        }
        DeclNode.RecordDecl fwd =
                idx18.findById(0x100L, DeclNode.RecordDecl.class).orElseThrow();
        DeclNode.RecordDecl def = idx18.definitionOf(fwd).orElseThrow();
        assertEquals(0x103L, def.id());
        assertSame(fwd, idx18.firstDeclarationOf(def));
        assertTrue(def.completeDefinition());
        assertTrue(def.inner().stream().anyMatch(AttrNode.PackedAttr.class::isInstance));
    }

    @Test
    void parsesClang22FullCpp20SnapshotWithZeroOtherFallbacks() throws IOException {
        for (String path : List.of("/snapshots/clang-19/sample_c.json", "/snapshots/clang-19/sample_cpp20.json")) {
            try (InputStream in = resource(path)) {
                DeclNode.TranslationUnitDecl root =
                        AstParser.builder().skipImplicit().build().parse(in);
                assertZeroOtherFallbacks(root, path);
                assertEquals(List.of(), root.descendants(UnknownNode.class).toList());
            }
        }

        DeclNode.TranslationUnitDecl tu;
        try (InputStream in = resource("/snapshots/clang-22/full_cpp20.json")) {
            tu = AstParser.builder().skipImplicit().build().parse(in);
        }
        AstIndex index = AstIndex.of(tu);
        assertZeroOtherFallbacks(tu, "/snapshots/clang-22/full_cpp20.json");
        assertEquals(
                Map.of("CompoundRequirement", 1L, "TemplateArgument", 5L),
                tu.descendants(UnknownNode.class).collect(Collectors.groupingBy(AstNode::kind, Collectors.counting())));

        DeclNode.ConceptDecl concept = tu.descendants(DeclNode.ConceptDecl.class)
                .filter(c -> "IntegralLike".equals(c.name()))
                .findFirst()
                .orElseThrow();
        assertTrue(concept.descendants(ExprNode.RequiresExpr.class).findAny().isPresent());

        DeclNode.ClassTemplateSpecializationDecl boxInt = tu.descendants(DeclNode.ClassTemplateSpecializationDecl.class)
                .filter(s ->
                        s.completeDefinition() && s.inner().stream().anyMatch(DeclNode.FieldDecl.class::isInstance))
                .findFirst()
                .orElseThrow();
        assertInstanceOf(DeclNode.CXXRecordDecl.class, boxInt);
        assertInstanceOf(DeclNode.RecordDecl.class, boxInt);
        assertTrue(boxInt.toString().startsWith("ClassTemplateSpecializationDecl["), boxInt.toString());

        DeclNode.ClassTemplatePartialSpecializationDecl boxPtr = tu.descendants(
                        DeclNode.ClassTemplatePartialSpecializationDecl.class)
                .findFirst()
                .orElseThrow();
        assertInstanceOf(DeclNode.ClassTemplateSpecializationDecl.class, boxPtr);

        DeclNode.CXXRecordDecl derived = tu.descendants(DeclNode.CXXRecordDecl.class)
                .filter(r -> "Derived".equals(r.name()) && r.completeDefinition())
                .findFirst()
                .orElseThrow();
        assertTrue(derived.toString().startsWith("CXXRecordDecl["), derived.toString());
        assertEquals(1, derived.bases().size());
        assertEquals(AccessSpecifier.PUBLIC, derived.bases().getFirst().access());
        assertTrue(derived.inner().stream().anyMatch(AttrNode.FinalAttr.class::isInstance));
        assertTrue(derived.inner().stream().anyMatch(DeclNode.FriendDecl.class::isInstance));

        DeclNode.CXXRecordDecl packedHeader = tu.descendants(DeclNode.CXXRecordDecl.class)
                .filter(r -> "PackedHeader".equals(r.name()) && r.completeDefinition())
                .findFirst()
                .orElseThrow();
        assertTrue(packedHeader.inner().stream().anyMatch(AttrNode.PackedAttr.class::isInstance));
        AttrNode.AlignedAttr aligned = packedHeader.inner().stream()
                .filter(AttrNode.AlignedAttr.class::isInstance)
                .map(AttrNode.AlignedAttr.class::cast)
                .findFirst()
                .orElseThrow();
        assertEquals(16, aligned.alignment());

        DeclNode.CXXMethodDecl computeMethod = derived.descendants(DeclNode.CXXMethodDecl.class)
                .filter(m -> "compute".equals(m.name()))
                .findFirst()
                .orElseThrow();
        assertInstanceOf(DeclNode.FunctionDecl.class, computeMethod);
        assertTrue(computeMethod.toString().startsWith("CXXMethodDecl["), computeMethod.toString());
        assertTrue(computeMethod.inner().stream().anyMatch(AttrNode.OverrideAttr.class::isInstance));
        assertTrue(computeMethod.inner().stream().anyMatch(AttrNode.WarnUnusedResultAttr.class::isInstance));

        DeclNode.FunctionDecl legacyLog = tu.descendants(DeclNode.FunctionDecl.class)
                .filter(f -> "legacy_log".equals(f.name()))
                .findFirst()
                .orElseThrow();
        AttrNode.DeprecatedAttr depAttr = legacyLog.inner().stream()
                .filter(AttrNode.DeprecatedAttr.class::isInstance)
                .map(AttrNode.DeprecatedAttr.class::cast)
                .findFirst()
                .orElseThrow();
        assertEquals("use modern_fn", depAttr.message());
        AttrNode.VisibilityAttr visAttr = legacyLog.inner().stream()
                .filter(AttrNode.VisibilityAttr.class::isInstance)
                .map(AttrNode.VisibilityAttr.class::cast)
                .findFirst()
                .orElseThrow();
        assertEquals("default", visAttr.visibility());
        AttrNode.SectionAttr secAttr = legacyLog.inner().stream()
                .filter(AttrNode.SectionAttr.class::isInstance)
                .map(AttrNode.SectionAttr.class::cast)
                .findFirst()
                .orElseThrow();
        assertEquals(".rodata.clast", secAttr.sectionName());
        assertTrue(legacyLog.inner().stream().anyMatch(AttrNode.FormatAttr.class::isInstance));

        ExprNode.CXXThisExpr thisExpr = computeMethod
                .descendants(ExprNode.CXXThisExpr.class)
                .findFirst()
                .orElseThrow();
        assertFalse(thisExpr.isImplicit());

        ExprNode.MemberExpr memberExpr = computeMethod
                .descendants(ExprNode.MemberExpr.class)
                .filter(m -> "factor".equals(m.memberName()))
                .findFirst()
                .orElseThrow();
        assertTrue(memberExpr.isArrow());
        DeclNode.FieldDecl factorField = index.findById(memberExpr.referencedMemberDeclId(), DeclNode.FieldDecl.class)
                .orElseThrow();
        assertEquals("factor", factorField.name());

        ExprNode.CompoundAssignOperator plusEq = computeMethod
                .descendants(ExprNode.CompoundAssignOperator.class)
                .findFirst()
                .orElseThrow();
        assertInstanceOf(ExprNode.BinaryOperator.class, plusEq);
        assertEquals("+=", plusEq.opcode());

        DeclNode.FunctionDecl evalAll = tu.descendants(DeclNode.FunctionDecl.class)
                .filter(f -> "eval_all".equals(f.name())
                        && f.descendants(StmtNode.CompoundStmt.class).findAny().isPresent())
                .findFirst()
                .orElseThrow();
        ExprNode.CXXStaticCastExpr staticCast = evalAll.descendants(ExprNode.CXXStaticCastExpr.class)
                .findFirst()
                .orElseThrow();
        assertInstanceOf(ExprNode.CXXNamedCastExpr.class, (AstNode) staticCast);
        assertInstanceOf(ExprNode.CastExpr.class, (AstNode) staticCast);
        assertTrue(evalAll.descendants(ExprNode.CXXNullPtrLiteralExpr.class)
                .findAny()
                .isPresent());
        assertTrue(evalAll.descendants(ExprNode.CXXNewExpr.class).findAny().isPresent());
        assertTrue(evalAll.descendants(ExprNode.CXXDeleteExpr.class).findAny().isPresent());
        assertTrue(evalAll.descendants(ExprNode.LambdaExpr.class).findAny().isPresent());
        assertTrue(evalAll.descendants(StmtNode.CXXTryStmt.class).findAny().isPresent());
        assertTrue(evalAll.descendants(StmtNode.CXXCatchStmt.class).findAny().isPresent());

        DeclNode.FunctionTemplateDecl evalTmpl = tu.descendants(DeclNode.FunctionTemplateDecl.class)
                .filter(f -> "eval_all".equals(f.name()))
                .findFirst()
                .orElseThrow();
        assertTrue(evalTmpl.descendants(CommentNode.FullComment.class).findAny().isPresent());
        assertTrue(evalTmpl.descendants(CommentNode.ParamCommandComment.class)
                .findAny()
                .isPresent());
        assertTrue(evalTmpl.descendants(CommentNode.BlockCommandComment.class)
                .findAny()
                .isPresent());
        assertTrue(evalTmpl.descendants(CommentNode.VerbatimBlockComment.class)
                .findAny()
                .isPresent());
        assertTrue(evalTmpl.descendants(CommentNode.VerbatimBlockLineComment.class)
                .findAny()
                .isPresent());
        assertTrue(evalTmpl.descendants(CommentNode.HTMLStartTagComment.class)
                .findAny()
                .isPresent());
        assertTrue(evalTmpl.descendants(CommentNode.HTMLEndTagComment.class)
                .findAny()
                .isPresent());

        assertTrue(tu.descendants(DeclNode.class).anyMatch(DeclNode::isUsed));
        assertTrue(tu.descendants(DeclNode.class).anyMatch(DeclNode::isReferenced));
    }

    @Test
    void decodesTypeAliasDeclIdInSampleCSnapshotAndAuditsAllRealSnapshotJsonKeys() throws IOException {
        try (InputStream in = resource("/snapshots/clang-19/sample_c.json")) {
            DeclNode.TranslationUnitDecl cRoot = AstParser.DEFAULT.parse(in);
            AstIndex cIdx = AstIndex.of(cRoot);
            List<DeclNode.TypedefNameDecl> aliasedDecls = cRoot.descendants(DeclNode.TypedefNameDecl.class)
                    .filter(td -> td.type().typeAliasDeclId() != 0L)
                    .toList();
            assertFalse(aliasedDecls.isEmpty());
            for (DeclNode.TypedefNameDecl td : aliasedDecls) {
                assertInstanceOf(
                        DeclNode.TypedefNameDecl.class,
                        cIdx.findById(td.type().typeAliasDeclId()).orElseThrow());
            }
        }

        // Independently verify every JSON attribute emitted on AST nodes across real Clang 19 & 22 snapshots is
        // accounted for in schema/clang-fields.json (modeled or explicitly ignored).
        Set<String> allowedKeys = loadAllowedSnapshotKeysFromFieldsConfig(Path.of("schema/clang-fields.json"));
        JsonFactory factory = new JsonFactory();
        List<String> unmapped = new ArrayList<>();
        for (String snap : List.of(
                "/snapshots/clang-19/sample_c.json",
                "/snapshots/clang-19/sample_cpp20.json",
                "/snapshots/clang-22/full_cpp20.json")) {
            try (InputStream in = resource(snap);
                    JsonParser parser = factory.createParser(ObjectReadContext.empty(), in)) {
                collectUnmappedSnapshotKeys(parser, snap, allowedKeys, unmapped);
            }
        }
        assertEquals(List.of(), unmapped, "Unexpected unmapped Clang JSON attribute(s) across snapshots");
    }

    private static Set<String> loadAllowedSnapshotKeysFromFieldsConfig(Path configPath) throws IOException {
        Set<String> allowed = new HashSet<>(
                List.of("id", "kind", "loc", "range", "isImplicit", "implicit", "isInvalid", "inner", "array_filler"));
        String json = Files.readString(configPath, StandardCharsets.UTF_8);
        JsonFactory factory = new JsonFactory();
        try (JsonParser p = factory.createParser(ObjectReadContext.empty(), json)) {
            if (p.nextToken() != JsonToken.START_OBJECT) {
                return allowed;
            }
            while (p.nextToken() == JsonToken.PROPERTY_NAME) {
                String topKey = p.currentName();
                JsonToken val = p.nextToken();
                switch (topKey) {
                    case "ignoredDumperKeys" -> readStringArrayInto(p, val, allowed);
                    case "categoryBaseFields", "nodeFields" -> {
                        if (val == JsonToken.START_OBJECT) {
                            while (p.nextToken() == JsonToken.PROPERTY_NAME) {
                                JsonToken arrTok = p.nextToken();
                                if (arrTok == JsonToken.START_ARRAY) {
                                    while (p.nextToken() != JsonToken.END_ARRAY) {
                                        if (p.currentToken() == JsonToken.START_OBJECT) {
                                            readFieldDescriptorKeys(p, allowed);
                                        } else {
                                            p.skipChildren();
                                        }
                                    }
                                } else {
                                    p.skipChildren();
                                }
                            }
                        } else {
                            p.skipChildren();
                        }
                    }
                    default -> p.skipChildren();
                }
            }
        }
        return allowed;
    }

    private static void readFieldDescriptorKeys(JsonParser p, Set<String> out) {
        String name = null;
        String jsonKey = null;
        while (p.nextToken() == JsonToken.PROPERTY_NAME) {
            String k = p.currentName();
            JsonToken v = p.nextToken();
            if ("name".equals(k) && v == JsonToken.VALUE_STRING) {
                name = p.getString();
            } else if ("jsonKey".equals(k) && v == JsonToken.VALUE_STRING) {
                jsonKey = p.getString();
            } else {
                p.skipChildren();
            }
        }
        String primary = jsonKey != null ? jsonKey : name;
        if (primary != null) {
            out.add(primary);
        }
    }

    private static void readStringArrayInto(JsonParser p, JsonToken tok, Set<String> out) {
        if (tok != JsonToken.START_ARRAY) {
            p.skipChildren();
            return;
        }
        while (p.nextToken() != JsonToken.END_ARRAY) {
            if (p.currentToken() == JsonToken.VALUE_STRING) {
                out.add(p.getString());
            } else {
                p.skipChildren();
            }
        }
    }

    private static void collectUnmappedSnapshotKeys(
            JsonParser parser, String snap, Set<String> allowedKeys, List<String> unmapped) {
        if (parser.nextToken() != JsonToken.START_OBJECT) {
            return;
        }
        Deque<Boolean> inNodeObjStack = new ArrayDeque<>();
        inNodeObjStack.push(true);
        while (!inNodeObjStack.isEmpty()) {
            boolean inNodeObj = inNodeObjStack.peek();
            JsonToken t = parser.nextToken();
            if (t == null) {
                break;
            }
            if (inNodeObj) {
                if (t == JsonToken.END_OBJECT) {
                    inNodeObjStack.pop();
                } else if (t == JsonToken.PROPERTY_NAME) {
                    String key = parser.currentName();
                    JsonToken val = parser.nextToken();
                    if (("inner".equals(key) || "array_filler".equals(key)) && val == JsonToken.START_ARRAY) {
                        inNodeObjStack.push(false);
                    } else {
                        if (!allowedKeys.contains(key)) {
                            unmapped.add(snap + ":" + key);
                        }
                        if (val == JsonToken.START_OBJECT || val == JsonToken.START_ARRAY) {
                            parser.skipChildren();
                        }
                    }
                }
            } else {
                if (t == JsonToken.END_ARRAY) {
                    inNodeObjStack.pop();
                } else if (t == JsonToken.START_OBJECT) {
                    inNodeObjStack.push(true);
                } else if (t == JsonToken.START_ARRAY) {
                    parser.skipChildren();
                }
            }
        }
    }

    private static void assertZeroOtherFallbacks(DeclNode.TranslationUnitDecl root, String sourcePath) {
        List<String> others = root.descendants()
                .filter(n -> n instanceof DeclNode.OtherDecl
                        || n instanceof StmtNode.OtherStmt
                        || n instanceof ExprNode.OtherExpr
                        || n instanceof TypeNode.OtherType
                        || n instanceof AttrNode.OtherAttr
                        || n instanceof CommentNode.OtherComment)
                .map(n -> n.getClass().getSimpleName() + ":" + n.kind())
                .distinct()
                .toList();
        assertEquals(List.of(), others, "Unexpected Other* fallback nodes in " + sourcePath);
    }

    private static InputStream resource(String path) {
        InputStream in = AstCompatibilityTest.class.getResourceAsStream(path);
        assertNotNull(in, "Missing test resource: " + path);
        return in;
    }
}
