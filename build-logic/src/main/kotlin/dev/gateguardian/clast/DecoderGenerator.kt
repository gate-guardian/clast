// SPDX-License-Identifier: Apache-2.0

package dev.gateguardian.clast

import dev.gateguardian.clast.FieldRules.ACCESS_SPECIFIER
import dev.gateguardian.clast.FieldRules.AST_NODE
import dev.gateguardian.clast.FieldRules.AST_PKG
import dev.gateguardian.clast.FieldRules.INTERNAL_PKG
import dev.gateguardian.clast.FieldRules.JAVA_ARRAY_LIST
import dev.gateguardian.clast.FieldRules.JAVA_COLLECTIONS
import dev.gateguardian.clast.FieldRules.JAVA_LINKED_HASH_MAP
import dev.gateguardian.clast.FieldRules.JAVA_LIST
import dev.gateguardian.clast.FieldRules.JAVA_LONG
import dev.gateguardian.clast.FieldRules.JAVA_MAP
import dev.gateguardian.clast.FieldRules.JAVA_OBJECT
import dev.gateguardian.clast.FieldRules.JAVA_SET
import dev.gateguardian.clast.FieldRules.JAVA_STRING
import dev.gateguardian.clast.FieldRules.NULLABLE_ANN
import dev.gateguardian.clast.FieldRules.NULL_NODE
import dev.gateguardian.clast.FieldRules.QUAL_TYPE
import dev.gateguardian.clast.FieldRules.SOURCE_LOCATION
import dev.gateguardian.clast.FieldRules.SOURCE_RANGE
import dev.gateguardian.clast.FieldRules.SPDX_HEADER
import dev.gateguardian.clast.FieldRules.STORAGE_CLASS
import dev.gateguardian.clast.FieldRules.UNKNOWN_NODE
import dev.gateguardian.kodegen.core.SourceFile
import dev.gateguardian.kodegen.java.JavaEmitter
import dev.gateguardian.kodegen.java.JavaSyntax
import dev.gateguardian.kodegen.java.JavaTypes
import dev.gateguardian.kodegen.java.javaFile
import dev.gateguardian.kodegen.jvm.JvmType
import java.util.TreeMap

/**
 * Generates Jackson 3.x decoding support classes ({@code NodeBuffer} and {@code FieldDecoder} in {@code internal}, plus
 * package-private {@code NodeFactory} in {@code ast}).
 */
object DecoderGenerator {
    private const val JACKSON_PKG = "tools.jackson.core"
    private const val MAX_FIELD_BUCKET_SIZE = 42
    private const val MAX_FACTORY_BUCKET_SIZE = 50
    private const val REUSED_INNER_LIST_CAP = 64

    private val NODE_BUFFER = JvmType.ClassName(INTERNAL_PKG, "NodeBuffer")
    private val PARSE_CONTEXT = JvmType.ClassName(INTERNAL_PKG, "ParseContext")
    private val HEX_ID_PARSER = JvmType.ClassName(INTERNAL_PKG, "HexIdParser")
    private val JSON_VALUES = JvmType.ClassName(INTERNAL_PKG, "JsonValues")
    private val LOCATION_READER = JvmType.ClassName(INTERNAL_PKG, "LocationReader")
    private val JSON_PARSER = JvmType.ClassName(JACKSON_PKG, "JsonParser")
    private val JSON_TOKEN = JvmType.ClassName(JACKSON_PKG, "JsonToken")
    private val INPUT_COERCION_EXCEPTION = JvmType.ClassName("$JACKSON_PKG.exc", "InputCoercionException")

    private data class CharShard<T>(val maxChar: Char, val items: List<T>)

    fun generateSources(schema: ResolvedSchema): List<SourceFile> {
        val slotChunkByName = computeSlotChunks(schema.bufferSlots)
        return listOf(
            generateNodeBuffer(schema, slotChunkByName),
            generateFieldDecoder(schema, slotChunkByName),
            generateNodeFactory(schema),
        )
    }

    private fun computeSlotChunks(slots: List<BufferSlot>): Map<String, Int> {
        if (slots.isEmpty()) return emptyMap()
        val slotsPerBit = maxOf(4, (slots.size + 63) / 64)
        val map = LinkedHashMap<String, Int>(slots.size * 2)
        for ((idx, slot) in slots.withIndex()) {
            map[slot.name] = idx / slotsPerBit
        }
        return map
    }

    private fun <T> shardByFirstChar(items: List<T>, maxBucketSize: Int, keyOf: (T) -> String): List<CharShard<T>> {
        if (items.isEmpty()) return emptyList()
        val byFirst = TreeMap<Char, MutableList<T>>()
        for (item in items) {
            val key = keyOf(item)
            require(key.isNotEmpty()) { "Cannot shard empty key" }
            byFirst.getOrPut(key[0]) { ArrayList() }.add(item)
        }
        val shards = ArrayList<CharShard<T>>()
        var cur = ArrayList<T>()
        var lastChar = '\u0000'
        for ((ch, bucket) in byFirst) {
            if (cur.isNotEmpty() && cur.size + bucket.size > maxBucketSize) {
                shards.add(CharShard(lastChar, cur))
                cur = ArrayList()
            }
            cur.addAll(bucket)
            lastChar = ch
        }
        if (cur.isNotEmpty()) {
            shards.add(CharShard(lastChar, cur))
        }
        return shards
    }

    private fun hexMaskLiteral(mask: Long): String = "0x${java.lang.Long.toHexString(mask)}L"

