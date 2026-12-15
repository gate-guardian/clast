// SPDX-License-Identifier: Apache-2.0

package dev.gateguardian.clast

import java.util.EnumMap

/**
 * Offline resolver merging upstream {@code clang-nodes.json} and local {@code clang-fields.json} into a validated
 * [ResolvedSchema] with inferred nullability, derived buffer slots, and dumper coverage auditing.
 */
object SchemaResolver {
    private val CORE_AST_NODE_KEYS =
        setOf("id", "kind", "loc", "range", "isImplicit", "implicit", "isInvalid", "inner", "array_filler")

    private val RESERVED_BUFFER_SLOTS =
        setOf(
            "id",
            "kind",
            "loc",
            "range",
            "isImplicit",
            "isInvalid",
            "hasNonIdKey",
            "arrayFiller",
            "retainRaw",
            "dirtyMask",
            "rawAttributes",
            "inner",
        )

    private val RESERVED_AST_NODE_MEMBERS =
        setOf(
            "id",
            "kind",
            "loc",
            "range",
            "isImplicit",
            "isInvalid",
            "inner",
            "children",
            "descendants",
            "selfAndDescendants",
            "walk",
        )

    private val MULTI_FIELD_SUPPORTED_KINDS = setOf(FieldKind.STRING, FieldKind.BOOLEAN, FieldKind.INT, FieldKind.LONG)

    fun resolve(upstream: UpstreamNodesFile, config: FieldsConfig): ResolvedSchema {
        require(upstream.schemaVersion == 2) { "Unsupported upstream schemaVersion: ${upstream.schemaVersion}" }
        require(upstream.clangVersion.isNotBlank()) { "clangVersion must not be blank" }
        require(upstream.llvmTag.isNotBlank()) { "llvmTag must not be blank" }
        require(upstream.sourceChecksums.isNotEmpty()) { "sourceChecksums must not be empty" }

        // 1. Normalize FieldConfig -> preliminary field metadata (slot assigned after union-find).
        val baseDrafts = EnumMap<AstCategory, List<FieldDraft>>(AstCategory::class.java)
        for (cat in AstCategory.entries) {
            val drafts = config.categoryBaseFields[cat].orEmpty().map { toDraft(cat.rootInterface, it) }
            if (drafts.isNotEmpty()) {
                baseDrafts[cat] = drafts
            }
        }

        val nodeFieldDrafts = config.nodeFields.mapValues { (owner, list) -> list.map { toDraft(owner, it) } }

        // 2. Collect all active fields across categories & nodes to compute deterministic bufferSlot assignments.
        val allActiveDrafts = ArrayList<FieldDraft>()
        for (cat in AstCategory.entries) {
            allActiveDrafts.addAll(baseDrafts[cat].orEmpty().filter { !it.interfaceDefaultOnly })
        }

        // Filter upstream categories, merge synthetic nodes, prune empty abstract nodes, and order topologically.
        val finalizedNodesByCat = EnumMap<AstCategory, List<FinalizedNode>>(AstCategory::class.java)
        for (cat in AstCategory.entries) {
            val rawNodes = upstream.categories[cat].orEmpty()
            val filtered = filterCategory(rawNodes, config)
            val synthetics =
                config.syntheticNodes[cat].orEmpty().map { syn ->
                    FinalizedNode(
                        kind = syn.kind,
                        javaName = syn.javaName,
                        parent = syn.parent,
                        isAbstract = syn.isAbstract,
                    )
                }
            val finalized = finalizeCategory(filtered, synthetics)
            finalizedNodesByCat[cat] = finalized
            for (n in finalized) {
                allActiveDrafts.addAll(nodeFieldDrafts[n.javaName].orEmpty().filter { !it.interfaceDefaultOnly })
            }
        }

        val slotByKey = assignBufferSlots(allActiveDrafts)

        fun materialize(d: FieldDraft): ResolvedField {
            val slot =
                if (d.interfaceDefaultOnly) {
                    d.name
                } else {
                    slotByKey.getValue(SlotKey(d.jsonKey, d.storageShape))
                }
            return ResolvedField(
                name = d.name,
                type = d.type,
                jsonKey = d.jsonKey,
                nullable = d.nullable,
                intern = d.intern,
                defaultExpr = d.defaultExpr,
                bufferSlot = slot,
                inherited = d.inherited,
                interfaceDefaultOnly = d.interfaceDefaultOnly,
                doc = d.doc,
            )
        }

        val resolvedBaseFields = EnumMap<AstCategory, List<ResolvedField>>(AstCategory::class.java)
        for ((cat, drafts) in baseDrafts) {
            resolvedBaseFields[cat] = drafts.map(::materialize)
        }

        val resolvedNodesByCat = EnumMap<AstCategory, List<ResolvedNode>>(AstCategory::class.java)
        for (cat in AstCategory.entries) {
            val finalized = finalizedNodesByCat.getValue(cat)
            val baseList = resolvedBaseFields[cat].orEmpty()
            val ownByName = LinkedHashMap<String, List<ResolvedField>>()
            for (n in finalized) {
                ownByName[n.javaName] = nodeFieldDrafts[n.javaName].orEmpty().map(::materialize)
            }
            val effectiveByName = resolveEffectiveFields(finalized, baseList, ownByName)
            resolvedNodesByCat[cat] = finalized.map { n ->
                ResolvedNode(
                    kind = n.kind,
                    javaName = n.javaName,
                    parent = n.parent,
                    isAbstract = n.isAbstract,
                    ownFields = ownByName.getValue(n.javaName),
                    effectiveFields = effectiveByName.getValue(n.javaName),
                )
            }
        }

        val bufferSlots = collectUniqueSlots(resolvedBaseFields, resolvedNodesByCat)
        val trackedKeys = collectTrackedKeys(resolvedBaseFields, resolvedNodesByCat)
        val directLocationKeys = HashSet<String>()
        for (tk in trackedKeys) {
            if (tk.fields.any { it.type == FieldKind.SOURCE_LOCATION }) {
                directLocationKeys.add(tk.jsonKey)
            }
        }
        val locationContainerKeys = (upstream.locationContainerKeys - CORE_AST_NODE_KEYS - directLocationKeys).sorted()

        val resolved =
            ResolvedSchema(
                clangVersion = upstream.clangVersion,
                llvmTag = upstream.llvmTag,
                categoryBaseFields = resolvedBaseFields,
                nodesByCategory = resolvedNodesByCat,
                bufferSlots = bufferSlots,
                trackedKeys = trackedKeys,
                locationContainerKeys = locationContainerKeys,
            )
        verify(resolved)
        return resolved
    }

