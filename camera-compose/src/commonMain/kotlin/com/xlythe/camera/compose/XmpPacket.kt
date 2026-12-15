package com.xlythe.camera.compose

/**
 * An XMP packet, parsed far enough to read, change and remove the properties of its
 * `rdf:Description`s and to write it back with everything else as it was: a small XML tree that
 * keeps each attribute's and text's escaping as read, so what isn't changed is written unchanged.
 *
 * Properties are found by namespace URI, whatever prefix the packet gives it. They're attributes
 * of an `rdf:Description` or elements inside one, as XMP allows either.
 */
internal class XmpPacket private constructor(
    /** The packet's nodes: the `x:xmpmeta` or `rdf:RDF` element, and what surrounds it. */
    private val nodes: MutableList<XmlNode>,
) {
    /** Every `rdf:Description`, with the namespaces declared down to it. */
    private fun descriptions(): List<Pair<XmlElement, Map<String, String>>> {
        val found = ArrayList<Pair<XmlElement, Map<String, String>>>()
        fun visit(element: XmlElement, scope: Map<String, String>) {
            val inner = scope + element.namespaces()
            if (element.matches(inner, NS_RDF, "Description")) {
                found += element to inner
            }
            element.children.filterIsInstance<XmlElement>().forEach { visit(it, inner) }
        }
        nodes.filterIsInstance<XmlElement>().forEach { visit(it, emptyMap()) }
        return found
    }

    /** The value of the simple property [name] in [namespace], or null. */
    fun get(namespace: String, name: String): String? {
        for ((description, scope) in descriptions()) {
            description.attributes.firstOrNull { (key, _) -> resolves(key, scope, namespace, name) }
                ?.let { return unescape(it.second) }
            description.children.filterIsInstance<XmlElement>()
                .firstOrNull { it.matches(scope + it.namespaces(), namespace, name) }
                ?.let { element -> element.text()?.let { return unescape(it) } }
        }
        return null
    }

    /**
     * The values of the property [name] in [namespace]: its value, or each item of the array it
     * holds; empty where it isn't set.
     */
    fun values(namespace: String, name: String): List<String> {
        get(namespace, name)?.let { return listOf(it) }
        for ((description, scope) in descriptions()) {
            val property = description.children.filterIsInstance<XmlElement>()
                .firstOrNull { it.matches(scope + it.namespaces(), namespace, name) } ?: continue
            val items = ArrayList<String>()
            fun collect(element: XmlElement, inner: Map<String, String>) {
                val here = inner + element.namespaces()
                if (element.matches(here, NS_RDF, "li")) {
                    element.text()?.let { items += unescape(it) }
                    return
                }
                element.children.filterIsInstance<XmlElement>().forEach { collect(it, here) }
            }
            collect(property, scope)
            return items
        }
        return emptyList()
    }

    /**
     * The value of every [name] in [namespace] anywhere in the packet, as an attribute or as an
     * element holding text, in order: the fields of structures inside arrays among them.
     */
    fun findAll(namespace: String, name: String): List<String> {
        val found = ArrayList<String>()
        fun visit(element: XmlElement, scope: Map<String, String>) {
            val inner = scope + element.namespaces()
            for ((key, value) in element.attributes) {
                if (resolves(key, inner, namespace, name)) found += unescape(value)
            }
            if (element.matches(inner, namespace, name)) element.text()?.let { found += unescape(it) }
            element.children.filterIsInstance<XmlElement>().forEach { visit(it, inner) }
        }
        nodes.filterIsInstance<XmlElement>().forEach { visit(it, emptyMap()) }
        return found
    }

    /** Whether any property in [namespace] is set. */
    fun hasAny(namespace: String): Boolean = descriptions().any { (description, scope) ->
        description.attributes.any { (key, _) -> namespaceOf(key, scope) == namespace } ||
            description.children.filterIsInstance<XmlElement>().any { namespaceOf(it.name, scope + it.namespaces()) == namespace }
    }

    /** Removes the property [name] in [namespace], or every property in it for a null [name]. */
    fun remove(namespace: String, name: String? = null) {
        for ((description, scope) in descriptions()) {
            description.attributes.removeAll { (key, _) ->
                !key.startsWith("xmlns") && namespaceOf(key, scope) == namespace && (name == null || localOf(key) == name)
            }
            description.children.removeAll {
                it is XmlElement && namespaceOf(it.name, scope + it.namespaces()) == namespace &&
                    (name == null || localOf(it.name) == name)
            }
        }
    }

    /** Sets the simple property [name] in [namespace] to [value], declaring [prefix] if it must. */
    fun set(namespace: String, prefix: String, name: String, value: String) {
        remove(namespace, name)
        val (description, scope) = firstDescription()
        val usable = prefixFor(description, scope, namespace, prefix)
        description.attributes += "$usable:$name" to escape(value)
    }

    /**
     * The items of the GContainer directory, in order: each one's attributes in the item
     * namespace, by name, such as `Semantic`, `Mime`, `Length` and `Padding`.
     */
    fun directory(): List<Map<String, String>> {
        for ((description, scope) in descriptions()) {
            val directory = description.children.filterIsInstance<XmlElement>()
                .firstOrNull { it.matches(scope + it.namespaces(), NS_CONTAINER, "Directory") } ?: continue
            val items = ArrayList<Map<String, String>>()
            fun collect(element: XmlElement, inner: Map<String, String>) {
                val here = inner + element.namespaces()
                if (element.matches(here, NS_CONTAINER, "Item")) {
                    val values = LinkedHashMap<String, String>()
                    for ((key, value) in element.attributes) {
                        if (namespaceOf(key, here) == NS_ITEM) values[localOf(key)] = unescape(value)
                    }
                    for (child in element.children.filterIsInstance<XmlElement>()) {
                        val childScope = here + child.namespaces()
                        if (namespaceOf(child.name, childScope) == NS_ITEM) {
                            child.text()?.let { values[localOf(child.name)] = unescape(it) }
                        }
                    }
                    items += values
                    return
                }
                element.children.filterIsInstance<XmlElement>().forEach { collect(it, here) }
            }
            collect(directory, scope + directory.namespaces())
            return items
        }
        return emptyList()
    }

    /** Replaces the GContainer directory with [items], each its item attributes by name, or removes it for none. */
    fun setDirectory(items: List<Map<String, String>>) {
        remove(NS_CONTAINER, "Directory")
        if (items.isEmpty()) return
        val (description, scope) = firstDescription()
        val container = prefixFor(description, scope, NS_CONTAINER, "Container")
        val item = prefixFor(description, scope, NS_ITEM, "Item")
        val rdf = prefixFor(description, scope, NS_RDF, "rdf")
        val sequence = XmlElement("$rdf:Seq", ArrayList(), ArrayList())
        for (values in items) {
            val entry = XmlElement("$container:Item", values.entries.mapTo(ArrayList()) { (key, value) -> "$item:$key" to escape(value) }, ArrayList())
            sequence.children += XmlElement("$rdf:li", arrayListOf("$rdf:parseType" to "Resource"), arrayListOf(entry))
        }
        description.children += XmlElement("$container:Directory", ArrayList(), arrayListOf(sequence))
    }

    /** A copy, to change without changing this. */
    fun copy(): XmpPacket = parse(toBytes()) ?: empty()

    /** The packet as bytes, wrapped in the processing instructions XMP asks for. */
    fun toBytes(): ByteArray {
        val out = StringBuilder()
        if (nodes.none { it is XmlRaw && it.raw.startsWith("<?xpacket begin") }) {
            out.append("<?xpacket begin=\"\uFEFF\" id=\"W5M0MpCehiHzreSzNTczkc9d\"?>")
        }
        nodes.forEach { it.writeTo(out) }
        if (nodes.none { it is XmlRaw && it.raw.startsWith("<?xpacket end") }) {
            out.append("<?xpacket end=\"w\"?>")
        }
        return out.toString().encodeToByteArray()
    }

    /** The first `rdf:Description`, made if the packet has none. */
    private fun firstDescription(): Pair<XmlElement, Map<String, String>> {
        descriptions().firstOrNull()?.let { return it }
        val root = nodes.filterIsInstance<XmlElement>().firstOrNull()
        val rdfRoot = root?.let { findRdf(it, emptyMap()) }
        if (rdfRoot != null) {
            val rdf = rdfRoot.first.name.substringBefore(':', "")
            val qualified = if (rdf.isEmpty()) "" else "$rdf:"
            rdfRoot.first.children += XmlElement("${qualified}Description", arrayListOf("${qualified}about" to ""), ArrayList())
        } else {
            val description = XmlElement("rdf:Description", arrayListOf("rdf:about" to ""), ArrayList())
            val rdf = XmlElement("rdf:RDF", arrayListOf("xmlns:rdf" to NS_RDF), arrayListOf(description))
            val meta = XmlElement("x:xmpmeta", arrayListOf("xmlns:x" to "adobe:ns:meta/"), arrayListOf(rdf))
            nodes.removeAll { it is XmlElement }
            nodes.add(nodes.indexOfFirst { it is XmlRaw && it.raw.startsWith("<?xpacket end") }.takeIf { it >= 0 } ?: nodes.size, meta)
        }
        return descriptions().first()
    }

    /** The `rdf:RDF` element under [element], with its scope. */
    private fun findRdf(element: XmlElement, scope: Map<String, String>): Pair<XmlElement, Map<String, String>>? {
        val inner = scope + element.namespaces()
        if (element.matches(inner, NS_RDF, "RDF")) return element to inner
        for (child in element.children.filterIsInstance<XmlElement>()) {
            findRdf(child, inner)?.let { return it }
        }
        return null
    }

    /** A prefix bound to [namespace] at [description], binding [preferred] there if none is. */
    private fun prefixFor(description: XmlElement, scope: Map<String, String>, namespace: String, preferred: String): String {
        scope.entries.firstOrNull { it.value == namespace }?.let { return it.key }
        var prefix = preferred
        var n = 1
        while (scope.containsKey(prefix)) prefix = "$preferred${n++}"
        description.attributes += "xmlns:$prefix" to namespace
        return prefix
    }

    companion object {
        /** RDF's namespace. */
        const val NS_RDF = "http://www.w3.org/1999/02/22-rdf-syntax-ns#"

        /** Google's container namespace, whose directory lists what follows the primary picture. */
        const val NS_CONTAINER = "http://ns.google.com/photos/1.0/container/"

        /** The namespace of a container directory's items. */
        const val NS_ITEM = "http://ns.google.com/photos/1.0/container/item/"

        /**
         * Google's camera namespace, which marks a motion photo, and before that a micro video,
         * under the prefix `GCamera`.
         */
        const val NS_CAMERA = "http://ns.google.com/photos/1.0/camera/"

        /** Adobe's gain map namespace, which Ultra HDR uses. */
        const val NS_HDR_GAIN_MAP = "http://ns.adobe.com/hdr-gain-map/1.0/"

        /** Apple's gain map namespace. */
        const val NS_APPLE_GAIN_MAP = "http://ns.apple.com/HDRGainMap/1.0/"

        /** Google's photo sphere namespace, which says where the picture sits on a sphere. */
        const val NS_GPANO = "http://ns.google.com/photos/1.0/panorama/"

        /** XMP's TIFF namespace, which can repeat the EXIF's orientation and size. */
        const val NS_TIFF = "http://ns.adobe.com/tiff/1.0/"

        /** XMP's EXIF namespace, which can repeat the EXIF's pixel dimensions. */
        const val NS_EXIF = "http://ns.adobe.com/exif/1.0/"

        /** The namespace that points to extended XMP, in segments after the packet. */
        const val NS_XMP_NOTE = "http://ns.adobe.com/xmp/note/"

        /** Google's depth map namespace, whose map is in extended XMP. */
        const val NS_GDEPTH = "http://ns.google.com/photos/1.0/depthmap/"

        /** Google's namespace for a second picture in extended XMP, as portraits keep the original. */
        const val NS_GIMAGE = "http://ns.google.com/photos/1.0/image/"

        /** Reads a packet, or null where it isn't XML this can read. */
        fun parse(bytes: ByteArray): XmpPacket? = runCatching {
            var text = bytes.decodeToString()
            // Some writers end the packet with a NUL, inside the segment's length.
            text = text.trimEnd('\u0000')
            XmpPacket(XmlParser(text).parse()).takeIf { packet -> packet.nodes.any { it is XmlElement } }
        }.getOrNull()

        /** An empty packet, to set properties in. */
        fun empty(): XmpPacket = XmpPacket(ArrayList())

        /** [value] escaped for an attribute. */
        fun escape(value: String): String = buildString {
            for (c in value) {
                when (c) {
                    '&' -> append("&amp;")
                    '<' -> append("&lt;")
                    '>' -> append("&gt;")
                    '"' -> append("&quot;")
                    else -> append(c)
                }
            }
        }

        /** [value] with XML's entities and character references read. */
        fun unescape(value: String): String {
            if ('&' !in value) return value
            val out = StringBuilder()
            var i = 0
            while (i < value.length) {
                val c = value[i]
                val end = if (c == '&') value.indexOf(';', i) else -1
                if (end < 0) {
                    out.append(c)
                    i++
                    continue
                }
                val entity = value.substring(i + 1, end)
                val decoded = when {
                    entity == "amp" -> "&"
                    entity == "lt" -> "<"
                    entity == "gt" -> ">"
                    entity == "quot" -> "\""
                    entity == "apos" -> "'"
                    entity.startsWith("#x") -> entity.substring(2).toIntOrNull(16)?.let { codePoint(it) }
                    entity.startsWith("#") -> entity.substring(1).toIntOrNull()?.let { codePoint(it) }
                    else -> null
                }
                if (decoded == null) {
                    out.append(c)
                    i++
                } else {
                    out.append(decoded)
                    i = end + 1
                }
            }
            return out.toString()
        }

        /** The text of a Unicode code point. */
        private fun codePoint(value: Int): String = if (value < 0x10000) {
            value.toChar().toString()
        } else {
            val v = value - 0x10000
            charArrayOf((0xD800 + (v shr 10)).toChar(), (0xDC00 + (v and 0x3FF)).toChar()).concatToString()
        }

        /** The namespace a qualified [name] is in, by the declarations in [scope]. */
        private fun namespaceOf(name: String, scope: Map<String, String>): String? {
            val colon = name.indexOf(':')
            return if (colon < 0) scope[""] else scope[name.substring(0, colon)]
        }

        /** A qualified name's local part. */
        private fun localOf(name: String): String = name.substringAfter(':')

        /** Whether the qualified [key] names [name] in [namespace]. */
        private fun resolves(key: String, scope: Map<String, String>, namespace: String, name: String): Boolean =
            !key.startsWith("xmlns") && localOf(key) == name && namespaceOf(key, scope) == namespace

        /** Whether [this] is [name] in [namespace]. */
        private fun XmlElement.matches(scope: Map<String, String>, namespace: String, name: String): Boolean =
            localOf(this.name) == name && namespaceOf(this.name, scope) == namespace
    }
}

