// SPDX-License-Identifier: Apache-2.0

package dev.gateguardian.clast

/**
 * Lightweight LLVM TableGen and {@code JSONNodeDumper.cpp} parser for Clang AST upstream sources ({@code DeclNodes.td},
 * {@code StmtNodes.td}, {@code TypeNodes.td}, {@code CommentNodes.td}, {@code Attr.td}).
 */
object ClangSourceParser {
    data class RawNodeDef(
        val tdName: String,
        val baseTdName: String?,
        val isAbstract: Boolean,
        val isIgnored: Boolean = false,
        val isAstNode: Boolean = true,
        val langOpts: List<String> = emptyList(),
    )

    data class ParsedAttrModel(
        val abstractClasses: List<RawNodeDef>,
        val concreteAttrs: List<RawNodeDef>,
    )

    data class VisitorInfo(
        val visitorName: String,
        val keys: MutableSet<String>,
    )

    private val visitorSigRegex = Regex("""void\s+JSONNodeDumper::([Vv]isit[A-Za-z0-9_]*)\s*\(([^)]*)\)\s*\{""")
    private val attrCallRegex =
        Regex("""(?:JOS\.attribute(?:Object|Array)?|attributeOnlyIfTrue)\s*\(\s*"([A-Za-z0-9_-]+)"\s*,""")
    private val containerAttrCallRegex = Regex("""JOS\.attribute(?:Object|Array)\s*\(\s*"([A-Za-z0-9_-]+)"\s*,""")
    private val locationWriteCallRegex = Regex("""\b(?:write(?:Bare)?Source(?:Location|Range)|Visit)\s*\(""")
    private val coreOrDirectLocationKeys = setOf("loc", "range", "begin", "end", "spellingLoc", "expansionLoc")
    private val paramQualifierTokens = setOf("const", "volatile", "struct", "class", "enum")

    fun parseHierarchyNodes(tdSource: String, kindClass: String, abstractArgIndex: Int): List<RawNodeDef> {
        val tokens = tokenize(tdSource)
        var i = 0
        val out = ArrayList<RawNodeDef>()

        while (i < tokens.size) {
            val tok = tokens[i]
            if (tok.kind == TokKind.IDENT && tok.text == "def") {
                i++
                val name = tokens.getOrNull(i)?.takeIf { it.kind == TokKind.IDENT }?.text
                if (name == null) {
                    i = skipStmt(tokens, i)
                    continue
                }
                i++
                if (tokens.getOrNull(i)?.text == ":") {
                    i++
                    val bases = parseBaseList(tokens, i)
                    i = bases.nextIndex
                    bases.bases
                        .firstOrNull { it.name == kindClass }
                        ?.let { base ->
                            val absArg = base.args.getOrNull(abstractArgIndex)
                            out.add(
                                RawNodeDef(
                                    tdName = name,
                                    baseTdName = base.args.getOrNull(0)?.takeUnless { it == "?" },
                                    isAbstract = absArg == "1" || absArg == "true",
                                )
                            )
                        }
                }
                i = skipStmt(tokens, i)
            } else {
                i++
            }
        }
        return out
    }