    fun auditDumperCoverage(
        upstream: UpstreamNodesFile,
        config: FieldsConfig,
        resolved: ResolvedSchema,
    ): DumperAuditResult {
        val nodeByName = HashMap<String, Pair<AstCategory, ResolvedNode>>()
        val childrenByParent = HashMap<String, MutableList<String>>()
        for ((cat, list) in resolved.nodesByCategory) {
            for (n in list) {
                nodeByName[n.javaName] = cat to n
                if (n.parent != null) {
                    childrenByParent.getOrPut(n.parent) { ArrayList() }.add(n.javaName)
                }
            }
        }

        val mappedKeysCache = HashMap<String, Set<String>>()
        val categoryKeysCache = EnumMap<AstCategory, Set<String>>(AstCategory::class.java)
        fun mappedKeysForCategory(cat: AstCategory): Set<String> =
            categoryKeysCache.getOrPut(cat) {
                val keys = HashSet(CORE_AST_NODE_KEYS)
                for (f in resolved.categoryBaseFields[cat].orEmpty()) {
                    keys.add(f.jsonKey)
                }
                for (n in resolved.nodesByCategory[cat].orEmpty()) {
                    for (f in n.ownFields) {
                        keys.add(f.jsonKey)
                    }
                }
                keys
            }

        fun mappedKeysForHierarchy(nodeName: String): Set<String> =
            mappedKeysCache.getOrPut(nodeName) {
                val (cat, node) = nodeByName.getValue(nodeName)
                val keys = HashSet(CORE_AST_NODE_KEYS)
                for (f in resolved.categoryBaseFields[cat].orEmpty()) {
                    keys.add(f.jsonKey)
                }
                for (f in node.effectiveFields) {
                    keys.add(f.jsonKey)
                }
                // A base Clang visitor such as VisitVarDecl may emit attributes modeled on subclasses
                // (e.g. ParmVarDecl.explicitObjectParameter or ClassTemplateSpecializationDecl.strict-pack-match).
                val queue = ArrayDeque<String>()
                queue.addAll(childrenByParent[nodeName].orEmpty())
                while (queue.isNotEmpty()) {
                    val subName = queue.removeFirst()
                    val subNode = nodeByName.getValue(subName).second
                    for (f in subNode.ownFields) {
                        keys.add(f.jsonKey)
                    }
                    queue.addAll(childrenByParent[subName].orEmpty())
                }
                keys
            }

        val activelyIgnoredKeys = HashSet<String>()
        val activelyIgnoredAux = HashSet<String>()
        val unmapped = LinkedHashSet<String>()
        val overloadedMatch = Regex("""^[Vv]isit\(([^)]+)\)$""")
        for ((vName, keys) in upstream.dumperKeys) {
            val overloadParam = overloadedMatch.matchEntire(vName)?.groupValues?.get(1)
            val nodeMapped: Set<String>?
            if (overloadParam != null) {
                if (config.excludedPrefixes.any { overloadParam.startsWith(it) }) continue
                if (overloadParam.endsWith("TemplateArgument")) continue
                nodeMapped =
                    when (overloadParam) {
                        "Decl" -> mappedKeysForCategory(AstCategory.DECL)
                        "Stmt" -> mappedKeysForCategory(AstCategory.STMT) + mappedKeysForCategory(AstCategory.EXPR)
                        "Type" -> mappedKeysForCategory(AstCategory.TYPE)
                        "Attr" -> mappedKeysForCategory(AstCategory.ATTR)
                        "Comment" -> mappedKeysForCategory(AstCategory.COMMENT)
                        "QualType" -> mappedKeysForHierarchy("QualTypeNode")
                        else -> {
                            if (overloadParam in config.ignoredAuxiliaryVisitors) {
                                activelyIgnoredAux.add(overloadParam)
                                continue
                            }
                            if (overloadParam in nodeByName) mappedKeysForHierarchy(overloadParam) else null
                        }
                    }
            } else {
                val nodeBase = vName.removePrefix("Visit").removePrefix("visit")
                if (config.excludedPrefixes.any { nodeBase.startsWith(it) }) continue
                if (nodeBase.endsWith("TemplateArgument")) continue
                nodeMapped = if (nodeBase in nodeByName) mappedKeysForHierarchy(nodeBase) else null
            }
            for (k in keys) {
                val isMapped = nodeMapped != null && k in nodeMapped
                if (isMapped) continue
                if (k in config.ignoredDumperKeys) {
                    activelyIgnoredKeys.add(k)
                } else {
                    unmapped.add("$vName:$k")
                }
            }
        }

        val staleIgnored = config.ignoredDumperKeys.filter { it !in activelyIgnoredKeys }.sorted()
        val staleAux = config.ignoredAuxiliaryVisitors.filter { it !in activelyIgnoredAux }.sorted()
        return DumperAuditResult(
            unmappedKeys = unmapped.toList(),
            staleIgnoredKeys = staleIgnored,
            staleIgnoredAuxiliaryVisitors = staleAux,
        )
    }

