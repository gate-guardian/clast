// SPDX-License-Identifier: Apache-2.0

package dev.gateguardian.clast

import java.io.File
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.security.MessageDigest
import java.time.Duration
import java.util.EnumMap
import java.util.HexFormat
import java.util.Properties
import org.gradle.api.DefaultTask
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.TaskAction
import org.gradle.work.DisableCachingByDefault

/**
 * Pure upstream LLVM/Clang extractor: fetches TableGen AST definitions and {@code JSONNodeDumper.cpp} from the pinned
 * LLVM release (or local {@code -PllvmSourceDir=...}) and writes {@code schema/clang-nodes.json} without reading any
 * local Clast field configuration.
 */
@DisableCachingByDefault(because = "Explicit maintenance task syncing upstream LLVM node definitions on demand")
abstract class SyncClangSchemaTask : DefaultTask() {
    init {
        outputs.upToDateWhen { false }
    }

    @get:InputFile abstract val sourceManifestFile: RegularFileProperty

    @get:Input @get:Optional abstract val llvmTagOverride: Property<String>

    @get:Input @get:Optional abstract val clangVersionOverride: Property<String>

    @get:Input @get:Optional abstract val llvmSourceDirOverride: Property<String>

    @get:OutputFile abstract val nodesOutputFile: RegularFileProperty

    @TaskAction
    fun sync() {
        val props = Properties()
        sourceManifestFile.get().asFile.inputStream().use(props::load)

        val llvmTag = llvmTagOverride.orBlank() ?: props.req("llvmTag")
        val clangVersion =
            clangVersionOverride.orBlank()
                ?: llvmTagOverride.orBlank()?.removePrefix("llvmorg-")?.takeIf(String::isNotBlank)
                ?: props.req("clangVersion")
        val baseUrl = props.req("baseUrl").trimEnd('/')
        val localDir = llvmSourceDirOverride.orBlank()?.let(::File)

        val sourcePaths =
            mapOf(
                "DeclNodes.td" to props.req("declNodesPath"),
                "StmtNodes.td" to props.req("stmtNodesPath"),
                "TypeNodes.td" to props.req("typeNodesPath"),
                "Attr.td" to props.req("attrTdPath"),
                "CommentNodes.td" to props.req("commentNodesPath"),
                "JSONNodeDumper.cpp" to props.req("jsonDumperCppPath"),
            )

        val readSource: (String, String) -> String
        if (localDir != null) {
            readSource = { name, relPath ->
                val f = File(localDir, relPath)
                require(f.isFile) { "Missing local LLVM source file: ${f.absolutePath}" }
                logger.lifecycle("Reading {} from {}", name, f.absolutePath)
                f.readText()
            }
        } else {
            val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(20)).build()
            readSource = { name, relPath ->
                val url = "$baseUrl/$llvmTag/$relPath"
                logger.lifecycle("Fetching {} from {}", name, url)
                fetchText(client, url)
            }
        }

        val contents = mutableMapOf<String, String>()
        val checksums = mutableMapOf<String, String>()
        for ((name, relPath) in sourcePaths) {
            val text = readSource(name, relPath)
            contents[name] = text
            checksums[relPath] = sha256Hex(text)
        }

        val upstream = extractUpstream(clangVersion, llvmTag, checksums, contents)
        val outFile = nodesOutputFile.get().asFile
        outFile.parentFile.mkdirs()
        outFile.writeText(upstream.toJson())