    private fun charLiteral(c: Char): String =
        when (c) {
            '\'' -> "'\\''"
            '\\' -> "'\\\\'"
            else -> if (c.code in 32..126) "'$c'" else "'\\u${c.code.toString(16).padStart(4, '0')}'"
        }

    private fun generateNodeBuffer(schema: ResolvedSchema, slotChunkByName: Map<String, Int>): SourceFile {
        val slots = schema.bufferSlots
        val slotsByChunk = TreeMap<Int, MutableList<BufferSlot>>()
        for (s in slots) {
            slotsByChunk.getOrPut(slotChunkByName.getValue(s.name)) { ArrayList() }.add(s)
        }

        return javaFile(INTERNAL_PKG, "NodeBuffer") {
            fileHeader(SPDX_HEADER)
            classDecl("NodeBuffer") {
                public()
                final()
                doc("Generated reusable decoding scratch buffer for a single AST node JSON object.")
                body {
                    constructor("NodeBuffer") {
                        public()
                        body {}
                    }

                    blankLine()
                    field("id") {
                        public()
                        type(JavaTypes.LONG)
                    }
                    field("kind") {
                        public()
                        type(JAVA_STRING)
                        init("%S", "")
                    }
                    field("loc") {
                        public()
                        annotation(NULLABLE_ANN)
                        type(SOURCE_LOCATION)
                    }
                    field("range") {
                        public()
                        annotation(NULLABLE_ANN)
                        type(SOURCE_RANGE)
                    }
                    field("isImplicit") {
                        public()
                        type(JavaTypes.BOOLEAN)
                    }
                    field("isInvalid") {
                        public()
                        type(JavaTypes.BOOLEAN)
                    }
                    field("hasNonIdKey") {
                        public()
                        type(JavaTypes.BOOLEAN)
                    }
                    field("retainRaw") {
                        public()
                        type(JavaTypes.BOOLEAN)
                    }
                    field("arrayFiller") {
                        public()
                        annotation(NULLABLE_ANN)
                        type(AST_NODE)
                    }
                    field("dirtyMask") {
                        public()
                        type(JavaTypes.LONG)
                    }
                    for (slot in slots) {
                        field(slot.name) {
                            public()
                            if (FieldRules.isBufferNullable(slot.type, slot.nullable)) {
                                annotation(NULLABLE_ANN)
                            }
                            type(FieldRules.jvmType(slot.type, slot.nullable))
                            when (slot.type) {
                                FieldKind.STORAGE_CLASS -> init("%T.NONE", STORAGE_CLASS)
                                FieldKind.ACCESS_SPECIFIER -> init("%T.NONE", ACCESS_SPECIFIER)
                                else -> {}
                            }
                        }
                    }
                    field("rawAttributes") {
                        public()
                        annotation(NULLABLE_ANN)
                        type(JAVA_MAP[JAVA_STRING, JAVA_OBJECT])
                    }
                    field("inner") {
                        public()
                        annotation(NULLABLE_ANN)
                        type(JAVA_LIST[AST_NODE])
                    }

                    blankLine()
                    method("reset") {
                        public()
                        body {
                            stmt("id = 0L")
                            stmt("kind = %S", "")
                            stmt("loc = null")
                            stmt("range = null")
                            stmt("isImplicit = false")
                            stmt("isInvalid = false")
                            stmt("hasNonIdKey = false")
                            stmt("retainRaw = false")
                            stmt("arrayFiller = null")
                            ifBlock("inner != null") {
                                ifBlock("inner.size() <= $REUSED_INNER_LIST_CAP") { stmt("inner.clear()") }
                                    .elseBlock { stmt("inner = null") }
                            }
                            ifBlock("rawAttributes != null") { stmt("rawAttributes.clear()") }
                            if (slots.isNotEmpty()) {
                                ifBlock("dirtyMask != 0L") { stmt("resetDirtySlots()") }
                            } else {
                                stmt("dirtyMask = 0L")
                            }
                        }
                    }

                    if (slots.isNotEmpty()) {
                        blankLine()
                        method("resetDirtySlots") {
                            private()
                            body {
                                stmt("long m = dirtyMask")
                                stmt("dirtyMask = 0L")
                                whileBlock("m != 0L") {
                                    stmt("int chunk = %T.numberOfTrailingZeros(m)", JAVA_LONG)
                                    stmt("m &= m - 1L")
                                    block("switch (chunk)") {
                                        for ((chunk, chunkSlots) in slotsByChunk) {
                                            block("case %L ->", chunk) {
                                                for (slot in chunkSlots) {
                                                    when (slot.type) {
                                                        FieldKind.STORAGE_CLASS ->
                                                            stmt("%L = %T.NONE", slot.name, STORAGE_CLASS)
                                                        FieldKind.ACCESS_SPECIFIER ->
                                                            stmt("%L = %T.NONE", slot.name, ACCESS_SPECIFIER)
                                                        else -> stmt("%L = %L", slot.name, slot.defaultExpr)
                                                    }
                                                }
                                            }
                                        }
                                        block("default ->") {}
                                    }
                                }
                            }
                        }
                    }

                    blankLine()
                    method("addInner") {
                        public()
                        param(AST_NODE, "child")
                        body {
                            ifBlock("inner == null") { stmt("inner = new %T<>(4)", JAVA_ARRAY_LIST) }
                            stmt("inner.add(child)")
                        }
                    }

                    blankLine()
                    method("putRawAttribute") {
                        public()
                        param(JAVA_STRING, "key")
                        param(JAVA_OBJECT, "val")
                        body {
                            ifBlock("rawAttributes == null") {
                                stmt("rawAttributes = new %T<>()", JAVA_LINKED_HASH_MAP)
                            }
                            stmt("rawAttributes.put(key, val)")
                        }
                    }

                    blankLine()
                    method("freezeInner") {
                        public()
                        returns(JAVA_LIST[AST_NODE])
                        body {
                            stmt("%T cur = this.inner", JAVA_LIST[AST_NODE])
                            ret("cur == null || cur.isEmpty() ? %T.of() : %T.copyOf(cur)", JAVA_LIST, JAVA_LIST)
                        }
                    }

                    blankLine()
                    method("freezeInnerWithFiller") {
                        public()
                        returns(JAVA_LIST[AST_NODE])
                        body {
                            stmt("%T filler = this.arrayFiller", AST_NODE)
                            ifBlock("filler == null") { ret("freezeInner()") }
                            stmt("%T cur = this.inner", JAVA_LIST[AST_NODE])
                            ifBlock("cur == null || cur.isEmpty()") { ret("%T.of(filler)", JAVA_LIST) }
                            stmt("%T combined = new %T<>(cur.size() + 1)", JAVA_LIST[AST_NODE], JAVA_ARRAY_LIST)
                            stmt("combined.add(filler)")
                            stmt("combined.addAll(cur)")
                            ret("%T.copyOf(combined)", JAVA_LIST)
                        }
                    }

                    for (slot in slots) {
                        if (slot.type.isReferenceCollection()) {
                            blankLine()
                            method(FieldRules.freezeMethodName(slot.name)) {
                                public()
                                returns(FieldRules.jvmType(slot.type, slot.nullable))
                                body {
                                    stmt("%T cur = this.%L", FieldRules.jvmType(slot.type, slot.nullable), slot.name)
                                    ret("cur == null || cur.isEmpty() ? %T.of() : %T.copyOf(cur)", JAVA_LIST, JAVA_LIST)
                                }
                            }
                        }
                    }

                    blankLine()
                    method("freezeRawAttributes") {
                        public()
                        returns(JAVA_MAP[JAVA_STRING, JAVA_OBJECT])
                        param(JavaTypes.BOOLEAN, "retain")
                        param(JAVA_SET[JAVA_STRING], "excludedKeys")
                        body {
                            stmt("%T raw = this.rawAttributes", JAVA_MAP[JAVA_STRING, JAVA_OBJECT])
                            ifBlock("!retain || raw == null || raw.isEmpty()") { ret("%T.of()", JAVA_MAP) }
                            ifBlock("excludedKeys.isEmpty()") {
                                ret("%T.unmodifiableMap(new %T<>(raw))", JAVA_COLLECTIONS, JAVA_LINKED_HASH_MAP)
                            }
                            stmt("%T filtered = new %T<>()", JAVA_MAP[JAVA_STRING, JAVA_OBJECT], JAVA_LINKED_HASH_MAP)
                            forBlock(
                                "%T.Entry<%T, %T> entry : raw.entrySet()",
                                JAVA_MAP,
                                JAVA_STRING,
                                JAVA_OBJECT,
                            ) {
                                ifBlock("!excludedKeys.contains(entry.getKey())") {
                                    stmt("filtered.put(entry.getKey(), entry.getValue())")
                                }
                            }
                            ret(
                                "filtered.isEmpty() ? %T.of() : %T.unmodifiableMap(filtered)",
                                JAVA_MAP,
                                JAVA_COLLECTIONS,
                            )
                        }
                    }
                }
            }
        }
    }