/** A node of the XML tree [XmpPacket] keeps. */
internal sealed interface XmlNode {
    /** Writes the node as XML. */
    fun writeTo(out: StringBuilder)
}

/** Text, a comment, a processing instruction or anything else, kept exactly as read. */
internal class XmlRaw(
    /** The node's XML, as read. */
    val raw: String,
) : XmlNode {
    override fun writeTo(out: StringBuilder) {
        out.append(raw)
    }
}

/** An element: its qualified name, its attributes as read, and its children. */
internal class XmlElement(
    /** The qualified name. */
    val name: String,
    /** The attributes, each its qualified name and its value, escaped as in the XML. */
    val attributes: MutableList<Pair<String, String>>,
    /** What's inside. */
    val children: MutableList<XmlNode>,
) : XmlNode {
    /** The namespaces this element declares, by prefix; the default one under "". */
    fun namespaces(): Map<String, String> = attributes.mapNotNull { (key, value) ->
        when {
            key == "xmlns" -> "" to XmpPacket.unescape(value)
            key.startsWith("xmlns:") -> key.substring(6) to XmpPacket.unescape(value)
            else -> null
        }
    }.toMap()

    /** The element's text, if it holds only text, escaped as read. */
    fun text(): String? = when {
        children.isEmpty() -> ""
        children.all { it is XmlRaw && !it.raw.startsWith("<") } -> children.joinToString("") { (it as XmlRaw).raw }
        else -> null
    }

    override fun writeTo(out: StringBuilder) {
        out.append('<').append(name)
        for ((key, value) in attributes) out.append(' ').append(key).append("=\"").append(value.replace("\"", "&quot;")).append('"')
        if (children.isEmpty()) {
            out.append("/>")
            return
        }
        out.append('>')
        children.forEach { it.writeTo(out) }
        out.append("</").append(name).append('>')
    }
}

