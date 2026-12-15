// SPDX-License-Identifier: Apache-2.0

package dev.gateguardian.clast

import dev.gateguardian.clast.FieldRules.ABSTRACT_AST_NODE
import dev.gateguardian.clast.FieldRules.ARRAY_FILLER_NODES
import dev.gateguardian.clast.FieldRules.AST_NODE
import dev.gateguardian.clast.FieldRules.AST_PKG
import dev.gateguardian.clast.FieldRules.JAVA_INTEGER
import dev.gateguardian.clast.FieldRules.JAVA_LIST
import dev.gateguardian.clast.FieldRules.JAVA_MAP
import dev.gateguardian.clast.FieldRules.JAVA_OBJECT
import dev.gateguardian.clast.FieldRules.JAVA_STRING
import dev.gateguardian.clast.FieldRules.NULLABLE_ANN
import dev.gateguardian.clast.FieldRules.NULL_NODE
import dev.gateguardian.clast.FieldRules.OVERRIDE_ANN
import dev.gateguardian.clast.FieldRules.SOURCE_LOCATION
import dev.gateguardian.clast.FieldRules.SOURCE_RANGE
import dev.gateguardian.clast.FieldRules.SPDX_HEADER
import dev.gateguardian.kodegen.core.SourceFile
import dev.gateguardian.kodegen.java.JavaEmitter
import dev.gateguardian.kodegen.java.JavaTypes
import dev.gateguardian.kodegen.java.javaFile
import dev.gateguardian.kodegen.jvm.JvmType

/**
 * Generates the 6 sealed AST category files ({@code DeclNode}..{@code CommentNode}) from a [ResolvedSchema], with
 * public sealed node interfaces inside {@code <Cat>Node} and package-private concrete implementations inside {@code
 * <Cat>Impls} in the same compilation unit.
 */
object ModelGenerator {
    fun generateSources(schema: ResolvedSchema): List<SourceFile> =
        AstCategory.entries.map { cat -> generateCategoryFile(schema, cat) }

    private fun generateCategoryFile(schema: ResolvedSchema, cat: AstCategory): SourceFile {
        val nodes = schema.nodesByCategory[cat].orEmpty()
        val effectiveFieldsMap = nodes.associate { it.javaName to it.effectiveFields }
        val baseFields = schema.categoryBaseFields[cat].orEmpty()
        val suffix = cat.rootInterface.removeSuffix("Node")
        val implsClassName = "${suffix}Impls"

        return javaFile(AST_PKG, cat.rootInterface) {
            fileHeader(SPDX_HEADER)
            interfaceDecl(cat.rootInterface) {
                sealed()
                extends(AST_NODE)
                doc(cat.javadoc)
                body {
                    for (bf in baseFields) {
                        if (bf.interfaceDefaultOnly) {
                            method(bf.name) {
                                packagePrivate()
                                default()
                                bf.doc?.let { doc(it) }
                                if (bf.nullable) annotation(NULLABLE_ANN)
                                returns(FieldRules.jvmType(bf.type, bf.nullable))
                                body { ret(FieldRules.defaultInterfaceReturn(bf)) }
                            }
                            blankLine()
                        } else {
                            method(bf.name) {
                                bf.doc?.let { doc(it) }
                                if (bf.nullable) annotation(NULLABLE_ANN)
                                returns(FieldRules.jvmType(bf.type, bf.nullable))
                            }
                            blankLine()
                        }
                    }

                    if (cat == AstCategory.STMT) {
                        emitStmtSlotHelper()
                        blankLine()
                    }
                    if (cat == AstCategory.ATTR) {
                        emitExtractInnerAlignmentHelper()
                        blankLine()
                    }

                    for (n in nodes) {
                        val parentInterface = n.parent ?: cat.rootInterface
                        val parentFields =
                            if (n.parent == null) baseFields
                            else effectiveFieldsMap.getValue(n.parent).filter { it.inherited }

                        interfaceDecl(n.javaName) {
                            packagePrivate()
                            sealed()
                            extends(JvmType.ClassName("", parentInterface))
                            body {
                                emitInterfaceMembers(n, parentFields)
                                if (n.javaName in ARRAY_FILLER_NODES) {
                                    method("arrayFiller") {
                                        annotation(NULLABLE_ANN)
                                        returns(AST_NODE)
                                    }
                                    blankLine()
                                }
                                emitCustomNodeMethods(n)
                            }
                        }
                        blankLine()
                    }

                    emitOtherInterface(cat)
                }
            }

            blankLine()
            val visibleBaseFields = baseFields.filter { !it.interfaceDefaultOnly && it.inherited }
            val baseImplClassName = if (visibleBaseFields.isNotEmpty()) "${suffix}Base" else null
            classDecl(implsClassName) {
                packagePrivate()
                final()
                doc("Package-private concrete implementations for {@link ${cat.rootInterface}}.")
                body {
                    constructor(implsClassName) {
                        private()
                        body {}
                    }

                    if (baseImplClassName != null) {
                        blankLine()
                        emitBaseImplClass(baseImplClassName, visibleBaseFields)
                    }

                    for (n in nodes) {
                        if (n.isAbstract) continue
                        blankLine()
                        val implFields = effectiveFieldsMap.getValue(n.javaName).filter { !it.interfaceDefaultOnly }
                        emitNodeImplClass(
                            cat = cat,
                            node = n,
                            fields = implFields,
                            visibleBaseFields = visibleBaseFields,
                            baseImplClassName = baseImplClassName,
                            hasArrayFillerField = n.javaName in ARRAY_FILLER_NODES,
                        )
                    }

                    blankLine()
                    emitOtherImplClass(cat, visibleBaseFields, baseImplClassName)
                }
            }
        }
    }