    private fun generateFieldDecoder(schema: ResolvedSchema, slotChunkByName: Map<String, Int>): SourceFile {
        val locationKeys = LinkedHashSet<String>()
        for (tk in schema.trackedKeys) {
            if (tk.fields.any { it.type == FieldKind.SOURCE_LOCATION }) {
                locationKeys.add(tk.jsonKey)
            }
        }
        val shards = shardByFirstChar(schema.trackedKeys, MAX_FIELD_BUCKET_SIZE) { it.jsonKey }

        return javaFile(INTERNAL_PKG, "FieldDecoder") {
            fileHeader(SPDX_HEADER)
            classDecl("FieldDecoder") {
                packagePrivate()
                final()
                doc("Generated sharded switch decoder for schema-defined AST node JSON attributes.")
                body {
                    constructor("FieldDecoder") {
                        private()
                        body {}
                    }

                    blankLine()
                    method("readField") {
                        packagePrivate()
                        static()
                        param(JSON_PARSER, "parser")
                        param(JAVA_STRING, "key")
                        param(NODE_BUFFER, "buf")
                        param(PARSE_CONTEXT, "ctx")
                        body {
                            if (shards.isEmpty()) {
                                stmt("skipOrRetainRaw(parser, key, buf, ctx)")
                            } else if (shards.size == 1) {
                                stmt("%T t = parser.currentToken()", JSON_TOKEN)
                                emitFieldShardSwitch(shards[0].items, slotChunkByName)
                            } else {
                                ifBlock("key.isEmpty()") {
                                    stmt("skipOrRetainRaw(parser, key, buf, ctx)")
                                    ret()
                                }
                                stmt("%T t = parser.currentToken()", JSON_TOKEN)
                                stmt("char c0 = key.charAt(0)")
                                var chain =
                                    ifBlock("c0 <= %L", charLiteral(shards[0].maxChar)) {
                                        stmt("readField0(parser, key, t, buf, ctx)")
                                    }
                                for (i in 1 until shards.lastIndex) {
                                    chain =
                                        chain.elseIf("c0 <= %L", charLiteral(shards[i].maxChar)) {
                                            stmt("readField%L(parser, key, t, buf, ctx)", i)
                                        }
                                }
                                chain.elseBlock { stmt("readField%L(parser, key, t, buf, ctx)", shards.lastIndex) }
                            }
                        }
                    }

                    if (shards.size > 1) {
                        for ((idx, shard) in shards.withIndex()) {
                            blankLine()
                            method("readField$idx") {
                                private()
                                static()
                                param(JSON_PARSER, "parser")
                                param(JAVA_STRING, "key")
                                param(JSON_TOKEN, "t")
                                param(NODE_BUFFER, "buf")
                                param(PARSE_CONTEXT, "ctx")
                                body { emitFieldShardSwitch(shard.items, slotChunkByName) }
                            }
                        }
                    }

                    blankLine()
                    method("isLocationKey") {
                        packagePrivate()
                        static()
                        returns(JavaTypes.BOOLEAN)
                        param(JAVA_STRING, "key")
                        body { emitKeyMembership(locationKeys) }
                    }

                    blankLine()
                    method("isLocationContainerKey") {
                        packagePrivate()
                        static()
                        returns(JavaTypes.BOOLEAN)
                        param(JAVA_STRING, "key")
                        body { emitKeyMembership(schema.locationContainerKeys) }
                    }

                    blankLine()
                    method("skipOrRetainRaw") {
                        private()
                        static()
                        param(JSON_PARSER, "parser")
                        param(JAVA_STRING, "key")
                        param(NODE_BUFFER, "buf")
                        param(PARSE_CONTEXT, "ctx")
                        body {
                            ifBlock("buf.retainRaw") {
                                    stmt(
                                        "%T raw = %T.readRawValue(parser, ctx, isLocationContainerKey(key))",
                                        JAVA_OBJECT,
                                        JSON_VALUES,
                                    )
                                    ifBlock("raw != null") { stmt("buf.putRawAttribute(key, raw)") }
                                }
                                .elseIf("isLocationContainerKey(key)") {
                                    stmt("%T.skipAndTrackLocations(parser, ctx)", JSON_VALUES)
                                }
                                .elseBlock { stmt("%T.skipValue(parser)", JSON_VALUES) }
                        }
                    }
                }
            }
        }
    }