/** Reads XML into [XmlNode]s, for [XmpPacket]: enough of XML for metadata, not a validating parser. */
private class XmlParser(
    /** The XML. */
    private val text: String,
) {
    /** How far the parser has read. */
    private var at = 0

    /** The top-level nodes. */
    fun parse(): MutableList<XmlNode> = parseNodes(null)

    /** Nodes up to the end tag of [parent], or to the end for null. */
    private fun parseNodes(parent: String?): MutableList<XmlNode> {
        val nodes = ArrayList<XmlNode>()
        while (at < text.length) {
            if (text[at] != '<') {
                val end = text.indexOf('<', at).let { if (it < 0) text.length else it }
                nodes += XmlRaw(text.substring(at, end))
                at = end
                continue
            }
            when {
                text.startsWith("</", at) -> {
                    val end = text.indexOf('>', at)
                    require(end > 0) { "An unclosed end tag" }
                    val name = text.substring(at + 2, end).trim()
                    require(name == parent) { "</$name> closes <$parent>" }
                    at = end + 1
                    return nodes
                }
                text.startsWith("<!--", at) -> nodes += XmlRaw(through("-->"))
                text.startsWith("<![CDATA[", at) -> nodes += XmlRaw(through("]]>"))
                text.startsWith("<?", at) -> nodes += XmlRaw(through("?>"))
                text.startsWith("<!", at) -> nodes += XmlRaw(through(">"))
                else -> nodes += parseElement()
            }
        }
        require(parent == null) { "<$parent> isn't closed" }
        return nodes
    }

    /** The text from here through [end]. */
    private fun through(end: String): String {
        val stop = text.indexOf(end, at)
        require(stop >= 0) { "Unterminated $end" }
        val raw = text.substring(at, stop + end.length)
        at = stop + end.length
        return raw
    }

    /** An element and what it holds. */
    private fun parseElement(): XmlElement {
        at++
        val name = readName()
        val attributes = ArrayList<Pair<String, String>>()
        while (true) {
            skipSpace()
            require(at < text.length) { "<$name> isn't finished" }
            when {
                text.startsWith("/>", at) -> {
                    at += 2
                    return XmlElement(name, attributes, ArrayList())
                }
                text[at] == '>' -> {
                    at++
                    return XmlElement(name, attributes, parseNodes(name))
                }
                else -> {
                    val key = readName()
                    skipSpace()
                    require(at < text.length && text[at] == '=') { "$key has no value" }
                    at++
                    skipSpace()
                    val quote = text[at]
                    require(quote == '"' || quote == '\'') { "$key's value isn't quoted" }
                    val end = text.indexOf(quote, at + 1)
                    require(end > 0) { "$key's value isn't closed" }
                    // Kept escaped as read; a single-quoted value's double quotes are escaped as it's written.
                    attributes += key to text.substring(at + 1, end)
                    at = end + 1
                }
            }
        }
    }

    /** A name, up to space, '=', '/' or '>'. */
    private fun readName(): String {
        val start = at
        while (at < text.length && !text[at].isWhitespace() && text[at] != '=' && text[at] != '/' && text[at] != '>') at++
        require(at > start) { "A name is missing" }
        return text.substring(start, at)
    }

    /** Skips white space. */
    private fun skipSpace() {
        while (at < text.length && text[at].isWhitespace()) at++
    }
}