    private fun JavaEmitter.emitInterfaceMembers(node: ResolvedNode, parentFields: List<ResolvedField>) {
        val parentByName = parentFields.associateBy { it.name }
        for (f in node.ownFields) {
            val pf = parentByName[f.name]
            val sameSignatureAsParent =
                pf != null && pf.type == f.type && pf.nullable == f.nullable && !pf.interfaceDefaultOnly && f.inherited
            if (sameSignatureAsParent) continue

            val withDefault = !f.inherited || f.interfaceDefaultOnly
            method(f.name) {
                if (withDefault) {
                    packagePrivate()
                    default()
                }
                f.doc?.let { doc(it) }
                if (pf != null) annotation(OVERRIDE_ANN)
                if (f.nullable) annotation(NULLABLE_ANN)
                returns(FieldRules.jvmType(f.type, f.nullable))
                if (withDefault) body { ret(FieldRules.defaultInterfaceReturn(f)) }
            }
            blankLine()
        }
    }

    private fun JavaEmitter.emitOtherInterface(cat: AstCategory) {
        interfaceDecl("Other${cat.rootInterface.removeSuffix("Node")}") {
            packagePrivate()
            sealed()
            extends(JvmType.ClassName("", cat.rootInterface))
            body {
                method("rawAttributes") { returns(JAVA_MAP[JAVA_STRING, JAVA_OBJECT]) }
            }
        }
    }

    private fun JavaEmitter.emitBaseImplClass(baseImplClassName: String, baseFields: List<ResolvedField>) {
        classDecl(baseImplClassName) {
            packagePrivate()
            abstract()
            static()
            extends(ABSTRACT_AST_NODE)
            body {
                for (f in baseFields) {
                    field(f.name) {
                        private()
                        final()
                        if (f.nullable) annotation(NULLABLE_ANN)
                        type(FieldRules.jvmType(f.type, f.nullable))
                    }
                }

                blankLine()
                constructor(baseImplClassName) {
                    packagePrivate()
                    param(JavaTypes.LONG, "id")
                    param(SOURCE_LOCATION, "loc", listOf(NULLABLE_ANN))
                    param(SOURCE_RANGE, "range", listOf(NULLABLE_ANN))
                    param(JavaTypes.BOOLEAN, "isImplicit")
                    param(JavaTypes.BOOLEAN, "isInvalid")
                    for (f in baseFields) {
                        param(
                            FieldRules.jvmType(f.type, f.nullable),
                            f.name,
                            FieldRules.componentAnnotations(f.nullable),
                        )
                    }
                    param(JAVA_LIST[AST_NODE], "inner")
                    body {
                        stmt("super(id, loc, range, isImplicit, isInvalid, inner)")
                        for (f in baseFields) {
                            stmt("this.%L = %L", f.name, f.name)
                        }
                    }
                }

                for (f in baseFields) {
                    blankLine()
                    method(f.name) {
                        public()
                        final()
                        if (f.nullable) annotation(NULLABLE_ANN)
                        returns(FieldRules.jvmType(f.type, f.nullable))
                        body { ret(f.name) }
                    }
                }

                if (baseFields.any { it.name == "name" && it.type == FieldKind.STRING }) {
                    blankLine()
                    method("summaryName") {
                        annotation(OVERRIDE_ANN)
                        protected()
                        annotation(NULLABLE_ANN)
                        returns(JAVA_STRING)
                        body { ret("name") }
                    }
                }
            }
        }
    }