    private fun JavaEmitter.emitKeyMembership(keys: Collection<String>) {
        when (keys.size) {
            0 -> ret("false")
            1 -> ret("%S.equals(key)", keys.first())
            else -> {
                val labels = keys.joinToString(", ") { JavaSyntax.quoteString(it) }
                line("return switch (key) {")
                indented {
                    line("case %L -> true;", labels)
                    line("default -> false;")
                }
                rawLine("};")
            }
        }
    }

    private fun JavaEmitter.emitFieldShardSwitch(
        shardEntries: List<TrackedKey>,
        slotChunkByName: Map<String, Int>,
    ) {
        block("switch (key)") {
            for (tk in shardEntries) {
                block("case %S ->", tk.jsonKey) {
                    if (tk.fields.size == 1) {
                        emitSingleFieldDecode(tk.fields[0], slotChunkByName)
                    } else {
                        emitMultiFieldDecode(tk, slotChunkByName)
                    }
                }
            }
            block("default ->") { stmt("skipOrRetainRaw(parser, key, buf, ctx)") }
        }
    }

    private fun JavaEmitter.emitSingleFieldDecode(sp: ResolvedField, slotChunkByName: Map<String, Int>) {
        val slot = sp.bufferSlot
        val chunkMask = hexMaskLiteral(1L shl slotChunkByName.getValue(slot))
        val tokenCondition =
            when (sp.type) {
                FieldKind.STRING,
                FieldKind.HEX_ID,
                FieldKind.STORAGE_CLASS,
                FieldKind.ACCESS_SPECIFIER -> "t == %T.VALUE_STRING"
                FieldKind.BOOLEAN -> "(t == %T.VALUE_TRUE || t == %T.VALUE_FALSE)"
                FieldKind.INT,
                FieldKind.LONG -> "t == %T.VALUE_NUMBER_INT"
                FieldKind.QUAL_TYPE,
                FieldKind.NODE_REF,
                FieldKind.SOURCE_LOCATION -> "t == %T.START_OBJECT"
                FieldKind.BASE_SPECIFIER_LIST,
                FieldKind.STRING_LIST,
                FieldKind.INT_LIST,
                FieldKind.NODE_REF_LIST,
                FieldKind.QUAL_TYPE_LIST -> "t == %T.START_ARRAY"
            }

        val tokenArgs =
            if (sp.type == FieldKind.BOOLEAN) arrayOf<Any>(JSON_TOKEN, JSON_TOKEN) else arrayOf<Any>(JSON_TOKEN)

        ifBlock(tokenCondition, *tokenArgs) {
                when (sp.type) {
                    FieldKind.STRING -> {
                        if (sp.intern) {
                            stmt("%T val = ctx.intern(parser.getString())", JAVA_STRING)
                        } else {
                            stmt("%T val = parser.getString()", JAVA_STRING)
                        }
                        stmt("buf.%L = val", slot)
                        stmt("buf.dirtyMask |= %L", chunkMask)
                        ifBlock("buf.retainRaw") { stmt("buf.putRawAttribute(key, val)") }
                    }
                    FieldKind.HEX_ID -> {
                        ifBlock("buf.retainRaw") {
                                stmt("%T raw = parser.getString()", JAVA_STRING)
                                stmt("buf.%L = %T.parse(raw)", slot, HEX_ID_PARSER)
                                stmt("buf.putRawAttribute(key, raw)")
                            }
                            .elseBlock { stmt("buf.%L = %T.parse(parser)", slot, HEX_ID_PARSER) }
                        stmt("buf.dirtyMask |= %L", chunkMask)
                    }
                    FieldKind.STORAGE_CLASS -> {
                        stmt("%T raw = parser.getString()", JAVA_STRING)
                        stmt("buf.%L = %T.parseStorageClass(raw)", slot, JSON_VALUES)
                        stmt("buf.dirtyMask |= %L", chunkMask)
                        ifBlock("buf.retainRaw") { stmt("buf.putRawAttribute(key, raw)") }
                    }
                    FieldKind.ACCESS_SPECIFIER -> {
                        stmt("%T raw = parser.getString()", JAVA_STRING)
                        stmt("buf.%L = %T.parseAccess(raw)", slot, JSON_VALUES)
                        stmt("buf.dirtyMask |= %L", chunkMask)
                        ifBlock("buf.retainRaw") { stmt("buf.putRawAttribute(key, raw)") }
                    }
                    FieldKind.BOOLEAN -> {
                        stmt("boolean val = t == %T.VALUE_TRUE", JSON_TOKEN)
                        stmt("buf.%L = val", slot)
                        stmt("buf.dirtyMask |= %L", chunkMask)
                        ifBlock("buf.retainRaw") { stmt("buf.putRawAttribute(key, val)") }
                    }
                    FieldKind.INT -> {
                        tryBlock {
                                stmt("int val = parser.getIntValue()")
                                stmt("buf.%L = val", slot)
                                stmt("buf.dirtyMask |= %L", chunkMask)
                                ifBlock("buf.retainRaw") { stmt("buf.putRawAttribute(key, (long) val)") }
                            }
                            .chain("catch (%T ignored)", INPUT_COERCION_EXCEPTION) {
                                stmt("skipOrRetainRaw(parser, key, buf, ctx)")
                            }
                    }
                    FieldKind.LONG -> {
                        tryBlock {
                                stmt("long val = parser.getLongValue()")
                                stmt("buf.%L = val", slot)
                                stmt("buf.dirtyMask |= %L", chunkMask)
                                ifBlock("buf.retainRaw") { stmt("buf.putRawAttribute(key, val)") }
                            }
                            .chain("catch (%T ignored)", INPUT_COERCION_EXCEPTION) {
                                stmt("skipOrRetainRaw(parser, key, buf, ctx)")
                            }
                    }
                    FieldKind.QUAL_TYPE ->
                        emitNullableObjectDecode(
                            slot,
                            chunkMask,
                            QUAL_TYPE,
                            "%T.readQualType(parser, ctx)",
                            JSON_VALUES,
                        )
                    FieldKind.NODE_REF ->
                        emitNullableObjectDecode(
                            slot,
                            chunkMask,
                            FieldRules.NODE_REF,
                            "%T.readNodeRef(parser, ctx)",
                            JSON_VALUES,
                        )
                    FieldKind.SOURCE_LOCATION ->
                        emitNullableObjectDecode(
                            slot,
                            chunkMask,
                            SOURCE_LOCATION,
                            "%T.readLocation(parser, ctx)",
                            LOCATION_READER,
                        )
                    FieldKind.BASE_SPECIFIER_LIST ->
                        emitCollectionDecode(
                            slot,
                            chunkMask,
                            FieldRules.jvmType(sp.type, false),
                            "%T.readBases(parser, ctx)",
                            JSON_VALUES,
                        )
                    FieldKind.STRING_LIST ->
                        emitCollectionDecode(
                            slot,
                            chunkMask,
                            FieldRules.jvmType(sp.type, false),
                            "%T.readStringList(parser, ctx, ${sp.intern})",
                            JSON_VALUES,
                        )
                    FieldKind.INT_LIST -> {
                        ifBlock("buf.retainRaw") {
                                stmt("%T raw = %T.readRawValue(parser, ctx)", JAVA_OBJECT, JSON_VALUES)
                                ifBlock("raw instanceof %T<?> rawList", JAVA_LIST) {
                                    stmt("buf.putRawAttribute(key, rawList)")
                                    stmt("buf.%L = %T.extractInts(rawList)", slot, JSON_VALUES)
                                    stmt("buf.dirtyMask |= %L", chunkMask)
                                }
                            }
                            .elseBlock {
                                stmt("%T val = %T.readIntList(parser)", FieldRules.jvmType(sp.type, false), JSON_VALUES)
                                stmt("buf.%L = val", slot)
                                stmt("buf.dirtyMask |= %L", chunkMask)
                            }
                    }
                    FieldKind.NODE_REF_LIST ->
                        emitCollectionDecode(
                            slot,
                            chunkMask,
                            FieldRules.jvmType(sp.type, false),
                            "%T.readNodeRefList(parser, ctx)",
                            JSON_VALUES,
                        )
                    FieldKind.QUAL_TYPE_LIST ->
                        emitCollectionDecode(
                            slot,
                            chunkMask,
                            FieldRules.jvmType(sp.type, false),
                            "%T.readQualTypeList(parser, ctx)",
                            JSON_VALUES,
                        )
                }
            }
            .elseBlock { stmt("skipOrRetainRaw(parser, key, buf, ctx)") }
    }