    fun parseAttrDefinitions(attrTdSource: String): ParsedAttrModel {
        val tokens = tokenize(attrTdSource)
        val classes = LinkedHashMap<String, AttrClassInfo>()
        val defs = ArrayList<AttrDefInfo>()
        var i = 0

        while (i < tokens.size) {
            val tok = tokens[i]
            if (tok.kind == TokKind.IDENT && (tok.text == "class" || tok.text == "def")) {
                val isClass = tok.text == "class"
                i++
                val name = tokens.getOrNull(i)?.takeIf { it.kind == TokKind.IDENT }?.text
                if (name == null) {
                    i = skipStmt(tokens, i)
                    continue
                }
                i++
                if (isClass && tokens.getOrNull(i)?.text == "<") {
                    i = skipBalanced(tokens, i, "<", ">")
                }
                val baseNames = ArrayList<String>()
                if (tokens.getOrNull(i)?.text == ":") {
                    i++
                    val bases = parseBaseList(tokens, i)
                    i = bases.nextIndex
                    bases.bases.mapTo(baseNames) { it.name }
                }
                var bodyLets = AttrLetProps()
                when (tokens.getOrNull(i)?.text) {
                    "{" -> {
                        val bodyRes = parseAttrBodyLets(tokens, i)
                        i = bodyRes.nextIndex
                        bodyLets = bodyRes.lets
                    }
                    ";" -> {
                        i++
                    }
                    else -> {
                        i = skipStmt(tokens, i)
                    }
                }

                if (isClass) {
                    classes[name] = AttrClassInfo(name, baseNames, bodyLets)
                } else {
                    defs.add(AttrDefInfo(name, baseNames, bodyLets))
                }
            } else {
                i++
            }
        }

        val hierarchyMemo = HashMap<String, Boolean>(classes.size * 2)
        fun isAttrHierarchyClass(name: String, visiting: MutableSet<String> = HashSet()): Boolean {
            hierarchyMemo[name]?.let {
                return it
            }
            if (name == "Attr") {
                hierarchyMemo[name] = true
                return true
            }
            if (!visiting.add(name)) return false
            val cls = classes[name] ?: return false
            val res = cls.bases.any { isAttrHierarchyClass(it, visiting) }
            visiting.remove(name)
            hierarchyMemo[name] = res
            return res
        }

        val propsMemo = HashMap<String, AttrLetProps>(classes.size * 2)
        val resolvedClasses = LinkedHashMap<String, RawNodeDef>()
        fun resolveClassProps(name: String, visiting: MutableSet<String> = HashSet()): AttrLetProps {
            propsMemo[name]?.let {
                return it
            }
            val cls = classes[name] ?: return AttrLetProps()
            if (!visiting.add(name)) return AttrLetProps()
            var astNode: Boolean? = null
            var ignored: Boolean? = null
            val langs = LinkedHashSet<String>()
            for (b in cls.bases) {
                if (isAttrHierarchyClass(b)) {
                    val parentProps = resolveClassProps(b, visiting)
                    if (parentProps.astNode != null) astNode = parentProps.astNode
                    if (parentProps.ignored != null) ignored = parentProps.ignored
                    langs.addAll(parentProps.langOpts)
                }
            }
            visiting.remove(name)
            if (cls.lets.astNode != null) astNode = cls.lets.astNode
            if (cls.lets.ignored != null) ignored = cls.lets.ignored
            langs.addAll(cls.lets.langOpts)
            val resolved = AttrLetProps(astNode, ignored, langs.toList())
            propsMemo[name] = resolved
            return resolved
        }

        for ((name, cls) in classes) {
            if (!isAttrHierarchyClass(name)) continue
            val parent = cls.bases.firstOrNull { isAttrHierarchyClass(it) }
            val props = resolveClassProps(name)
            resolvedClasses[name] =
                RawNodeDef(
                    tdName = name,
                    baseTdName = parent,
                    isAbstract = true,
                    isIgnored = props.ignored == true,
                    isAstNode = props.astNode != false,
                    langOpts = props.langOpts,
                )
        }

        val resolvedDefs = ArrayList<RawNodeDef>()
        for ((name, bases, lets) in defs) {
            val attrBase = bases.firstOrNull { isAttrHierarchyClass(it) } ?: continue
            val baseProps = resolveClassProps(attrBase)
            val astNode = lets.astNode ?: baseProps.astNode ?: true
            val ignored = lets.ignored ?: baseProps.ignored ?: false
            val langs = (baseProps.langOpts + lets.langOpts).distinct()
            resolvedDefs.add(
                RawNodeDef(
                    tdName = name,
                    baseTdName = attrBase,
                    isAbstract = false,
                    isIgnored = ignored,
                    isAstNode = astNode,
                    langOpts = langs,
                )
            )
        }

        return ParsedAttrModel(resolvedClasses.values.toList(), resolvedDefs)
    }

    fun parseDumperVisitors(cppSource: String): Map<String, VisitorInfo> {
        val clean = stripCppComments(cppSource)
        val result = LinkedHashMap<String, VisitorInfo>()
        for (match in visitorSigRegex.findAll(clean)) {
            val methodName = match.groupValues[1]
            val params = match.groupValues[2]
            val visitorKey =
                if (methodName.equals("visit", ignoreCase = true)) {
                    val simpleType = extractFirstParamSimpleType(params) ?: continue
                    "Visit($simpleType)"
                } else {
                    methodName
                }
            val bodyStart = match.range.last + 1
            val body = extractBraceBody(clean, bodyStart)
            val entry = result.getOrPut(visitorKey) { VisitorInfo(visitorKey, LinkedHashSet()) }
            for (am in attrCallRegex.findAll(body)) {
                entry.keys.add(am.groupValues[1])
            }
        }
        return result
    }

    fun parseLocationContainerKeys(cppSource: String): List<String> {
        val clean = stripCppComments(cppSource)
        val keys = sortedSetOf<String>()
        val n = clean.length
        for (match in containerAttrCallRegex.findAll(clean)) {
            val key = match.groupValues[1]
            if (key in coreOrDirectLocationKeys) continue
            var i = match.range.last + 1
            var parenDepth = 1
            while (i < n && parenDepth > 0) {
                when (clean[i]) {
                    '(' -> parenDepth++
                    ')' -> parenDepth--
                    '{' -> {
                        val body = extractBraceBody(clean, i + 1)
                        if (locationWriteCallRegex.containsMatchIn(body)) {
                            keys.add(key)
                        }
                        break
                    }
                    '"',
                    '\'' -> {
                        i = skipQuoted(clean, i)
                        continue
                    }
                }
                i++
            }
        }
        return keys.toList()
    }

