// SPDX-License-Identifier: Apache-2.0

package dev.gateguardian.clast

import dev.gateguardian.kodegen.core.SourceFile
import java.io.File
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** Top-level Clang AST node categories mapped to sealed root interfaces. */
@Serializable
enum class AstCategory(val id: String, val rootInterface: String, val javadoc: String) {
    @SerialName("decl") DECL("decl", "DeclNode", "C and C++ declaration AST nodes."),
    @SerialName("stmt") STMT("stmt", "StmtNode", "C and C++ statement AST nodes."),
    @SerialName("expr") EXPR("expr", "ExprNode", "C and C++ expression AST nodes."),
    @SerialName("type") TYPE("type", "TypeNode", "Clang AST {@code Type} subtree nodes."),
    @SerialName("attr") ATTR("attr", "AttrNode", "Clang declaration, statement, and type attribute AST nodes."),
    @SerialName("comment") COMMENT("comment", "CommentNode", "Clang parsed documentation comment AST nodes."),
}

/** Unified field types declared in {@code schema/clang-fields.json} (no separate {@code BOXED_*} variants). */
@Serializable
enum class FieldKind {
    STRING,
    INT,
    LONG,
    BOOLEAN,
    HEX_ID,
    QUAL_TYPE,
    NODE_REF,
    STORAGE_CLASS,
    ACCESS_SPECIFIER,
    SOURCE_LOCATION,
    BASE_SPECIFIER_LIST,
    STRING_LIST,
    INT_LIST,
    NODE_REF_LIST,
    QUAL_TYPE_LIST;

    fun isReferenceCollection(): Boolean = name.endsWith("_LIST")

    fun isBoxablePrimitive(): Boolean = this == INT || this == LONG || this == BOOLEAN

    fun isAlwaysNonNull(): Boolean =
        this == HEX_ID || this == STORAGE_CLASS || this == ACCESS_SPECIFIER || isReferenceCollection()
}

/** Raw upstream node entry extracted from LLVM TableGen definitions into {@code schema/clang-nodes.json}. */
@Serializable
data class UpstreamNode(
    val tdName: String,
    val kind: String,
    val parent: String? = null,
    @SerialName("abstract") val isAbstract: Boolean = false,
    val langOpts: List<String> = emptyList(),
)

/** Pure upstream Clang AST snapshot written by {@code syncClangSchema} and read offline by builds. */
@Serializable
data class UpstreamNodesFile(
    val schemaVersion: Int,
    val clangVersion: String,
    val llvmTag: String,
    val sourceChecksums: Map<String, String>,
    val categories: Map<AstCategory, List<UpstreamNode>>,
    val dumperKeys: Map<String, List<String>> = emptyMap(),
    val locationContainerKeys: List<String> = emptyList(),
) {
    fun toJson(): String = SchemaJson.FORMAT.encodeToString(this) + "\n"

    companion object {
        fun fromJson(text: String): UpstreamNodesFile = SchemaJson.FORMAT.decodeFromString(text)
    }
}

/** Local synthetic node definition in {@code schema/clang-fields.json}. */
@Serializable
data class SyntheticNodeConfig(
    val kind: String,
    val javaName: String = kind,
    val parent: String? = null,
    @SerialName("abstract") val isAbstract: Boolean = false,
)

/**
 * Local field configuration in {@code schema/clang-fields.json}; omits derivable defaults and {@code bufferSlot}.
 *
 * <p>{@code intern} applies uniformly per shared {@code bufferSlot}; conflicting values on the same slot fail schema
 * resolution.
 */
@Serializable
data class FieldConfig(
    val name: String,
    val type: FieldKind,
    val jsonKey: String? = null,
    val nullable: Boolean? = null,
    val intern: Boolean = false,
    val defaultExpr: String? = null,
    val inherited: Boolean = true,
    val interfaceDefaultOnly: Boolean = false,
    val doc: String? = null,
)

