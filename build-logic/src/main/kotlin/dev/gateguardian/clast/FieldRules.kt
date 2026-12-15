// SPDX-License-Identifier: Apache-2.0

package dev.gateguardian.clast

import dev.gateguardian.kodegen.java.JavaTypes
import dev.gateguardian.kodegen.jvm.JvmAnnotation
import dev.gateguardian.kodegen.jvm.JvmType

/**
 * Centralized build-time descriptor table mapping every [FieldKind] to its Java types, nullability rules, buffer reset
 * defaults, interface default returns, and JSON decoder metadata.
 */
object FieldRules {
    const val AST_PKG = "dev.gateguardian.clast.ast"
    const val TYPE_PKG = "dev.gateguardian.clast.type"
    const val INTERNAL_PKG = "dev.gateguardian.clast.internal"
    const val SPDX_HEADER = "SPDX-License-Identifier: Apache-2.0"

    val NULLABLE_ANN = JvmAnnotation(JvmType.ClassName("org.jspecify.annotations", "Nullable"))
    val OVERRIDE_ANN = JvmAnnotation(JvmType.ClassName("java.lang", "Override"))

    val JAVA_STRING = JvmType.ClassName("java.lang", "String")
    val JAVA_OBJECT = JvmType.ClassName("java.lang", "Object")
    val JAVA_INTEGER = JvmType.ClassName("java.lang", "Integer")
    val JAVA_LONG = JvmType.ClassName("java.lang", "Long")
    val JAVA_BOOLEAN = JvmType.ClassName("java.lang", "Boolean")
    val JAVA_LIST = JvmType.ClassName("java.util", "List")
    val JAVA_MAP = JvmType.ClassName("java.util", "Map")
    val JAVA_COLLECTIONS = JvmType.ClassName("java.util", "Collections")
    val JAVA_ARRAY_LIST = JvmType.ClassName("java.util", "ArrayList")
    val JAVA_LINKED_HASH_MAP = JvmType.ClassName("java.util", "LinkedHashMap")
    val JAVA_SET = JvmType.ClassName("java.util", "Set")

    val ABSTRACT_AST_NODE = JvmType.ClassName(AST_PKG, "AbstractAstNode")
    val AST_NODE = JvmType.ClassName(AST_PKG, "AstNode")
    val NULL_NODE = JvmType.ClassName(AST_PKG, "NullNode")
    val UNKNOWN_NODE = JvmType.ClassName(AST_PKG, "UnknownNode")
    val SOURCE_LOCATION = JvmType.ClassName(AST_PKG, "SourceLocation")
    val SOURCE_RANGE = JvmType.ClassName(AST_PKG, "SourceRange")
    val NODE_REF = JvmType.ClassName(AST_PKG, "NodeRef")
    val STORAGE_CLASS = JvmType.ClassName(AST_PKG, "StorageClass")
    val ACCESS_SPECIFIER = JvmType.ClassName(AST_PKG, "AccessSpecifier")
    val BASE_SPECIFIER = JvmType.ClassName(AST_PKG, "BaseSpecifier")
    val QUAL_TYPE = JvmType.ClassName(TYPE_PKG, "QualType")

    val ARRAY_FILLER_NODES = setOf("InitListExpr", "CXXParenListInitExpr")

    data class KindDescriptor(
        val primitiveOrRefType: JvmType,
        val boxedType: JvmType = primitiveOrRefType,
        val defaultInterfaceExpr: String,
    )

    private val DESCRIPTORS: Map<FieldKind, KindDescriptor> =
        mapOf(
            FieldKind.STRING to KindDescriptor(JAVA_STRING, defaultInterfaceExpr = "null"),
            FieldKind.INT to KindDescriptor(JavaTypes.INT, JAVA_INTEGER, defaultInterfaceExpr = "0"),
            FieldKind.LONG to KindDescriptor(JavaTypes.LONG, JAVA_LONG, defaultInterfaceExpr = "0L"),
            FieldKind.BOOLEAN to KindDescriptor(JavaTypes.BOOLEAN, JAVA_BOOLEAN, defaultInterfaceExpr = "false"),
            FieldKind.HEX_ID to KindDescriptor(JavaTypes.LONG, defaultInterfaceExpr = "0L"),
            FieldKind.QUAL_TYPE to KindDescriptor(QUAL_TYPE, defaultInterfaceExpr = "null"),
            FieldKind.NODE_REF to KindDescriptor(NODE_REF, defaultInterfaceExpr = "null"),
            FieldKind.STORAGE_CLASS to KindDescriptor(STORAGE_CLASS, defaultInterfaceExpr = "StorageClass.NONE"),
            FieldKind.ACCESS_SPECIFIER to
                KindDescriptor(ACCESS_SPECIFIER, defaultInterfaceExpr = "AccessSpecifier.NONE"),
            FieldKind.SOURCE_LOCATION to KindDescriptor(SOURCE_LOCATION, defaultInterfaceExpr = "null"),
            FieldKind.BASE_SPECIFIER_LIST to
                KindDescriptor(JAVA_LIST[BASE_SPECIFIER], defaultInterfaceExpr = "List.of()"),
            FieldKind.STRING_LIST to KindDescriptor(JAVA_LIST[JAVA_STRING], defaultInterfaceExpr = "List.of()"),
            FieldKind.INT_LIST to KindDescriptor(JAVA_LIST[JAVA_INTEGER], defaultInterfaceExpr = "List.of()"),
            FieldKind.NODE_REF_LIST to KindDescriptor(JAVA_LIST[NODE_REF], defaultInterfaceExpr = "List.of()"),
            FieldKind.QUAL_TYPE_LIST to KindDescriptor(JAVA_LIST[QUAL_TYPE], defaultInterfaceExpr = "List.of()"),
        )

    fun descriptor(kind: FieldKind): KindDescriptor = DESCRIPTORS.getValue(kind)

    fun jvmType(kind: FieldKind, nullable: Boolean): JvmType {
        val desc = descriptor(kind)
        return if (nullable && kind.isBoxablePrimitive()) desc.boxedType else desc.primitiveOrRefType
    }

    fun isBufferNullable(kind: FieldKind, nullable: Boolean): Boolean =
        when (kind) {
            FieldKind.HEX_ID,
            FieldKind.STORAGE_CLASS,
            FieldKind.ACCESS_SPECIFIER -> false
            else -> !kind.isBoxablePrimitive() || nullable
        }

    fun componentAnnotations(nullable: Boolean): List<JvmAnnotation> =
        if (nullable) listOf(NULLABLE_ANN) else emptyList()

    fun freezeMethodName(slot: String): String = "freeze${slot.replaceFirstChar { it.uppercaseChar() }}"

    fun bufferArgExpr(f: ResolvedField): String {
        val slot = f.bufferSlot
        if (f.type.isReferenceCollection()) {
            return "b.${freezeMethodName(slot)}()"
        }
        if (f.type == FieldKind.QUAL_TYPE && !f.nullable) {
            val def = f.defaultExpr ?: "EMPTY_TYPE"
            return "b.$slot != null ? b.$slot : $def"
        }
        val bufferNullable = f.needsBoxedBufferSlot() || isBufferNullable(f.type, f.nullable)
        if (!f.nullable && f.defaultExpr != null && bufferNullable) {
            return "b.$slot != null ? b.$slot : ${f.defaultExpr}"
        }
        return "b.$slot"
    }

    fun defaultInterfaceReturn(f: ResolvedField): String {
        if (f.nullable) return "null"
        if (f.defaultExpr != null) return f.defaultExpr
        return descriptor(f.type).defaultInterfaceExpr
    }
}