    private data class StorageShape(val type: FieldKind, val boxed: Boolean)

    private data class FieldDraft(
        val owner: String,
        val name: String,
        val type: FieldKind,
        val jsonKey: String,
        val nullable: Boolean,
        val intern: Boolean,
        val defaultExpr: String?,
        val inherited: Boolean,
        val interfaceDefaultOnly: Boolean,
        val doc: String?,
    ) {
        val needsBoxedBufferSlot: Boolean = type.isBoxablePrimitive() && (nullable || defaultExpr != null)
        val storageShape: StorageShape = StorageShape(type, needsBoxedBufferSlot)
    }

    private data class SlotKey(val jsonKey: String, val shape: StorageShape)

    private fun toDraft(owner: String, cfg: FieldConfig): FieldDraft {
        require(cfg.name.isNotBlank()) { "Blank field name on $owner" }
        require(cfg.name !in RESERVED_AST_NODE_MEMBERS) {
            "Field name '${cfg.name}' on $owner collides with reserved AstNode member"
        }
        val jsonKey = cfg.jsonKey ?: cfg.name
        require(jsonKey.isNotBlank()) { "Blank jsonKey on $owner.${cfg.name}" }
        if (!cfg.interfaceDefaultOnly) {
            require(jsonKey !in CORE_AST_NODE_KEYS) {
                "Field $owner.${cfg.name} uses core jsonKey '$jsonKey' without interfaceDefaultOnly=true"
            }
        }

        val nullable: Boolean =
            when {
                cfg.type.isAlwaysNonNull() -> {
                    require(cfg.nullable != true) {
                        "Field $owner.${cfg.name} of type ${cfg.type} cannot be nullable"
                    }
                    false
                }
                cfg.type.isBoxablePrimitive() -> cfg.nullable ?: false
                else -> {
                    // STRING, QUAL_TYPE, NODE_REF, SOURCE_LOCATION
                    val inferred = cfg.nullable ?: (cfg.defaultExpr == null)
                    if (!inferred && cfg.defaultExpr == null) {
                        throw IllegalArgumentException(
                            "Non-nullable field $owner.${cfg.name} of type ${cfg.type} must declare defaultExpr"
                        )
                    }
                    inferred
                }
            }

        val defaultExpr =
            if (cfg.interfaceDefaultOnly && cfg.defaultExpr == null && nullable) {
                "null"
            } else {
                cfg.defaultExpr
            }

        return FieldDraft(
            owner = owner,
            name = cfg.name,
            type = cfg.type,
            jsonKey = jsonKey,
            nullable = nullable,
            intern = cfg.intern,
            defaultExpr = defaultExpr,
            inherited = cfg.inherited,
            interfaceDefaultOnly = cfg.interfaceDefaultOnly,
            doc = cfg.doc,
        )
    }