    private fun extractFirstParamSimpleType(params: String): String? {
        val firstParam = params.substringBefore(',').replace('*', ' ').replace('&', ' ').trim()
        if (firstParam.isEmpty()) return null
        val typeToken =
            firstParam.split(Regex("\\s+")).firstOrNull { it.isNotEmpty() && it !in paramQualifierTokens }
                ?: return null
        return typeToken.substringAfterLast("::").takeIf { it.isNotEmpty() }
    }

    private fun stripCppComments(src: String): String {
        val out = StringBuilder(src.length)
        var i = 0
        val n = src.length
        while (i < n) {
            val c = src[i]
            when {
                c == '"' || c == '\'' -> {
                    val next = skipQuoted(src, i)
                    out.append(src, i, next)
                    i = next
                }
                c == '/' && i + 1 < n && src[i + 1] == '/' -> {
                    i += 2
                    while (i < n && src[i] != '\n') i++
                    if (i < n && src[i] == '\n') {
                        out.append('\n')
                        i++
                    }
                }
                c == '/' && i + 1 < n && src[i + 1] == '*' -> {
                    i += 2
                    while (i + 1 < n && !(src[i] == '*' && src[i + 1] == '/')) {
                        out.append(if (src[i] == '\n') '\n' else ' ')
                        i++
                    }
                    if (i + 1 < n) {
                        i += 2
                    } else {
                        i = n
                    }
                    out.append(' ')
                }
                else -> {
                    out.append(c)
                    i++
                }
            }
        }
        return out.toString()
    }

    private fun skipQuoted(src: String, openIdx: Int): Int {
        val quote = src[openIdx]
        var i = openIdx + 1
        val n = src.length
        while (i < n) {
            val sc = src[i++]
            if (sc == '\\' && i < n) i++ else if (sc == quote) break
        }
        return i
    }

    private fun extractBraceBody(src: String, openBraceAfter: Int): String {
        var i = openBraceAfter
        var depth = 1
        val n = src.length
        while (i < n && depth > 0) {
            val c = src[i]
            when (c) {
                '"',
                '\'' -> i = skipQuoted(src, i)
                '{' -> {
                    depth++
                    i++
                }
                '}' -> {
                    depth--
                    i++
                }
                else -> i++
            }
        }
        val endIdx = (i - 1).coerceAtLeast(openBraceAfter)
        return src.substring(openBraceAfter, endIdx)
    }

    private data class AttrLetProps(
        val astNode: Boolean? = null,
        val ignored: Boolean? = null,
        val langOpts: List<String> = emptyList(),
    )

    private data class AttrClassInfo(val name: String, val bases: List<String>, val lets: AttrLetProps)

    private data class AttrDefInfo(val name: String, val bases: List<String>, val lets: AttrLetProps)

    private data class BodyParseResult(val lets: AttrLetProps, val nextIndex: Int)

    private fun parseAttrBodyLets(tokens: List<Tok>, startIdx: Int): BodyParseResult {
        var i = startIdx + 1
        var depth = 1
        var astNode: Boolean? = null
        var ignored: Boolean? = null
        val langOpts = ArrayList<String>()

        while (i < tokens.size && depth > 0) {
            val t = tokens[i]
            if (t.text == "{") {
                depth++
                i++
                continue
            }
            if (t.text == "}") {
                depth--
                i++
                continue
            }
            if (depth == 1 && t.kind == TokKind.IDENT && t.text == "let") {
                i++
                val key = tokens.getOrNull(i)?.text
                if (key != null && tokens.getOrNull(i + 1)?.text == "=") {
                    i += 2
                    when (key) {
                        "ASTNode" -> {
                            val v = tokens.getOrNull(i)?.text
                            if (v == "0" || v == "false") astNode = false
                            else if (v == "1" || v == "true") astNode = true
                        }
                        "Ignored" -> {
                            val v = tokens.getOrNull(i)?.text
                            if (v == "1" || v == "true") ignored = true
                            else if (v == "0" || v == "false") ignored = false
                        }
                        "LangOpts" -> {
                            if (tokens.getOrNull(i)?.text == "[") {
                                var j = i + 1
                                while (j < tokens.size && tokens[j].text != "]") {
                                    if (tokens[j].kind == TokKind.IDENT) {
                                        langOpts.add(tokens[j].text)
                                    }
                                    j++
                                }
                            }
                        }
                    }
                }
                while (i < tokens.size && depth > 0 && tokens[i].text != ";") {
                    if (tokens[i].text == "{") depth++ else if (tokens[i].text == "}") depth--
                    if (depth > 0) i++
                }
                if (i < tokens.size && tokens[i].text == ";") i++
            } else {
                i++
            }
        }
        return BodyParseResult(AttrLetProps(astNode, ignored, langOpts), i)
    }