    private fun JavaEmitter.emitNodeImplClass(
        cat: AstCategory,
        node: ResolvedNode,
        fields: List<ResolvedField>,
        visibleBaseFields: List<ResolvedField>,
        baseImplClassName: String?,
        hasArrayFillerField: Boolean,
    ) {
        val implName = "${node.javaName}Impl"
        val interfaceType = JvmType.ClassName(AST_PKG, cat.rootInterface, node.javaName)
        val usesCategoryBase =
            baseImplClassName != null &&
                visibleBaseFields.all { bf ->
                    fields.any { it.name == bf.name && it.type == bf.type && it.nullable == bf.nullable }
                }
        val baseNames = if (usesCategoryBase) visibleBaseFields.mapTo(HashSet()) { it.name } else emptySet()
        val ownImplFields = if (usesCategoryBase) fields.filter { it.name !in baseNames } else fields

        classDecl(implName) {
            packagePrivate()
            static()
            final()
            extends(if (usesCategoryBase) JvmType.ClassName("", baseImplClassName!!) else ABSTRACT_AST_NODE)
            implements(interfaceType)
            body {
                for (f in ownImplFields) {
                    field(f.name) {
                        private()
                        final()
                        if (f.nullable) annotation(NULLABLE_ANN)
                        type(FieldRules.jvmType(f.type, f.nullable))
                    }
                }
                if (hasArrayFillerField) {
                    field("arrayFiller") {
                        private()
                        final()
                        annotation(NULLABLE_ANN)
                        type(AST_NODE)
                    }
                }

                blankLine()
                constructor(implName) {
                    packagePrivate()
                    param(JavaTypes.LONG, "id")
                    param(SOURCE_LOCATION, "loc", listOf(NULLABLE_ANN))
                    param(SOURCE_RANGE, "range", listOf(NULLABLE_ANN))
                    param(JavaTypes.BOOLEAN, "isImplicit")
                    param(JavaTypes.BOOLEAN, "isInvalid")
                    for (f in fields) {
                        param(
                            FieldRules.jvmType(f.type, f.nullable),
                            f.name,
                            FieldRules.componentAnnotations(f.nullable),
                        )
                    }
                    if (hasArrayFillerField) {
                        param(AST_NODE, "arrayFiller", listOf(NULLABLE_ANN))
                    }
                    param(JAVA_LIST[AST_NODE], "inner")
                    body {
                        val superArgs = buildList {
                            addAll(listOf("id", "loc", "range", "isImplicit", "isInvalid"))
                            if (usesCategoryBase) {
                                visibleBaseFields.forEach { add(it.name) }
                            }
                            add("inner")
                        }
                        stmt("super(%L)", superArgs.joinToString(", "))
                        for (f in ownImplFields) {
                            stmt("this.%L = %L", f.name, f.name)
                        }
                        if (hasArrayFillerField) {
                            stmt("this.arrayFiller = arrayFiller")
                        }
                    }
                }

                blankLine()
                method("kind") {
                    annotation(OVERRIDE_ANN)
                    returns(JAVA_STRING)
                    body { ret("%S", node.kind) }
                }

                for (f in ownImplFields) {
                    blankLine()
                    method(f.name) {
                        annotation(OVERRIDE_ANN)
                        if (f.nullable) annotation(NULLABLE_ANN)
                        returns(FieldRules.jvmType(f.type, f.nullable))
                        body { ret(f.name) }
                    }
                }

                if (ownImplFields.any { it.name == "name" && it.type == FieldKind.STRING }) {
                    blankLine()
                    method("summaryName") {
                        annotation(OVERRIDE_ANN)
                        protected()
                        annotation(NULLABLE_ANN)
                        returns(JAVA_STRING)
                        body { ret("name") }
                    }
                }

                if (hasArrayFillerField) {
                    blankLine()
                    method("arrayFiller") {
                        annotation(OVERRIDE_ANN)
                        annotation(NULLABLE_ANN)
                        returns(AST_NODE)
                        body { ret("arrayFiller") }
                    }

                    blankLine()
                    method("children") {
                        annotation(OVERRIDE_ANN)
                        returns(JAVA_LIST[AST_NODE])
                        body {
                            stmt("%T filler = this.arrayFiller", AST_NODE)
                            ifBlock("filler == null") { ret("inner()") }
                            stmt("%T in = inner()", JAVA_LIST[AST_NODE])
                            ifBlock("in.isEmpty()") { ret("%T.of(filler)", JAVA_LIST) }
                            ret("new PrependedList(filler, in)")
                        }
                    }

                    blankLine()
                    method("summaryChildCount") {
                        annotation(OVERRIDE_ANN)
                        protected()
                        returns(JavaTypes.INT)
                        body { ret("inner().size() + (arrayFiller != null ? 1 : 0)") }
                    }
                }
            }
        }
    }

