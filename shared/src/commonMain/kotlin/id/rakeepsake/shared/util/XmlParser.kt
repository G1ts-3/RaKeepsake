package id.rakeepsake.shared.util

/** Node DOM ringan murni Kotlin untuk RSS XML dan manifest MPEG-DASH `.mpd`. */
class XmlNode(
    val tagName: String,
    val attributes: Map<String, String> = emptyMap(),
    val children: MutableList<XmlNode> = mutableListOf(),
    val textParts: StringBuilder = StringBuilder(),
) {
    val localName: String get() = tagName.substringAfterLast(':')

    val textContent: String
        get() = buildString {
            append(textParts)
            for (c in children) append(c.textContent)
        }

    fun attr(name: String): String =
        attributes[name] ?: attributes.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value.orEmpty()

    fun firstDirectChild(name: String): XmlNode? =
        children.firstOrNull { it.localName.equals(name, ignoreCase = true) || it.tagName.equals(name, ignoreCase = true) }

    fun directChildren(name: String): List<XmlNode> =
        children.filter { it.localName.equals(name, ignoreCase = true) || it.tagName.equals(name, ignoreCase = true) }

    fun directChildText(name: String): String? =
        firstDirectChild(name)?.textContent?.trim()?.takeIf { it.isNotBlank() }

    fun descendants(name: String): List<XmlNode> {
        val out = mutableListOf<XmlNode>()
        fun walk(n: XmlNode) {
            for (c in n.children) {
                if (c.localName.equals(name, ignoreCase = true) || c.tagName.equals(name, ignoreCase = true)) {
                    out.add(c)
                }
                walk(c)
            }
        }
        walk(this)
        return out
    }
}

object XmlParser {
    fun parse(rawXml: String): XmlNode? {
        val src = rawXml.trimStart('\uFEFF').trim()
        if (src.isEmpty() || !src.contains('<')) return null
        val root = XmlNode("__root__")
        val stack = ArrayList<XmlNode>().apply { add(root) }
        var i = 0
        val len = src.length

        while (i < len) {
            val lt = src.indexOf('<', i)
            if (lt < 0) {
                val tail = src.substring(i)
                if (tail.isNotEmpty()) stack.last().textParts.append(decodeXmlEntities(tail))
                break
            }
            if (lt > i) {
                stack.last().textParts.append(decodeXmlEntities(src.substring(i, lt)))
            }
            if (lt + 1 >= len) break

            when {
                src.startsWith("<!--", lt) -> {
                    val end = src.indexOf("-->", lt + 4)
                    i = if (end < 0) len else end + 3
                }
                src.startsWith("<![CDATA[", lt) -> {
                    val end = src.indexOf("]]>", lt + 9)
                    if (end < 0) {
                        stack.last().textParts.append(src.substring(lt + 9))
                        i = len
                    } else {
                        stack.last().textParts.append(src.substring(lt + 9, end))
                        i = end + 3
                    }
                }
                src.startsWith("<?", lt) -> {
                    val end = src.indexOf("?>", lt + 2)
                    i = if (end < 0) len else end + 2
                }
                src.startsWith("<!", lt) -> {
                    val end = src.indexOf('>', lt + 2)
                    i = if (end < 0) len else end + 1
                }
                src[lt + 1] == '/' -> {
                    val gt = src.indexOf('>', lt + 2)
                    val endName = if (gt < 0) src.substring(lt + 2).trim() else src.substring(lt + 2, gt).trim()
                    for (idx in stack.lastIndex downTo 1) {
                        val node = stack[idx]
                        if (node.tagName.equals(endName, ignoreCase = true) ||
                            node.localName.equals(endName.substringAfterLast(':'), ignoreCase = true)
                        ) {
                            while (stack.lastIndex >= idx) stack.removeAt(stack.lastIndex)
                            break
                        }
                    }
                    i = if (gt < 0) len else gt + 1
                }
                else -> {
                    val tagEnd = findTagClose(src, lt + 1)
                    if (tagEnd < 0) break
                    val rawTag = src.substring(lt + 1, tagEnd).trim()
                    val selfClosing = rawTag.endsWith("/")
                    val content = if (selfClosing) rawTag.dropLast(1).trim() else rawTag
                    val (name, attrs) = parseTagHeader(content)
                    if (name.isNotBlank()) {
                        val node = XmlNode(name, attrs)
                        stack.last().children.add(node)
                        if (!selfClosing) stack.add(node)
                    }
                    i = tagEnd + 1
                }
            }
        }
        return root.children.firstOrNull()
    }

    private fun findTagClose(s: String, start: Int): Int {
        var idx = start
        var quote: Char? = null
        while (idx < s.length) {
            val ch = s[idx]
            if (quote != null) {
                if (ch == quote) quote = null
            } else {
                when (ch) {
                    '"', '\'' -> quote = ch
                    '>' -> return idx
                }
            }
            idx++
        }
        return -1
    }

    private fun parseTagHeader(header: String): Pair<String, Map<String, String>> {
        if (header.isBlank()) return "" to emptyMap()
        var idx = 0
        while (idx < header.length && !header[idx].isWhitespace()) idx++
        val tagName = header.substring(0, idx)
        if (idx >= header.length) return tagName to emptyMap()

        val attrs = LinkedHashMap<String, String>()
        while (idx < header.length) {
            while (idx < header.length && header[idx].isWhitespace()) idx++
            if (idx >= header.length) break
            val nameStart = idx
            while (idx < header.length && !header[idx].isWhitespace() && header[idx] != '=') idx++
            val attrName = header.substring(nameStart, idx).trim()
            while (idx < header.length && header[idx].isWhitespace()) idx++
            if (idx < header.length && header[idx] == '=') {
                idx++
                while (idx < header.length && header[idx].isWhitespace()) idx++
                if (idx < header.length) {
                    val q = header[idx]
                    val value = if (q == '"' || q == '\'') {
                        idx++
                        val valStart = idx
                        val close = header.indexOf(q, idx)
                        if (close >= 0) {
                            idx = close + 1
                            header.substring(valStart, close)
                        } else {
                            idx = header.length
                            header.substring(valStart)
                        }
                    } else {
                        val valStart = idx
                        while (idx < header.length && !header[idx].isWhitespace()) idx++
                        header.substring(valStart, idx)
                    }
                    if (attrName.isNotBlank()) attrs[attrName] = decodeXmlEntities(value)
                }
            }
        }
        return tagName to attrs
    }

    fun decodeXmlEntities(raw: String): String {
        if (!raw.contains('&')) return raw
        return ENTITY_REGEX.replace(raw) { m ->
            val token = m.groupValues[1]
            when {
                token == "amp" -> "&"
                token == "lt" -> "<"
                token == "gt" -> ">"
                token == "quot" -> "\""
                token == "apos" || token == "#39" || token == "#x27" -> "'"
                token == "#064" -> "@"
                token == "#x2022" -> "•"
                token.startsWith("#x", ignoreCase = true) -> {
                    token.drop(2).toIntOrNull(16)?.let { code -> Char(code).toString() } ?: m.value
                }
                token.startsWith("#") -> {
                    token.drop(1).toIntOrNull()?.let { code -> Char(code).toString() } ?: m.value
                }
                else -> m.value
            }
        }
    }

    private val ENTITY_REGEX = Regex("&([A-Za-z0-9#x]+);")
}