    private data class BaseSpec(val name: String, val args: List<String>)

    private data class BaseListResult(val bases: List<BaseSpec>, val nextIndex: Int)

    private fun parseBaseList(tokens: List<Tok>, startIdx: Int): BaseListResult {
        var i = startIdx
        val bases = ArrayList<BaseSpec>()
        while (i < tokens.size) {
            val nameTok = tokens[i]
            if (nameTok.kind != TokKind.IDENT) break
            val baseName = nameTok.text
            i++
            val args = ArrayList<String>()
            if (tokens.getOrNull(i)?.text == "<") {
                i++
                var angleDepth = 1
                var otherDepth = 0
                val cur = StringBuilder()
                while (i < tokens.size && angleDepth > 0) {
                    val t = tokens[i]
                    when (t.text) {
                        "<" -> {
                            angleDepth++
                            cur.append(t.text)
                        }
                        ">" -> {
                            angleDepth--
                            if (angleDepth == 0) {
                                val argText = cur.toString().trim()
                                if (argText.isNotEmpty() || args.isNotEmpty()) args.add(argText)
                                i++
                                break
                            }
                            cur.append(t.text)
                        }
                        "(",
                        "[",
                        "{" -> {
                            otherDepth++
                            cur.append(t.text)
                        }
                        ")",
                        "]",
                        "}" -> {
                            if (otherDepth > 0) otherDepth--
                            cur.append(t.text)
                        }
                        "," -> {
                            if (angleDepth == 1 && otherDepth == 0) {
                                args.add(cur.toString().trim())
                                cur.clear()
                            } else {
                                cur.append(t.text)
                            }
                        }
                        else -> cur.append(t.text)
                    }
                    i++
                }
            }
            bases.add(BaseSpec(baseName, args))
            if (tokens.getOrNull(i)?.text == ",") {
                i++
            } else {
                break
            }
        }
        return BaseListResult(bases, i)
    }

    private fun skipStmt(tokens: List<Tok>, startIdx: Int): Int {
        var i = startIdx
        while (i < tokens.size) {
            val t = tokens[i].text
            if (t == ";") return i + 1
            if (t == "{") return skipBalanced(tokens, i, "{", "}")
            i++
        }
        return i
    }

    private fun skipBalanced(tokens: List<Tok>, startIdx: Int, open: String, close: String): Int {
        var i = startIdx + 1
        var depth = 1
        while (i < tokens.size && depth > 0) {
            val t = tokens[i].text
            if (t == open) depth++ else if (t == close) depth--
            i++
        }
        return i
    }

    private enum class TokKind {
        IDENT,
        STRING,
        CODE,
        NUMBER,
        SYM,
    }

    private data class Tok(val kind: TokKind, val text: String)

    private fun tokenize(src: String): List<Tok> {
        val out = ArrayList<Tok>(src.length / 8)
        var i = 0
        val n = src.length
        while (i < n) {
            val c = src[i]
            when {
                c.isWhitespace() -> i++
                c == '/' && i + 1 < n && src[i + 1] == '/' -> {
                    i += 2
                    while (i < n && src[i] != '\n') i++
                }
                c == '/' && i + 1 < n && src[i + 1] == '*' -> {
                    i += 2
                    while (i + 1 < n && !(src[i] == '*' && src[i + 1] == '/')) i++
                    i = minOf(i + 2, n)
                }
                c == '[' && i + 1 < n && src[i + 1] == '{' -> {
                    val start = i
                    i += 2
                    while (i + 1 < n && !(src[i] == '}' && src[i + 1] == ']')) i++
                    i = minOf(i + 2, n)
                    out.add(Tok(TokKind.CODE, src.substring(start, i)))
                }
                c == '"' -> {
                    val start = i
                    i = skipQuoted(src, i)
                    out.add(Tok(TokKind.STRING, src.substring(start, i)))
                }
                c.isLetter() || c == '_' -> {
                    val start = i++
                    while (i < n && (src[i].isLetterOrDigit() || src[i] == '_')) i++
                    out.add(Tok(TokKind.IDENT, src.substring(start, i)))
                }
                c.isDigit() || (c == '-' && i + 1 < n && src[i + 1].isDigit()) -> {
                    val start = i++
                    while (i < n && (src[i].isDigit() || src[i] == '.')) i++
                    out.add(Tok(TokKind.NUMBER, src.substring(start, i)))
                }
                else -> {
                    out.add(Tok(TokKind.SYM, c.toString()))
                    i++
                }
            }
        }
        return out
    }
}