    private fun JavaEmitter.emitOtherImplClass(
        cat: AstCategory,
        visibleBaseFields: List<ResolvedField>,
        baseImplClassName: String?,
    ) {
        val otherName = "Other${cat.rootInterface.removeSuffix("Node")}"
        val implName = "${otherName}Impl"
        val interfaceType = JvmType.ClassName(AST_PKG, cat.rootInterface, otherName)

        classDecl(implName) {
            packagePrivate()
            static()
            final()
            extends(if (baseImplClassName != null) JvmType.ClassName("", baseImplClassName) else ABSTRACT_AST_NODE)
            implements(interfaceType)
            body {
                field("kind") {
                    private()
                    final()
                    type(JAVA_STRING)
                }
                field("rawAttributes") {
                    private()
                    final()
                    type(JAVA_MAP[JAVA_STRING, JAVA_OBJECT])
                }

                blankLine()
                constructor(implName) {
                    packagePrivate()
                    param(JavaTypes.LONG, "id")
                    param(JAVA_STRING, "kind")
                    param(SOURCE_LOCATION, "loc", listOf(NULLABLE_ANN))
                    param(SOURCE_RANGE, "range", listOf(NULLABLE_ANN))
                    param(JavaTypes.BOOLEAN, "isImplicit")
                    param(JavaTypes.BOOLEAN, "isInvalid")
                    for (f in visibleBaseFields) {
                        param(
                            FieldRules.jvmType(f.type, f.nullable),
                            f.name,
                            FieldRules.componentAnnotations(f.nullable),
                        )
                    }
                    param(JAVA_MAP[JAVA_STRING, JAVA_OBJECT], "rawAttributes")
                    param(JAVA_LIST[AST_NODE], "inner")
                    body {
                        val superArgs = buildList {
                            addAll(listOf("id", "loc", "range", "isImplicit", "isInvalid"))
                            visibleBaseFields.forEach { add(it.name) }
                            add("inner")
                        }
                        stmt("super(%L)", superArgs.joinToString(", "))
                        stmt("this.kind = kind")
                        stmt("this.rawAttributes = rawAttributes")
                    }
                }

                blankLine()
                method("kind") {
                    annotation(OVERRIDE_ANN)
                    returns(JAVA_STRING)
                    body { ret("kind") }
                }

                blankLine()
                method("rawAttributes") {
                    annotation(OVERRIDE_ANN)
                    returns(JAVA_MAP[JAVA_STRING, JAVA_OBJECT])
                    body { ret("rawAttributes") }
                }
            }
        }
    }