    private fun assignBufferSlots(drafts: List<FieldDraft>): Map<SlotKey, String> {
        val draftsBySlotKey = LinkedHashMap<SlotKey, MutableList<FieldDraft>>()
        for (d in drafts) {
            draftsBySlotKey.getOrPut(SlotKey(d.jsonKey, d.storageShape)) { ArrayList() }.add(d)
        }

        val usedNames = HashSet(RESERVED_BUFFER_SLOTS)
        val slotByKey = LinkedHashMap<SlotKey, String>()
        for ((sk, groupDrafts) in draftsBySlotKey) {
            val preferred = groupDrafts.first().name
            var candidate = preferred
            if (!usedNames.add(candidate)) {
                val shapeSuffix =
                    when (sk.shape.type) {
                        FieldKind.LONG -> "Long"
                        FieldKind.INT -> "Int"
                        FieldKind.BOOLEAN -> "Bool"
                        else -> sk.jsonKey.replace(Regex("[^A-Za-z0-9_]"), "_").replaceFirstChar { it.uppercaseChar() }
                    }
                candidate = "$preferred$shapeSuffix"
                var seq = 2
                while (!usedNames.add(candidate)) {
                    candidate = "$preferred${shapeSuffix}_$seq"
                    seq++
                }
            }
            slotByKey[sk] = candidate
        }
        return slotByKey
    }

    private data class FinalizedNode(
        val kind: String,
        val javaName: String,
        val parent: String?,
        val isAbstract: Boolean,
    )

    private fun filterCategory(rawNodes: List<UpstreamNode>, config: FieldsConfig): List<FinalizedNode> {
        val byKind = rawNodes.associateBy { it.kind }

        fun isSelfExcluded(n: UpstreamNode): Boolean =
            n.tdName in config.excludedKinds ||
                n.kind in config.excludedKinds ||
                config.excludedPrefixes.any { n.tdName.startsWith(it) || n.kind.startsWith(it) } ||
                (n.langOpts.isNotEmpty() && n.langOpts.all { it in config.excludedLangOpts })

        val cache = HashMap<String, Boolean>()
        fun isExcludedTransitive(n: UpstreamNode): Boolean {
            cache[n.kind]?.let {
                return it
            }
            val excluded =
                isSelfExcluded(n) || (n.parent != null && byKind[n.parent]?.let { isExcludedTransitive(it) } == true)
            cache[n.kind] = excluded
            return excluded
        }

        return rawNodes
            .filter { !isExcludedTransitive(it) }
            .map { n ->
                FinalizedNode(
                    kind = n.kind,
                    javaName = n.kind,
                    parent = n.parent,
                    isAbstract = n.isAbstract,
                )
            }
    }