    private fun JavaEmitter.emitNullableObjectDecode(
        slot: String,
        chunkMask: String,
        valType: JvmType,
        callExpr: String,
        helperClass: JvmType,
    ) {
        stmt("%T val = $callExpr", valType, helperClass)
        stmt("buf.%L = val", slot)
        stmt("buf.dirtyMask |= %L", chunkMask)
        ifBlock("buf.retainRaw && val != null") { stmt("buf.putRawAttribute(key, val)") }
    }

    private fun JavaEmitter.emitCollectionDecode(
        slot: String,
        chunkMask: String,
        valType: JvmType,
        callExpr: String,
        helperClass: JvmType,
    ) {
        stmt("%T val = $callExpr", valType, helperClass)
        stmt("buf.%L = val", slot)
        stmt("buf.dirtyMask |= %L", chunkMask)
        ifBlock("buf.retainRaw") { stmt("buf.putRawAttribute(key, %T.copyOf(val))", JAVA_LIST) }
    }

    private fun JavaEmitter.emitMultiFieldDecode(tk: TrackedKey, slotChunkByName: Map<String, Int>) {
        val strSpecs = tk.fields.filter { it.type == FieldKind.STRING }
        val boolSpecs = tk.fields.filter { it.type == FieldKind.BOOLEAN }
        val intSpecs = tk.fields.filter { it.type == FieldKind.INT }
        val longSpecs = tk.fields.filter { it.type == FieldKind.LONG }

        fun maskOf(specs: List<ResolvedField>): Long {
            var m = 0L
            for (s in specs) {
                m = m or (1L shl slotChunkByName.getValue(s.bufferSlot))
            }
            return m
        }

        val strMask = maskOf(strSpecs)
        val boolMask = maskOf(boolSpecs)
        val intMask = maskOf(intSpecs)
        val longMask = maskOf(longSpecs)

        fun emitStringAssignment(expr: String) {
            if (strSpecs.isEmpty()) return
            val intern = strSpecs.any { it.intern }
            val exprVar = if (intern) "ctx.intern($expr)" else expr
            stmt("%T sVal = %L", JAVA_STRING, exprVar)
            for (ss in strSpecs) {
                stmt("buf.%L = sVal", ss.bufferSlot)
            }
        }

        block("switch (t)") {
            if (strSpecs.isNotEmpty()) {
                block("case VALUE_STRING ->") {
                    stmt("%T s = parser.getString()", JAVA_STRING)
                    emitStringAssignment("s")
                    stmt("buf.dirtyMask |= %L", hexMaskLiteral(strMask))
                    ifBlock("buf.retainRaw") { stmt("buf.putRawAttribute(key, s)") }
                }
            }
            if (boolSpecs.isNotEmpty()) {
                block("case VALUE_TRUE, VALUE_FALSE ->") {
                    stmt("boolean b = t == %T.VALUE_TRUE", JSON_TOKEN)
                    for (bs in boolSpecs) {
                        stmt("buf.%L = b", bs.bufferSlot)
                    }
                    emitStringAssignment("Boolean.toString(b)")
                    stmt("buf.dirtyMask |= %L", hexMaskLiteral(boolMask or strMask))
                    ifBlock("buf.retainRaw") { stmt("buf.putRawAttribute(key, b)") }
                }
            }
            if (longSpecs.isNotEmpty() || intSpecs.isNotEmpty()) {
                block("case VALUE_NUMBER_INT ->") {
                    tryBlock {
                            if (longSpecs.isNotEmpty()) {
                                stmt("long v = parser.getLongValue()")
                                for (ls in longSpecs) {
                                    stmt("buf.%L = v", ls.bufferSlot)
                                }
                                if (intSpecs.isNotEmpty()) {
                                    ifBlock("v >= Integer.MIN_VALUE && v <= Integer.MAX_VALUE") {
                                        for (ispec in intSpecs) {
                                            stmt("buf.%L = (int) v", ispec.bufferSlot)
                                        }
                                    }
                                }
                                emitStringAssignment("Long.toString(v)")
                                stmt("buf.dirtyMask |= %L", hexMaskLiteral(longMask or intMask or strMask))
                                ifBlock("buf.retainRaw") { stmt("buf.putRawAttribute(key, v)") }
                            } else {
                                stmt("int v = parser.getIntValue()")
                                for (ispec in intSpecs) {
                                    stmt("buf.%L = v", ispec.bufferSlot)
                                }
                                emitStringAssignment("Integer.toString(v)")
                                stmt("buf.dirtyMask |= %L", hexMaskLiteral(intMask or strMask))
                                ifBlock("buf.retainRaw") { stmt("buf.putRawAttribute(key, (long) v)") }
                            }
                        }
                        .chain("catch (%T ignored)", INPUT_COERCION_EXCEPTION) {
                            if (strSpecs.isNotEmpty()) {
                                emitStringAssignment("parser.getString()")
                                stmt("buf.dirtyMask |= %L", hexMaskLiteral(strMask))
                            }
                            stmt("skipOrRetainRaw(parser, key, buf, ctx)")
                        }
                }
            }
            block("default ->") { stmt("skipOrRetainRaw(parser, key, buf, ctx)") }
        }
    }