    private fun JavaEmitter.emitCustomNodeMethods(node: ResolvedNode) {
        fun helperMethod(
            name: String,
            returnType: JvmType,
            bodyExpr: String,
            vararg args: Any,
            nullable: Boolean = false,
        ) {
            blankLine()
            method(name) {
                packagePrivate()
                default()
                if (nullable) annotation(NULLABLE_ANN)
                returns(returnType)
                body { ret(bodyExpr, *args) }
            }
        }

        when (node.javaName) {
            "RecordDecl" -> {
                helperMethod("isCxx", JavaTypes.BOOLEAN, "this instanceof CXXRecordDecl")
                helperMethod("isStruct", JavaTypes.BOOLEAN, "%S.equals(tagUsed())", "struct")
                helperMethod("isUnion", JavaTypes.BOOLEAN, "%S.equals(tagUsed())", "union")
                helperMethod("isClass", JavaTypes.BOOLEAN, "%S.equals(tagUsed())", "class")
            }
            "EnumDecl" -> {
                helperMethod("isScoped", JavaTypes.BOOLEAN, "scopedEnumTag() != null")
            }
            "NamespaceDecl" -> {
                blankLine()
                method("isAnonymous") {
                    packagePrivate()
                    default()
                    returns(JavaTypes.BOOLEAN)
                    body {
                        stmt("%T n = name()", JAVA_STRING)
                        ret("n == null || n.isEmpty()")
                    }
                }
            }
            "StaticAssertDecl" -> {
                helperMethod(
                    "condition",
                    AST_NODE,
                    "!inner().isEmpty() && !(inner().getFirst() instanceof %T) ? inner().getFirst() : null",
                    NULL_NODE,
                    nullable = true,
                )
                helperMethod(
                    "messageExpr",
                    AST_NODE,
                    "inner().size() >= 2 && !(inner().get(1) instanceof %T) ? inner().get(1) : null",
                    NULL_NODE,
                    nullable = true,
                )
            }
            "AlignedAttr" -> {
                blankLine()
                method("alignment") {
                    packagePrivate()
                    default()
                    returns(JavaTypes.INT)
                    body {
                        stmt("int a = explicitAlignment()")
                        ret("a > 0 ? a : AttrNode.extractInnerAlignment(inner())")
                    }
                }
            }
            "InitListExpr",
            "CXXParenListInitExpr" -> {
                helperMethod("initializers", JAVA_LIST[AST_NODE], "inner()")
            }
            "ForStmt" -> {
                helperMethod("init", AST_NODE, "StmtNode.slot(inner(), 0)", nullable = true)
                helperMethod("conditionVariable", AST_NODE, "StmtNode.slot(inner(), 1)", nullable = true)
                helperMethod("condition", AST_NODE, "StmtNode.slot(inner(), 2)", nullable = true)
                helperMethod("increment", AST_NODE, "StmtNode.slot(inner(), 3)", nullable = true)
                helperMethod("body", AST_NODE, "StmtNode.slot(inner(), 4)", nullable = true)
            }
            "CXXForRangeStmt" -> {
                helperMethod(
                    "init",
                    AST_NODE,
                    "inner().size() >= 8 ? StmtNode.slot(inner(), 0) : null",
                    nullable = true,
                )
                helperMethod(
                    "rangeStmt",
                    AST_NODE,
                    "StmtNode.slot(inner(), inner().size() >= 8 ? 1 : 0)",
                    nullable = true,
                )
                helperMethod(
                    "beginStmt",
                    AST_NODE,
                    "StmtNode.slot(inner(), inner().size() >= 8 ? 2 : 1)",
                    nullable = true,
                )
                helperMethod(
                    "endStmt",
                    AST_NODE,
                    "StmtNode.slot(inner(), inner().size() >= 8 ? 3 : 2)",
                    nullable = true,
                )
                helperMethod(
                    "condition",
                    AST_NODE,
                    "StmtNode.slot(inner(), inner().size() >= 8 ? 4 : 3)",
                    nullable = true,
                )
                helperMethod(
                    "increment",
                    AST_NODE,
                    "StmtNode.slot(inner(), inner().size() >= 8 ? 5 : 4)",
                    nullable = true,
                )
                helperMethod(
                    "loopVariable",
                    AST_NODE,
                    "StmtNode.slot(inner(), inner().size() >= 8 ? 6 : 5)",
                    nullable = true,
                )
                helperMethod("body", AST_NODE, "StmtNode.slot(inner(), inner().size() >= 8 ? 7 : 6)", nullable = true)
            }
            "IfStmt" -> {
                helperMethod("init", AST_NODE, "hasInit() ? StmtNode.slot(inner(), 0) : null", nullable = true)
                helperMethod(
                    "conditionVariable",
                    AST_NODE,
                    "hasVar() ? StmtNode.slot(inner(), hasInit() ? 1 : 0) : null",
                    nullable = true,
                )
                helperMethod(
                    "condition",
                    AST_NODE,
                    "isConsteval() ? null : StmtNode.slot(inner(), (hasInit() ? 1 : 0) + (hasVar() ? 1 : 0))",
                    nullable = true,
                )
                helperMethod(
                    "thenBranch",
                    AST_NODE,
                    "StmtNode.slot(inner(), (hasInit() ? 1 : 0) + (hasVar() ? 1 : 0) + (isConsteval() ? 0 : 1))",
                    nullable = true,
                )
                helperMethod(
                    "elseBranch",
                    AST_NODE,
                    "hasElse() ? StmtNode.slot(inner(), (hasInit() ? 1 : 0) + (hasVar() ? 1 : 0) + (isConsteval() ? 1 : 2)) : null",
                    nullable = true,
                )
            }
            "SwitchStmt" -> {
                helperMethod("init", AST_NODE, "hasInit() ? StmtNode.slot(inner(), 0) : null", nullable = true)
                helperMethod(
                    "conditionVariable",
                    AST_NODE,
                    "hasVar() ? StmtNode.slot(inner(), hasInit() ? 1 : 0) : null",
                    nullable = true,
                )
                helperMethod(
                    "condition",
                    AST_NODE,
                    "StmtNode.slot(inner(), (hasInit() ? 1 : 0) + (hasVar() ? 1 : 0))",
                    nullable = true,
                )
                helperMethod(
                    "body",
                    AST_NODE,
                    "StmtNode.slot(inner(), (hasInit() ? 1 : 0) + (hasVar() ? 1 : 0) + 1)",
                    nullable = true,
                )
            }
            "WhileStmt" -> {
                helperMethod(
                    "conditionVariable",
                    AST_NODE,
                    "hasVar() ? StmtNode.slot(inner(), 0) : null",
                    nullable = true,
                )
                helperMethod("condition", AST_NODE, "StmtNode.slot(inner(), hasVar() ? 1 : 0)", nullable = true)
                helperMethod("body", AST_NODE, "StmtNode.slot(inner(), hasVar() ? 2 : 1)", nullable = true)
            }
            "DoStmt" -> {
                helperMethod("body", AST_NODE, "StmtNode.slot(inner(), 0)", nullable = true)
                helperMethod("condition", AST_NODE, "StmtNode.slot(inner(), 1)", nullable = true)
            }
            "CaseStmt" -> {
                helperMethod("lhs", AST_NODE, "StmtNode.slot(inner(), 0)", nullable = true)
                helperMethod("rhs", AST_NODE, "isGNURange() ? StmtNode.slot(inner(), 1) : null", nullable = true)
                helperMethod("subStmt", AST_NODE, "StmtNode.slot(inner(), isGNURange() ? 2 : 1)", nullable = true)
            }
        }
    }

