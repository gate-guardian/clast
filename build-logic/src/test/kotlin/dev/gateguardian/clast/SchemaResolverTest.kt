// SPDX-License-Identifier: Apache-2.0

package dev.gateguardian.clast

import java.io.File
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SchemaResolverTest {
    @Test
    fun filtersExclusionsPrunesEmptyAbstractsAndMergesSyntheticNodes() {
        val upstream =
            UpstreamNodesFile(
                schemaVersion = 2,
                clangVersion = "22.1.8",
                llvmTag = "llvmorg-22.1.8",
                sourceChecksums = mapOf("DeclNodes.td" to "abc"),
                categories =
                    mapOf(
                        AstCategory.DECL to
                            listOf(
                                UpstreamNode("Named", "NamedDecl", isAbstract = true),
                                UpstreamNode("Function", "FunctionDecl", parent = "NamedDecl"),
                                UpstreamNode("ObjCMethod", "ObjCMethodDecl", parent = "NamedDecl"),
                                UpstreamNode("EmptyAbstract", "EmptyAbstractDecl", isAbstract = true),
                            ),
                        AstCategory.STMT to listOf(UpstreamNode("CompoundStmt", "CompoundStmt")),
                        AstCategory.EXPR to listOf(UpstreamNode("IntegerLiteral", "IntegerLiteral")),
                        AstCategory.TYPE to listOf(UpstreamNode("BuiltinType", "BuiltinType")),
                        AstCategory.ATTR to
                            listOf(
                                UpstreamNode("HLSLBase", "HLSLBase", isAbstract = true, langOpts = listOf("HLSL")),
                                UpstreamNode("WeirdSub", "WeirdSubAttr", parent = "HLSLBase"),
                                UpstreamNode("Packed", "PackedAttr"),
                            ),
                        AstCategory.COMMENT to listOf(UpstreamNode("FullComment", "FullComment")),
                    ),
            )
        val config =
            FieldsConfig(
                excludedPrefixes = listOf("ObjC"),
                excludedLangOpts = setOf("HLSL"),
                syntheticNodes =
                    mapOf(
                        AstCategory.TYPE to listOf(SyntheticNodeConfig(kind = "QualType", javaName = "QualTypeNode"))
                    ),
            )

        val resolved = SchemaResolver.resolve(upstream, config)
        val declNames = resolved.nodesByCategory.getValue(AstCategory.DECL).map { it.javaName }
        assertEquals(listOf("NamedDecl", "FunctionDecl"), declNames)

        val attrNames = resolved.nodesByCategory.getValue(AstCategory.ATTR).map { it.javaName }
        assertEquals(listOf("PackedAttr"), attrNames)

        val typeNames = resolved.nodesByCategory.getValue(AstCategory.TYPE).map { it.javaName }
        assertEquals(listOf("BuiltinType", "QualTypeNode"), typeNames)
    }

    @Test
    fun infersNullabilityBoxingAndDisambiguatedBufferSlots() {
        val upstream =
            UpstreamNodesFile(
                schemaVersion = 2,
                clangVersion = "22.1.8",
                llvmTag = "llvmorg-22.1.8",
                sourceChecksums = mapOf("DeclNodes.td" to "abc"),
                categories =
                    mapOf(
                        AstCategory.DECL to
                            listOf(
                                UpstreamNode("Namespace", "NamespaceDecl"),
                                UpstreamNode("Function", "FunctionDecl"),
                                UpstreamNode("Var", "VarDecl"),
                            ),
                        AstCategory.STMT to listOf(UpstreamNode("CompoundStmt", "CompoundStmt")),
                        AstCategory.EXPR to
                            listOf(
                                UpstreamNode("IntegerLiteral", "IntegerLiteral"),
                                UpstreamNode("CharacterLiteral", "CharacterLiteral"),
                                UpstreamNode("CXXBoolLiteralExpr", "CXXBoolLiteralExpr"),
                            ),
                        AstCategory.TYPE to listOf(UpstreamNode("VectorType", "VectorType")),
                        AstCategory.ATTR to listOf(UpstreamNode("Packed", "PackedAttr")),
                        AstCategory.COMMENT to listOf(UpstreamNode("FullComment", "FullComment")),
                    ),
            )
        val config =
            FieldsConfig(
                nodeFields =
                    mapOf(
                        "NamespaceDecl" to listOf(FieldConfig("isInline", FieldKind.BOOLEAN)),
                        "FunctionDecl" to
                            listOf(
                                FieldConfig("name", FieldKind.STRING, defaultExpr = "\"\""),
                                FieldConfig("isInline", FieldKind.BOOLEAN, jsonKey = "inline"),
                            ),
                        "VarDecl" to listOf(FieldConfig("isInline", FieldKind.BOOLEAN, jsonKey = "inline")),
                        "IntegerLiteral" to listOf(FieldConfig("value", FieldKind.STRING)),
                        "CharacterLiteral" to listOf(FieldConfig("value", FieldKind.LONG, nullable = true)),
                        "CXXBoolLiteralExpr" to listOf(FieldConfig("value", FieldKind.BOOLEAN)),
                        "VectorType" to listOf(FieldConfig("numElements", FieldKind.INT, nullable = true)),
                    )
            )

        val resolved = SchemaResolver.resolve(upstream, config)
        val ns = resolved.nodesByCategory.getValue(AstCategory.DECL).first { it.javaName == "NamespaceDecl" }
        val fn = resolved.nodesByCategory.getValue(AstCategory.DECL).first { it.javaName == "FunctionDecl" }
        val varDecl = resolved.nodesByCategory.getValue(AstCategory.DECL).first { it.javaName == "VarDecl" }

        val nsInlineSlot = ns.ownFields.single().bufferSlot
        val fnInlineSlot = fn.ownFields.first { it.name == "isInline" }.bufferSlot
        val varInlineSlot = varDecl.ownFields.single().bufferSlot
        assertFalse(nsInlineSlot == fnInlineSlot)
        assertEquals(fnInlineSlot, varInlineSlot)
        assertFalse(fn.ownFields.first { it.name == "name" }.nullable)

        val exprs = resolved.nodesByCategory.getValue(AstCategory.EXPR).associateBy { it.javaName }
        val intValSlot = exprs.getValue("IntegerLiteral").ownFields.single().bufferSlot
        val charValSlot = exprs.getValue("CharacterLiteral").ownFields.single().bufferSlot
        val boolValSlot = exprs.getValue("CXXBoolLiteralExpr").ownFields.single().bufferSlot
        assertEquals(3, setOf(intValSlot, charValSlot, boolValSlot).size)

        val vecField = resolved.nodesByCategory.getValue(AstCategory.TYPE).single().ownFields.single()
        assertTrue(vecField.nullable)
        assertEquals("numElements", vecField.jsonKey)
    }

    @Test
    fun rejectsInvalidNonNullableReferencesAndHierarchyErrors() {
        val validUpstream =
            UpstreamNodesFile(
                schemaVersion = 2,
                clangVersion = "22.1.8",
                llvmTag = "llvmorg-22.1.8",
                sourceChecksums = mapOf("DeclNodes.td" to "abc"),
                categories =
                    mapOf(
                        AstCategory.DECL to listOf(UpstreamNode("Function", "FunctionDecl")),
                        AstCategory.STMT to listOf(UpstreamNode("CompoundStmt", "CompoundStmt")),
                        AstCategory.EXPR to listOf(UpstreamNode("IntegerLiteral", "IntegerLiteral")),
                        AstCategory.TYPE to listOf(UpstreamNode("BuiltinType", "BuiltinType")),
                        AstCategory.ATTR to listOf(UpstreamNode("Packed", "PackedAttr")),
                        AstCategory.COMMENT to listOf(UpstreamNode("FullComment", "FullComment")),
                    ),
            )
        assertThrows(IllegalArgumentException::class.java) {
            SchemaResolver.resolve(
                validUpstream,
                FieldsConfig(
                    nodeFields =
                        mapOf("FunctionDecl" to listOf(FieldConfig("name", FieldKind.STRING, nullable = false)))
                ),
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            SchemaResolver.resolve(
                validUpstream,
                FieldsConfig(
                    nodeFields =
                        mapOf("FunctionDecl" to listOf(FieldConfig("idList", FieldKind.INT_LIST, nullable = true)))
                ),
            )
        }

        val brokenParent =
            validUpstream.copy(
                categories =
                    validUpstream.categories +
                        (AstCategory.DECL to listOf(UpstreamNode("Orphan", "OrphanDecl", parent = "MissingDecl")))
            )
        assertThrows(IllegalArgumentException::class.java) { SchemaResolver.resolve(brokenParent, FieldsConfig()) }
    }

    @Test
    fun resolvesRealProjectSchemaWithZeroUnmappedDumperKeys() {
        val nodesFile = File("../schema/clang-nodes.json")
        val fieldsFile = File("../schema/clang-fields.json")
        val upstream = UpstreamNodesFile.fromJson(nodesFile.readText())
        val config = FieldsConfig.fromJson(fieldsFile.readText())

        val resolved = SchemaResolver.resolve(upstream, config)
        val totalNodes = resolved.nodesByCategory.values.sumOf { it.size }
        val concreteNodes = resolved.nodesByCategory.values.sumOf { list -> list.count { !it.isAbstract } }
        assertEquals(647, totalNodes)
        assertEquals(608, concreteNodes)

        val audit = SchemaResolver.auditDumperCoverage(upstream, config, resolved)
        assertEquals(emptyList<String>(), audit.unmappedKeys)
        assertEquals(emptyList<String>(), audit.staleIgnoredKeys)

        val trackedByKey = resolved.trackedKeys.associateBy { it.jsonKey }
        assertEquals(1, trackedByKey.getValue("type").fields.size)
        assertEquals(1, trackedByKey.getValue("name").fields.size)
        assertEquals(1, trackedByKey.getValue("tagUsed").fields.size)

        val fieldDecoder =
            DecoderGenerator.generateSources(resolved).first { it.relativePath.endsWith("FieldDecoder.java") }.content
        val typeCase = fieldDecoder.substringAfter("case \"type\" ->").substringBefore("case ")
        assertTrue(typeCase.contains("JsonValues.readQualType"), typeCase)
        val tagUsedCase = fieldDecoder.substringAfter("case \"tagUsed\" ->").substringBefore("case ")
        assertTrue(tagUsedCase.contains("ctx.intern(parser.getString())"), tagUsedCase)
        val nameCase = fieldDecoder.substringAfter("case \"name\" ->").substringBefore("case ")
        assertFalse(nameCase.contains("ctx.intern("), nameCase)
        assertTrue(fieldDecoder.contains("static boolean isLocationKey(String key)"), fieldDecoder)
        assertTrue(fieldDecoder.contains("static boolean isLocationContainerKey(String key)"), fieldDecoder)
        assertTrue(fieldDecoder.contains("\"attrLoc\".equals(key)"), fieldDecoder)
        assertTrue(fieldDecoder.contains("\"defaultArg\""), fieldDecoder)
        assertTrue(fieldDecoder.contains("\"explicitTemplateArgs\""), fieldDecoder)
        assertTrue(fieldDecoder.contains("\"templateArgsAsWritten\""), fieldDecoder)
        assertTrue(fieldDecoder.contains("InputCoercionException"), fieldDecoder)

        val declModel =
            ModelGenerator.generateSources(resolved).first { it.relativePath.endsWith("DeclNode.java") }.content
        assertTrue(declModel.contains("boolean isUsed();"), declModel)
        assertTrue(declModel.contains("boolean isReferenced();"), declModel)
        assertTrue(declModel.contains("abstract static class DeclBase extends AbstractAstNode"), declModel)
        assertTrue(
            declModel.contains("static final class FunctionDeclImpl extends DeclBase implements DeclNode.FunctionDecl"),
            declModel,
        )

        val exprModel =
            ModelGenerator.generateSources(resolved).first { it.relativePath.endsWith("ExprNode.java") }.content
        assertTrue(exprModel.contains("new PrependedList(filler, in)"), exprModel)

        val decoderSources = DecoderGenerator.generateSources(resolved).associateBy { it.relativePath }
        val nodeBuffer = decoderSources.getValue("dev/gateguardian/clast/internal/NodeBuffer.java").content
        assertTrue(nodeBuffer.contains("freezeBases()"), nodeBuffer)
        val nodeFactory = decoderSources.getValue("dev/gateguardian/clast/ast/NodeFactory.java").content
        assertTrue(nodeFactory.contains("b.freezeInnerWithFiller()"), nodeFactory)
        assertTrue(nodeFactory.contains("InitListExprImpl(") && nodeFactory.contains("b.arrayFiller, b.freezeInner()"))
    }

    @Test
    fun enforcesReservedNamesSingleSlotInternConsistencyMultiSlotKindChecksAndBoxedDefaults() {
        val baseUpstream =
            UpstreamNodesFile(
                schemaVersion = 2,
                clangVersion = "22.1.8",
                llvmTag = "llvmorg-22.1.8",
                sourceChecksums = mapOf("DeclNodes.td" to "abc"),
                categories =
                    mapOf(
                        AstCategory.DECL to
                            listOf(
                                UpstreamNode("Function", "FunctionDecl"),
                                UpstreamNode("ParmVar", "ParmVarDecl"),
                            ),
                        AstCategory.STMT to listOf(UpstreamNode("CompoundStmt", "CompoundStmt")),
                        AstCategory.EXPR to listOf(UpstreamNode("IntegerLiteral", "IntegerLiteral")),
                        AstCategory.TYPE to listOf(UpstreamNode("BuiltinType", "BuiltinType")),
                        AstCategory.ATTR to listOf(UpstreamNode("Packed", "PackedAttr")),
                        AstCategory.COMMENT to listOf(UpstreamNode("FullComment", "FullComment")),
                    ),
            )

        // Conflicting intern flags on the same bufferSlot must fail.
        assertThrows(IllegalArgumentException::class.java) {
            SchemaResolver.resolve(
                baseUpstream,
                FieldsConfig(
                    nodeFields =
                        mapOf(
                            "FunctionDecl" to listOf(FieldConfig("name", FieldKind.STRING, intern = false)),
                            "ParmVarDecl" to listOf(FieldConfig("name", FieldKind.STRING, intern = true)),
                        )
                ),
            )
        }

        // Reserved AstNode member collisions must fail.
        assertThrows(IllegalArgumentException::class.java) {
            SchemaResolver.resolve(
                baseUpstream,
                FieldsConfig(nodeFields = mapOf("FunctionDecl" to listOf(FieldConfig("kind", FieldKind.STRING)))),
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            SchemaResolver.resolve(
                baseUpstream,
                FieldsConfig(nodeFields = mapOf("FunctionDecl" to listOf(FieldConfig("inner", FieldKind.STRING)))),
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            SchemaResolver.resolve(
                baseUpstream,
                FieldsConfig(nodeFields = mapOf("FunctionDecl" to listOf(FieldConfig("children", FieldKind.STRING)))),
            )
        }

        // CORE_AST_NODE_KEYS without interfaceDefaultOnly must fail.
        assertThrows(IllegalArgumentException::class.java) {
            SchemaResolver.resolve(
                baseUpstream,
                FieldsConfig(
                    nodeFields =
                        mapOf("FunctionDecl" to listOf(FieldConfig("customId", FieldKind.STRING, jsonKey = "id")))
                ),
            )
        }

        // Multi-slot TrackedKey using non-scalar FieldKind must fail.
        assertThrows(IllegalArgumentException::class.java) {
            SchemaResolver.resolve(
                baseUpstream,
                FieldsConfig(
                    nodeFields =
                        mapOf(
                            "FunctionDecl" to
                                listOf(FieldConfig("payload", FieldKind.STRING, jsonKey = "sharedPayload")),
                            "ParmVarDecl" to
                                listOf(FieldConfig("payloadType", FieldKind.QUAL_TYPE, jsonKey = "sharedPayload")),
                        )
                ),
            )
        }

        // Non-nullable reference field with interfaceDefaultOnly=true and defaultExpr=null must fail.
        assertThrows(IllegalArgumentException::class.java) {
            SchemaResolver.resolve(
                baseUpstream,
                FieldsConfig(
                    categoryBaseFields =
                        mapOf(
                            AstCategory.DECL to
                                listOf(
                                    FieldConfig(
                                        "label",
                                        FieldKind.STRING,
                                        nullable = false,
                                        interfaceDefaultOnly = true,
                                    )
                                )
                        )
                ),
            )
        }

        // NodeBuffer reserved field names must be disambiguated; primitive defaults must stay isolated and emit default
        // methods for interfaceDefaultOnly base fields even without explicit defaultExpr.
        val resolved =
            SchemaResolver.resolve(
                baseUpstream,
                FieldsConfig(
                    categoryBaseFields =
                        mapOf(
                            AstCategory.DECL to
                                listOf(FieldConfig("bases", FieldKind.BASE_SPECIFIER_LIST, interfaceDefaultOnly = true))
                        ),
                    nodeFields =
                        mapOf(
                            "FunctionDecl" to
                                listOf(
                                    FieldConfig("rawAttributes", FieldKind.STRING, jsonKey = "fnRawAttr"),
                                    FieldConfig("arrayFiller", FieldKind.BOOLEAN, jsonKey = "fnArrayFiller"),
                                    FieldConfig("retainRaw", FieldKind.BOOLEAN, jsonKey = "fnRetainRaw"),
                                    FieldConfig("dirtyMask", FieldKind.BOOLEAN, jsonKey = "fnDirtyMask"),
                                    FieldConfig("canOverflow", FieldKind.BOOLEAN, defaultExpr = "true"),
                                    FieldConfig("arity", FieldKind.INT, defaultExpr = "7"),
                                ),
                            "ParmVarDecl" to
                                listOf(FieldConfig("canOverflowFlag", FieldKind.BOOLEAN, jsonKey = "canOverflow")),
                        ),
                ),
            )

        val slotNames = resolved.bufferSlots.map { it.name }.toSet()
        assertFalse("rawAttributes" in slotNames)
        assertFalse("arrayFiller" in slotNames)
        assertFalse("retainRaw" in slotNames)
        assertFalse("dirtyMask" in slotNames)
        assertTrue(resolved.bufferSlots.first { it.name == "arity" }.nullable)
        assertFalse(resolved.bufferSlots.first { it.name == "canOverflowFlag" }.defaultExpr == "true")

        val generatedDecoder = DecoderGenerator.generateSources(resolved).associateBy { it.relativePath }
        val nodeBuffer = generatedDecoder.getValue("dev/gateguardian/clast/internal/NodeBuffer.java").content
        val fieldDecoder = generatedDecoder.getValue("dev/gateguardian/clast/internal/FieldDecoder.java").content
        val nodeFactory = generatedDecoder.getValue("dev/gateguardian/clast/ast/NodeFactory.java").content
        assertTrue(nodeBuffer.contains("public long dirtyMask;"), nodeBuffer)
        assertTrue(nodeBuffer.contains("private void resetDirtySlots()"), nodeBuffer)
        val canOverflowCase = fieldDecoder.substringAfter("case \"canOverflow\" ->").substringBefore("default ->")
        assertTrue(canOverflowCase.contains("buf.canOverflow = b"), canOverflowCase)
        assertTrue(canOverflowCase.contains("buf.canOverflowFlag = b"), canOverflowCase)
        assertTrue(fieldDecoder.contains("buf.retainRaw"), fieldDecoder)
        assertTrue(fieldDecoder.contains("skipOrRetainRaw"), fieldDecoder)
        assertTrue(fieldDecoder.contains("dirtyMask |="), fieldDecoder)
        assertFalse(fieldDecoder.contains("ctx.retainRawAttributes()"), fieldDecoder)
        assertTrue(nodeFactory.contains("b.canOverflow != null ? b.canOverflow : true"), nodeFactory)
        assertTrue(nodeFactory.contains("b.arity != null ? b.arity : 7"), nodeFactory)
        assertTrue(nodeFactory.contains("static boolean isKnownKind(String kind)"), nodeFactory)

        val generatedModels = ModelGenerator.generateSources(resolved).associateBy { it.relativePath }
        val declModel = generatedModels.getValue("dev/gateguardian/clast/ast/DeclNode.java").content
        assertTrue(declModel.contains("default List<BaseSpecifier> bases()"), declModel)
        assertTrue(declModel.contains("sealed interface FunctionDecl"), declModel)
        assertTrue(declModel.contains("final class DeclImpls"), declModel)
        assertTrue(
            declModel.contains(
                "static final class FunctionDeclImpl extends AbstractAstNode implements DeclNode.FunctionDecl"
            ),
            declModel,
        )
        assertFalse("dev/gateguardian/clast/ast/AstNodeSupport.java" in generatedModels)
    }

    @Test
    fun auditsPerNodeDumperCoverageDetectsRemovedMappingAndStaleIgnores() {
        val nodesFile = File("../schema/clang-nodes.json")
        val fieldsFile = File("../schema/clang-fields.json")
        val upstream = UpstreamNodesFile.fromJson(nodesFile.readText())
        val config = FieldsConfig.fromJson(fieldsFile.readText())

        // Removing TypedefNameDecl.type must fail per-node audit even though FunctionDecl and VarDecl still map "type".
        val withoutTypedefType =
            config.copy(
                nodeFields =
                    config.nodeFields.mapValues { (owner, list) ->
                        if (owner == "TypedefNameDecl") list.filterNot { it.name == "type" } else list
                    }
            )
        val missingTypedefResolved = SchemaResolver.resolve(upstream, withoutTypedefType)
        val missingTypedefAudit =
            SchemaResolver.auditDumperCoverage(upstream, withoutTypedefType, missingTypedefResolved)
        assertTrue("VisitTypedefDecl:type" in missingTypedefAudit.unmappedKeys, missingTypedefAudit.toString())
        assertTrue("VisitTypeAliasDecl:type" in missingTypedefAudit.unmappedKeys, missingTypedefAudit.toString())

        // Stale ignored key must be reported explicitly.
        val withStaleAux =
            config.copy(ignoredAuxiliaryVisitors = config.ignoredAuxiliaryVisitors + "NonExistentAuxVisitor")
        val staleAuxResolved = SchemaResolver.resolve(upstream, withStaleAux)
        val staleAuxAudit = SchemaResolver.auditDumperCoverage(upstream, withStaleAux, staleAuxResolved)
        assertTrue("NonExistentAuxVisitor" in staleAuxAudit.staleIgnoredAuxiliaryVisitors, staleAuxAudit.toString())
    }

    @Test
    fun extractsOverloadedGenericVisitorsLocationContainersAndStripsComments() {
        val cppSnippet =
            """
            void JSONNodeDumper::Visit(const Decl *D) {
              // JOS.attribute("commentedOutLine", D->getName());
              /*
                 JOS.attribute("commentedOutBlock", D->getName());
              */
              JOS.attribute("id", createPointerRepresentation(D));
              attributeOnlyIfTrue("isUsed", D->isUsed());
              JOS.attributeObject("loc", [D, this] { writeSourceLocation(D->getLocation()); });
            }
            void JSONNodeDumper::Visit(const comments::Comment *C, const comments::FullComment *FC) {
              JOS.attribute("kind", C->getCommentKindName());
            }
            void JSONNodeDumper::Visit(const BlockDecl::Capture &C) {
              JOS.attribute("var", createBareDeclRef(C.getVariable()));
            }
            void JSONNodeDumper::Visit(const Decl *D, int unusedFlag) {
              JOS.attribute("extraOverloadKey", true);
            }
            void JSONNodeDumper::VisitCXXDependentScopeMemberExpr(const CXXDependentScopeMemberExpr *E) {
              JOS.attributeArray("explicitTemplateArgs", [E, this] {
                for (const TemplateArgumentLoc &TAL : E->template_arguments())
                  JOS.object([&TAL, this] { Visit(TAL.getArgument(), TAL.getSourceRange()); });
              });
            }
            void JSONNodeDumper::VisitTemplateTypeParmDecl(const TemplateTypeParmDecl *D) {
              JOS.attributeObject("defaultArg", [=] {
                Visit(D->getDefaultArgument().getArgument(), SourceRange());
              });
            }
            void JSONNodeDumper::VisitCXXRecordDecl(const CXXRecordDecl *RD) {
              JOS.attributeArray("bases", [this, RD] {
                for (const auto &Spec : RD->bases()) JOS.value(createCXXBaseSpecifier(Spec));
              });
            }
            """
                .trimIndent()

        val visitors = ClangSourceParser.parseDumperVisitors(cppSnippet)
        assertEquals(setOf("id", "isUsed", "loc", "extraOverloadKey"), visitors.getValue("Visit(Decl)").keys)
        assertEquals(setOf("kind"), visitors.getValue("Visit(Comment)").keys)
        assertEquals(setOf("var"), visitors.getValue("Visit(Capture)").keys)

        val locContainers = ClangSourceParser.parseLocationContainerKeys(cppSnippet)
        assertEquals(listOf("defaultArg", "explicitTemplateArgs"), locContainers)
    }
}