    private fun generateNodeFactory(schema: ResolvedSchema): SourceFile {
        val concreteByCat =
            AstCategory.entries.associateWith { cat -> schema.nodesByCategory[cat].orEmpty().filter { !it.isAbstract } }
        val shardsByCat = concreteByCat.mapValues { (_, nodes) ->
            shardByFirstChar(nodes, MAX_FACTORY_BUCKET_SIZE) { it.kind }
        }

        return javaFile(AST_PKG, "NodeFactory") {
            fileHeader(SPDX_HEADER)
            classDecl("NodeFactory") {
                packagePrivate()
                final()
                doc("Generated sharded switch factory converting {@link NodeBuffer} into immutable {@link AstNode}s.")
                body {
                    field("EMPTY_TYPE") {
                        private()
                        static()
                        final()
                        type(QUAL_TYPE)
                        init("new %T(%S, null)", QUAL_TYPE, "")
                    }

                    for (cat in AstCategory.entries) {
                        val suffix = cat.rootInterface.removeSuffix("Node").uppercase()
                        val keys = collectCategoryFallbackJsonKeys(schema, cat)
                        field("${suffix}_BASE_KEYS") {
                            private()
                            static()
                            final()
                            type(JAVA_SET[JAVA_STRING])
                            if (keys.isEmpty()) {
                                init("%T.of()", JAVA_SET)
                            } else {
                                init("%T.of(%L)", JAVA_SET, keys.joinToString(", ") { JavaSyntax.quoteString(it) })
                            }
                        }
                    }

                    blankLine()
                    constructor("NodeFactory") {
                        private()
                        body {}
                    }

                    blankLine()
                    method("create") {
                        packagePrivate()
                        static()
                        returns(AST_NODE)
                        param(NODE_BUFFER, "b")
                        param(JavaTypes.BOOLEAN, "retainRawAttributes")
                        body {
                            stmt("%T kind = b.kind", JAVA_STRING)
                            ifBlock("kind.isEmpty() && b.id == 0L && !b.hasNonIdKey") {
                                ret("%T.INSTANCE", NULL_NODE)
                            }
                            stmt("%T node", AST_NODE)
                            ifBlock("kind.endsWith(%S)", "Attr") { stmt("node = createAttr(b, kind)") }
                                .elseIf("kind.endsWith(%S)", "Decl") { stmt("node = createDecl(b, kind)") }
                                .elseIf("kind.endsWith(%S)", "Type") { stmt("node = createType(b, kind)") }
                                .elseIf("kind.endsWith(%S)", "Comment") { stmt("node = createComment(b, kind)") }
                                .elseIf("kind.endsWith(%S)", "Stmt") { stmt("node = createStmt(b, kind)") }
                                .elseBlock { stmt("node = createExpr(b, kind)") }
                            ret("node != null ? node : fallback(b, kind, retainRawAttributes)")
                        }
                    }

                    blankLine()
                    method("isKnownKind") {
                        packagePrivate()
                        static()
                        returns(JavaTypes.BOOLEAN)
                        param(JAVA_STRING, "kind")
                        body {
                            ifBlock("kind.isEmpty()") { ret("false") }
                            ifBlock("kind.endsWith(%S)", "Attr") { ret("isKnownAttr(kind)") }
                                .elseIf("kind.endsWith(%S)", "Decl") { ret("isKnownDecl(kind)") }
                                .elseIf("kind.endsWith(%S)", "Type") { ret("isKnownType(kind)") }
                                .elseIf("kind.endsWith(%S)", "Comment") { ret("isKnownComment(kind)") }
                                .elseIf("kind.endsWith(%S)", "Stmt") { ret("isKnownStmt(kind)") }
                            ret("isKnownExpr(kind)")
                        }
                    }

                    for (cat in AstCategory.entries) {
                        val suffix = cat.rootInterface.removeSuffix("Node")
                        val shards = shardsByCat.getValue(cat)
                        emitCategoryCreateMethods(cat, suffix, shards)
                        emitCategoryKnownMethods(suffix, shards)
                    }

                    blankLine()
                    method("fallback") {
                        private()
                        static()
                        returns(AST_NODE)
                        param(NODE_BUFFER, "b")
                        param(JAVA_STRING, "kind")
                        param(JavaTypes.BOOLEAN, "retain")
                        body {
                            for (cat in AstCategory.entries) {
                                val suffix = cat.rootInterface.removeSuffix("Node")
                                val constName = "${suffix.uppercase()}_BASE_KEYS"
                                val otherImplType = JvmType.ClassName(AST_PKG, "${suffix}Impls", "Other${suffix}Impl")
                                val baseArgs = fallbackBaseArgs(schema, cat)
                                val allArgs = buildList {
                                    addAll(
                                        listOf(
                                            "b.id",
                                            "kind",
                                            "b.loc",
                                            "b.range",
                                            "b.isImplicit",
                                            "b.isInvalid",
                                        )
                                    )
                                    addAll(baseArgs)
                                    addAll(
                                        listOf(
                                            "b.freezeRawAttributes(retain, $constName)",
                                            "b.freezeInnerWithFiller()",
                                        )
                                    )
                                }
                                    .joinToString(", ")
                                if (cat == AstCategory.EXPR) {
                                    ifBlock(
                                        "kind.endsWith(%S) || kind.endsWith(%S) || kind.endsWith(%S)",
                                        "Expr",
                                        "Literal",
                                        "Operator",
                                    ) {
                                        ret("new %T(%L)", otherImplType, allArgs)
                                    }
                                } else {
                                    ifBlock("kind.endsWith(%S)", suffix) { ret("new %T(%L)", otherImplType, allArgs) }
                                }
                            }
                            ret(
                                "new %T(b.id, kind, b.loc, b.range, b.isImplicit, b.isInvalid, b.freezeRawAttributes(retain, %T.of()), b.freezeInnerWithFiller())",
                                UNKNOWN_NODE,
                                JAVA_SET,
                            )
                        }
                    }
                }
            }
        }
    }