    private fun JavaEmitter.emitStmtSlotHelper() {
        method("slot") {
            private()
            static()
            annotation(NULLABLE_ANN)
            returns(AST_NODE)
            param(JAVA_LIST[AST_NODE], "inner")
            param(JavaTypes.INT, "index")
            body {
                ret(
                    "index >= 0 && index < inner.size() && !(inner.get(index) instanceof %T) ? inner.get(index) : null",
                    NULL_NODE,
                )
            }
        }
    }

    private fun JavaEmitter.emitExtractInnerAlignmentHelper() {
        val constantExpr = JvmType.ClassName(AST_PKG, "ExprNode", "ConstantExpr")
        val intLiteral = JvmType.ClassName(AST_PKG, "ExprNode", "IntegerLiteral")
        method("extractInnerAlignment") {
            private()
            static()
            returns(JavaTypes.INT)
            param(JAVA_LIST[AST_NODE], "inner")
            body {
                forBlock("%T child : inner", AST_NODE) {
                    stmt(
                        "%T raw = child instanceof %T ce ? ce.value() : child instanceof %T il ? il.value() : null",
                        JAVA_STRING,
                        constantExpr,
                        intLiteral,
                    )
                    ifBlock("raw != null") {
                        tryBlock {
                                stmt("int v = %T.parseInt(raw.trim())", JAVA_INTEGER)
                                ifBlock("v > 0") { ret("v") }
                            }
                            .chain("catch (NumberFormatException ignored)") {}
                    }
                }
                ret("0")
            }
        }
    }
}