    private fun finalizeCategory(
        upstreamNodes: List<FinalizedNode>,
        syntheticNodes: List<FinalizedNode>,
    ): List<FinalizedNode> {
        val merged = LinkedHashMap<String, FinalizedNode>()
        for (n in upstreamNodes) merged[n.javaName] = n
        for (s in syntheticNodes) merged.putIfAbsent(s.javaName, s)

        // Prune abstract nodes with zero concrete descendants.
        var changed = true
        while (changed) {
            changed = false
            val childCounts = HashMap<String, Int>()
            for (n in merged.values) {
                n.parent?.let { childCounts[it] = (childCounts[it] ?: 0) + 1 }
            }
            val iter = merged.entries.iterator()
            while (iter.hasNext()) {
                val n = iter.next().value
                if (n.isAbstract && (childCounts[n.javaName] ?: 0) == 0) {
                    iter.remove()
                    changed = true
                }
            }
        }

        val emitted = HashSet<String>()
        val ordered = ArrayList<FinalizedNode>(merged.size)
        fun visit(n: FinalizedNode) {
            if (!emitted.add(n.javaName)) return
            n.parent?.let { merged[it]?.let { p -> visit(p) } }
            ordered.add(n)
        }
        for (n in merged.values) visit(n)
        return ordered
    }

    private fun resolveEffectiveFields(
        nodes: List<FinalizedNode>,
        baseList: List<ResolvedField>,
        ownByName: Map<String, List<ResolvedField>>,
    ): Map<String, List<ResolvedField>> {
        val byName = nodes.associateBy { it.javaName }
        val resolved = LinkedHashMap<String, List<ResolvedField>>()
        val visiting = HashSet<String>()

        fun resolve(n: FinalizedNode): List<ResolvedField> {
            resolved[n.javaName]?.let {
                return it
            }
            require(visiting.add(n.javaName)) { "Cycle detected at ${n.javaName}" }
            val parentFields =
                if (n.parent == null) {
                    baseList.filter { it.inherited }
                } else {
                    val parentNode =
                        byName[n.parent]
                            ?: throw IllegalArgumentException(
                                "Node ${n.javaName} references missing parent '${n.parent}'"
                            )
                    resolve(parentNode).filter { it.inherited }
                }
            visiting.remove(n.javaName)
            val own = ownByName.getValue(n.javaName)
            val merged = ArrayList<ResolvedField>(parentFields.size + own.size)
            for (pf in parentFields) {
                val overrideField = own.firstOrNull { it.name == pf.name }
                merged.add(overrideField ?: pf)
            }
            for (nf in own) {
                if (merged.none { it.name == nf.name }) {
                    merged.add(nf)
                }
            }
            resolved[n.javaName] = merged
            return merged
        }
        for (n in nodes) resolve(n)
        return resolved
    }

    private fun collectUniqueSlots(
        baseFields: Map<AstCategory, List<ResolvedField>>,
        nodesByCat: Map<AstCategory, List<ResolvedNode>>,
    ): List<BufferSlot> {
        val map = LinkedHashMap<String, BufferSlot>()
        fun add(f: ResolvedField) {
            if (f.interfaceDefaultOnly) return
            map.putIfAbsent(
                f.bufferSlot,
                BufferSlot(f.bufferSlot, f.type, f.needsBoxedBufferSlot(), bufferResetExpr(f)),
            )
        }
        for (list in baseFields.values) list.forEach(::add)
        for (list in nodesByCat.values) list.forEach { n -> n.ownFields.forEach(::add) }
        return map.values.toList()
    }

    private fun collectTrackedKeys(
        baseFields: Map<AstCategory, List<ResolvedField>>,
        nodesByCat: Map<AstCategory, List<ResolvedNode>>,
    ): List<TrackedKey> {
        val byKey = LinkedHashMap<String, MutableList<ResolvedField>>()
        fun add(f: ResolvedField) {
            if (f.interfaceDefaultOnly) return
            byKey.getOrPut(f.jsonKey) { ArrayList() }.add(f)
        }
        for (list in baseFields.values) list.forEach(::add)
        for (list in nodesByCat.values) list.forEach { n -> n.ownFields.forEach(::add) }

        return byKey.entries.map { (jsonKey, fields) ->
            TrackedKey(jsonKey = jsonKey, fields = fields.distinctBy { it.bufferSlot })
        }
    }