    private fun JavaEmitter.emitCategoryCreateMethods(
        cat: AstCategory,
        suffix: String,
        shards: List<CharShard<ResolvedNode>>,
    ) {
        if (shards.size <= 1) {
            emitSwitchMethod("create$suffix", cat, shards.firstOrNull()?.items.orEmpty())
            return
        }
        blankLine()
        method("create$suffix") {
            private()
            static()
            annotation(NULLABLE_ANN)
            returns(AST_NODE)
            param(NODE_BUFFER, "b")
            param(JAVA_STRING, "kind")
            body {
                if (cat == AstCategory.EXPR) {
                    ifBlock("kind.isEmpty()") { ret("null") }
                }
                stmt("char c0 = kind.charAt(0)")
                var chain =
                    ifBlock("c0 <= %L", charLiteral(shards[0].maxChar)) {
                        ret("create${suffix}0(b, kind)")
                    }
                for (i in 1 until shards.lastIndex) {
                    chain =
                        chain.elseIf("c0 <= %L", charLiteral(shards[i].maxChar)) {
                            ret("create${suffix}$i(b, kind)")
                        }
                }
                chain.elseBlock { ret("create${suffix}${shards.lastIndex}(b, kind)") }
            }
        }
        for ((idx, shard) in shards.withIndex()) {
            emitSwitchMethod("create${suffix}$idx", cat, shard.items)
        }
    }