/** Local Clast configuration for exclusions, synthetic nodes, category base fields, and per-node fields. */
@Serializable
data class FieldsConfig(
    val excludedPrefixes: List<String> = emptyList(),
    val excludedLangOpts: Set<String> = emptySet(),
    val excludedKinds: Set<String> = emptySet(),
    val ignoredDumperKeys: Set<String> = emptySet(),
    val ignoredAuxiliaryVisitors: Set<String> = emptySet(),
    val syntheticNodes: Map<AstCategory, List<SyntheticNodeConfig>> = emptyMap(),
    val categoryBaseFields: Map<AstCategory, List<FieldConfig>> = emptyMap(),
    val nodeFields: Map<String, List<FieldConfig>> = emptyMap(),
) {
    companion object {
        fun fromJson(text: String): FieldsConfig = SchemaJson.FORMAT.decodeFromString(text)
    }
}

/** Fully resolved field descriptor with inferred nullability and auto-assigned buffer slot. */
data class ResolvedField(
    val name: String,
    val type: FieldKind,
    val jsonKey: String,
    val nullable: Boolean,
    val intern: Boolean,
    val defaultExpr: String?,
    val bufferSlot: String,
    val inherited: Boolean,
    val interfaceDefaultOnly: Boolean,
    val doc: String? = null,
) {
    /**
     * Returns true when a primitive buffer slot must be boxed to represent "unset" separately from non-zero defaults.
     */
    fun needsBoxedBufferSlot(): Boolean = type.isBoxablePrimitive() && (nullable || defaultExpr != null)
}

/** Fully resolved AST node descriptor ready for model and decoder generation. */
data class ResolvedNode(
    val kind: String,
    val javaName: String,
    val parent: String?,
    val isAbstract: Boolean,
    val ownFields: List<ResolvedField>,
    val effectiveFields: List<ResolvedField>,
)

/** Derived buffer slot metadata for codegen. */
data class BufferSlot(
    val name: String,
    val type: FieldKind,
    val nullable: Boolean,
    val defaultExpr: String,
)

/** Group of fields sharing a JSON key mapped to decoder dispatch. */
data class TrackedKey(
    val jsonKey: String,
    val fields: List<ResolvedField>,
)

/** Complete resolved schema produced by [SchemaResolver] and consumed by code generators. */
data class ResolvedSchema(
    val clangVersion: String,
    val llvmTag: String,
    val categoryBaseFields: Map<AstCategory, List<ResolvedField>>,
    val nodesByCategory: Map<AstCategory, List<ResolvedNode>>,
    val bufferSlots: List<BufferSlot>,
    val trackedKeys: List<TrackedKey>,
    val locationContainerKeys: List<String> = emptyList(),
)

/** Offline coverage audit result against {@code dumperKeys} recorded in {@code clang-nodes.json}. */
data class DumperAuditResult(
    val unmappedKeys: List<String>,
    val staleIgnoredKeys: List<String>,
    val staleIgnoredAuxiliaryVisitors: List<String> = emptyList(),
) {
    /** Human-readable audit failures; empty when coverage is clean. */
    fun failures(): List<String> =
        listOf(
                "JSONNodeDumper unmapped keys" to unmappedKeys,
                "Stale ignoredDumperKeys" to staleIgnoredKeys,
                "Stale ignoredAuxiliaryVisitors" to staleIgnoredAuxiliaryVisitors,
            )
            .filter { it.second.isNotEmpty() }
            .map { (label, keys) -> "$label (${keys.size}): ${keys.joinToString(", ")}" }
}

/** Writes generated source files under [outputRoot], creating parent directories as needed. */
internal fun List<SourceFile>.writeTo(outputRoot: File) {
    for (sf in this) {
        val out = File(outputRoot, sf.relativePath)
        out.parentFile.mkdirs()
        out.writeText(sf.content)
    }
}

internal object SchemaJson {
    val FORMAT: Json = Json {
        prettyPrint = true
        prettyPrintIndent = "  "
        encodeDefaults = false
    }
}