    private fun bufferResetExpr(f: ResolvedField): String =
        when {
            f.nullable || f.needsBoxedBufferSlot() -> "null"
            f.type == FieldKind.INT -> "0"
            f.type == FieldKind.LONG -> "0L"
            f.type == FieldKind.HEX_ID -> "0L"
            f.type == FieldKind.BOOLEAN -> "false"
            f.type == FieldKind.STORAGE_CLASS -> "StorageClass.NONE"
            f.type == FieldKind.ACCESS_SPECIFIER -> "AccessSpecifier.NONE"
            else -> "null"
        }

    private fun verify(schema: ResolvedSchema) {
        val allConcreteKinds = HashSet<String>()
        val allJavaNames = HashSet<String>()
        val slotShapes = HashMap<String, StorageShape>()
        val slotInterns = HashMap<String, Boolean>()

        fun checkField(owner: String, f: ResolvedField) {
            if (!f.interfaceDefaultOnly) {
                require(f.bufferSlot !in RESERVED_BUFFER_SLOTS) {
                    "Reserved NodeBuffer field '${f.bufferSlot}' used by $owner.${f.name}"
                }
                val shape = StorageShape(f.type, f.needsBoxedBufferSlot())
                val prev = slotShapes.putIfAbsent(f.bufferSlot, shape)
                require(prev == null || prev == shape) {
                    "Conflicting storage shape for bufferSlot '${f.bufferSlot}': $prev vs $shape (at $owner.${f.name})"
                }
                val prevIntern = slotInterns.putIfAbsent(f.bufferSlot, f.intern)
                require(prevIntern == null || prevIntern == f.intern) {
                    "Conflicting intern flag for bufferSlot '${f.bufferSlot}': $prevIntern vs ${f.intern} (at $owner.${f.name})"
                }
            }
        }

        for ((cat, base) in schema.categoryBaseFields) {
            for (f in base) checkField(cat.rootInterface, f)
        }

        for (cat in AstCategory.entries) {
            val nodes = schema.nodesByCategory[cat].orEmpty()
            require(nodes.isNotEmpty()) { "Category ${cat.id} has no nodes" }

            val byJavaName = LinkedHashMap<String, ResolvedNode>()
            for (n in nodes) {
                require(byJavaName.put(n.javaName, n) == null) {
                    "Duplicate javaName '${n.javaName}' in category ${cat.id}"
                }
                require(allJavaNames.add("${cat.rootInterface}.${n.javaName}")) {
                    "Duplicate nested class ${cat.rootInterface}.${n.javaName}"
                }
                if (!n.isAbstract) {
                    require(allConcreteKinds.add(n.kind)) {
                        "Duplicate concrete AST kind '${n.kind}' across categories"
                    }
                    when (cat) {
                        AstCategory.ATTR ->
                            require(n.kind.endsWith("Attr")) { "Concrete attr kind '${n.kind}' must end with 'Attr'" }
                        AstCategory.DECL ->
                            require(n.kind.endsWith("Decl")) { "Concrete decl kind '${n.kind}' must end with 'Decl'" }
                        AstCategory.TYPE ->
                            require(n.kind.endsWith("Type")) { "Concrete type kind '${n.kind}' must end with 'Type'" }
                        AstCategory.COMMENT ->
                            require(n.kind.endsWith("Comment")) {
                                "Concrete comment kind '${n.kind}' must end with 'Comment'"
                            }
                        AstCategory.STMT ->
                            require(n.kind.endsWith("Stmt")) { "Concrete stmt kind '${n.kind}' must end with 'Stmt'" }
                        AstCategory.EXPR ->
                            require(
                                !n.kind.endsWith("Attr") &&
                                    !n.kind.endsWith("Decl") &&
                                    !n.kind.endsWith("Type") &&
                                    !n.kind.endsWith("Comment") &&
                                    !n.kind.endsWith("Stmt")
                            ) {
                                "Concrete expr kind '${n.kind}' must not collide with non-expr routing suffixes"
                            }
                    }
                }
                for (f in n.ownFields) checkField(n.javaName, f)
            }
        }

        for ((jsonKey, fields) in schema.trackedKeys) {
            if (fields.size > 1) {
                for (f in fields) {
                    require(f.type in MULTI_FIELD_SUPPORTED_KINDS) {
                        "Unsupported field type ${f.type} in multi-slot TrackedKey '$jsonKey' (at field ${f.name})"
                    }
                }
            }
        }
    }
}