    private fun JavaEmitter.emitCategoryKnownMethods(suffix: String, shards: List<CharShard<ResolvedNode>>) {
        if (shards.size <= 1) {
            emitKnownKindSwitch("isKnown$suffix", shards.firstOrNull()?.items.orEmpty())
            return
        }
        blankLine()
        method("isKnown$suffix") {
            private()
            static()
            returns(JavaTypes.BOOLEAN)
            param(JAVA_STRING, "kind")
            body {
                stmt("char c0 = kind.charAt(0)")
                var chain =
                    ifBlock("c0 <= %L", charLiteral(shards[0].maxChar)) {
                        ret("isKnown${suffix}0(kind)")
                    }
                for (i in 1 until shards.lastIndex) {
                    chain =
                        chain.elseIf("c0 <= %L", charLiteral(shards[i].maxChar)) {
                            ret("isKnown${suffix}$i(kind)")
                        }
                }
                chain.elseBlock { ret("isKnown${suffix}${shards.lastIndex}(kind)") }
            }
        }
        for ((idx, shard) in shards.withIndex()) {
            emitKnownKindSwitch("isKnown${suffix}$idx", shard.items)
        }
    }

    private fun collectCategoryFallbackJsonKeys(schema: ResolvedSchema, cat: AstCategory): Set<String> =
        schema.categoryBaseFields[cat]
            .orEmpty()
            .filterNot { it.interfaceDefaultOnly }
            .mapTo(LinkedHashSet()) {
                it.jsonKey
            }

    private fun fallbackBaseArgs(schema: ResolvedSchema, cat: AstCategory): List<String> =
        schema.categoryBaseFields[cat].orEmpty().filter { !it.interfaceDefaultOnly }.map(FieldRules::bufferArgExpr)

    private fun JavaEmitter.emitSwitchMethod(
        methodName: String,
        cat: AstCategory,
        nodes: List<ResolvedNode>,
    ) {
        val implsClass = "${cat.rootInterface.removeSuffix("Node")}Impls"
        blankLine()
        method(methodName) {
            private()
            static()
            annotation(NULLABLE_ANN)
            returns(AST_NODE)
            param(NODE_BUFFER, "b")
            param(JAVA_STRING, "kind")
            body {
                if (nodes.isEmpty()) {
                    ret("null")
                } else {
                    line("return switch (kind) {")
                    indented {
                        for (n in nodes) {
                            val ctorType = JvmType.ClassName(AST_PKG, implsClass, "${n.javaName}Impl")
                            val fields = n.effectiveFields.filter { !it.interfaceDefaultOnly }
                            val args = ArrayList<String>(fields.size + 7)
                            args.add("b.id")
                            args.add("b.loc")
                            args.add("b.range")
                            args.add("b.isImplicit")
                            args.add("b.isInvalid")
                            for (f in fields) {
                                args.add(FieldRules.bufferArgExpr(f))
                            }
                            if (n.javaName in FieldRules.ARRAY_FILLER_NODES) {
                                args.add("b.arrayFiller")
                                args.add("b.freezeInner()")
                            } else {
                                args.add("b.freezeInnerWithFiller()")
                            }
                            line("case %S -> new %T(%L);", n.kind, ctorType, args.joinToString(", "))
                        }
                        line("default -> null;")
                    }
                    rawLine("};")
                }
            }
        }
    }

    private fun JavaEmitter.emitKnownKindSwitch(methodName: String, nodes: List<ResolvedNode>) {
        blankLine()
        method(methodName) {
            private()
            static()
            returns(JavaTypes.BOOLEAN)
            param(JAVA_STRING, "kind")
            body {
                if (nodes.isEmpty()) {
                    ret("false")
                } else {
                    val labels = nodes.joinToString(", ") { JavaSyntax.quoteString(it.kind) }
                    line("return switch (kind) {")
                    indented {
                        line("case %L -> true;", labels)
                        line("default -> false;")
                    }
                    rawLine("};")
                }
            }
        }
    }
}