        logger.lifecycle(
            "Wrote {} (clang={}, tag={}, nodes: {}, dumperVisitors={})",
            outFile.name,
            clangVersion,
            llvmTag,
            AstCategory.entries.joinToString { "${it.id}=${upstream.categories[it]?.size ?: 0}" },
            upstream.dumperKeys.size,
        )
    }

    internal fun extractUpstream(
        clangVersion: String,
        llvmTag: String,
        checksums: Map<String, String>,
        contents: Map<String, String>,
    ): UpstreamNodesFile {
        val categories = EnumMap<AstCategory, List<UpstreamNode>>(AstCategory::class.java)

        // 1. DeclNodes.td
        categories[AstCategory.DECL] =
            mapHierarchy(
                ClangSourceParser.parseHierarchyNodes(contents.getValue("DeclNodes.td"), "DeclNode", 2),
                rootName = "Decl",
                suffix = "Decl",
            )

        // 2 & 3. StmtNodes.td -> Stmt vs Expr
        run {
            val raw = ClangSourceParser.parseHierarchyNodes(contents.getValue("StmtNodes.td"), "StmtNode", 1)
            val byTd = raw.associateBy { it.tdName }
            fun isExprSubtree(tdName: String): Boolean {
                var cur = tdName
                while (true) {
                    if (cur == "Expr") return true
                    cur = byTd[cur]?.baseTdName ?: return false
                }
            }
            categories[AstCategory.STMT] = mapHierarchy(raw, rootName = "Stmt") { !isExprSubtree(it.tdName) }
            categories[AstCategory.EXPR] = mapHierarchy(raw, rootName = "Expr") { isExprSubtree(it.tdName) }
        }

        // 4. TypeNodes.td
        categories[AstCategory.TYPE] =
            mapHierarchy(
                ClangSourceParser.parseHierarchyNodes(contents.getValue("TypeNodes.td"), "TypeNode", 1),
                rootName = "Type",
            )

        // 5. Attr.td (preserve all non-ignored AST attrs with langOpts for offline filtering)
        run {
            val parsed = ClangSourceParser.parseAttrDefinitions(contents.getValue("Attr.td"))
            val abstractMap =
                parsed.abstractClasses
                    .filter { it.tdName != "Attr" && it.tdName != "IgnoredAttr" && it.isAstNode && !it.isIgnored }
                    .associateBy { it.tdName }

            val list = ArrayList<UpstreamNode>()
            for (c in abstractMap.values) {
                val parent = if (c.baseTdName == null || c.baseTdName == "Attr") null else c.baseTdName
                list.add(
                    UpstreamNode(
                        tdName = c.tdName,
                        kind = c.tdName,
                        parent = parent,
                        isAbstract = true,
                        langOpts = c.langOpts,
                    )
                )
            }
            for (attr in parsed.concreteAttrs) {
                if (!attr.isAstNode || attr.isIgnored) continue
                val baseName = attr.baseTdName ?: continue
                if (baseName == "IgnoredAttr") continue
                if (baseName != "Attr" && baseName !in abstractMap) continue
                val parent = if (baseName == "Attr") null else baseName
                list.add(
                    UpstreamNode(
                        tdName = attr.tdName,
                        kind = "${attr.tdName}Attr",
                        parent = parent,
                        isAbstract = false,
                        langOpts = attr.langOpts,
                    )
                )
            }
            categories[AstCategory.ATTR] = list
        }

        // 6. CommentNodes.td
        categories[AstCategory.COMMENT] =
            mapHierarchy(
                ClangSourceParser.parseHierarchyNodes(contents.getValue("CommentNodes.td"), "CommentNode", 1),
                rootName = "Comment",
            )

        val visitors = ClangSourceParser.parseDumperVisitors(contents.getValue("JSONNodeDumper.cpp"))
        val dumperKeys = visitors.entries.sortedBy { it.key }.associate { (name, info) -> name to info.keys.sorted() }
        val locationContainerKeys =
            ClangSourceParser.parseLocationContainerKeys(contents.getValue("JSONNodeDumper.cpp"))

        return UpstreamNodesFile(
            schemaVersion = 2,
            clangVersion = clangVersion,
            llvmTag = llvmTag,
            sourceChecksums = LinkedHashMap(checksums.toSortedMap()),
            categories = categories,
            dumperKeys = dumperKeys,
            locationContainerKeys = locationContainerKeys,
        )
    }

    private fun mapHierarchy(
        raw: List<ClangSourceParser.RawNodeDef>,
        rootName: String,
        suffix: String = "",
        predicate: (ClangSourceParser.RawNodeDef) -> Boolean = { true },
    ): List<UpstreamNode> =
        raw.filter { it.tdName != rootName && predicate(it) }
            .map { r ->
                val parent = if (r.baseTdName == null || r.baseTdName == rootName) null else "${r.baseTdName}$suffix"
                UpstreamNode(
                    tdName = r.tdName,
                    kind = "${r.tdName}$suffix",
                    parent = parent,
                    isAbstract = r.isAbstract,
                )
            }

    private fun fetchText(client: HttpClient, url: String): String {
        val req = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(30)).GET().build()
        val resp = client.send(req, HttpResponse.BodyHandlers.ofString())
        require(resp.statusCode() in 200..299) {
            "Failed to fetch $url: HTTP ${resp.statusCode()}"
        }
        return resp.body()
    }

    private fun sha256Hex(text: String): String =
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.toByteArray()))

    private fun Property<String>.orBlank(): String? = orNull?.takeIf(String::isNotBlank)

    private fun Properties.req(key: String): String =
        getProperty(key)?.trim()?.takeIf { it.isNotEmpty() }
            ?: throw IllegalArgumentException("Missing property '$key' in clang-source.properties")
}
