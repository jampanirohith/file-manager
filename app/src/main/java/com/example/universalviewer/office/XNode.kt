package com.example.universalviewer.office

import com.example.universalviewer.xml.XmlPull

/**
 * A small element tree built on the project's own hardened pull parser (no DOCTYPE or external entities are ever resolved).
 * Names keep their prefix ("w:p"); [local] drops it so Office/ODF namespace prefixes can be ignored. Text nodes are
 * elements named "#text". Android-free so the renderers can be unit-tested on the JVM.
 */
class XNode(val name: String) {
    val local: String = name.substringAfter(':')
    var attrs: Array<String>? = null          // flat [name0, value0, name1, value1, ...]
    val children = ArrayList<XNode>(4)
    var text: String = ""

    /** Attribute by local name ("val" matches "w:val"). */
    fun a(local: String): String? {
        val at = attrs ?: return null
        var i = 0
        while (i < at.size) {
            val n = at[i]
            if (n == local || (n.length > local.length && n[n.length - local.length - 1] == ':' && n.endsWith(local))) return at[i + 1]
            i += 2
        }
        return null
    }

    /** Attribute by exact qualified name. */
    fun q(qualified: String): String? {
        val at = attrs ?: return null
        var i = 0
        while (i < at.size) { if (at[i] == qualified) return at[i + 1]; i += 2 }
        return null
    }

    fun child(local: String): XNode? { for (c in children) if (c.local == local) return c; return null }
    fun childs(local: String): List<XNode> = children.filter { it.local == local }
    fun elements(): List<XNode> = children.filter { it.name != "#text" }

    /** Concatenated text of this element and everything below it. */
    fun allText(): String {
        if (name == "#text") return text
        val sb = StringBuilder()
        fun walk(n: XNode) { if (n.name == "#text") sb.append(n.text) else for (c in n.children) walk(c) }
        walk(this)
        return sb.toString()
    }

    /** First descendant (depth-first) with this local name. */
    fun find(local: String): XNode? {
        for (c in children) {
            if (c.local == local) return c
            c.find(local)?.let { return it }
        }
        return null
    }

    fun findAll(local: String, out: MutableList<XNode> = ArrayList()): List<XNode> {
        for (c in children) { if (c.local == local) out.add(c); c.findAll(local, out) }
        return out
    }

    /** OOXML on/off value: present without a value = on; "0", "false", "off" = off. */
    fun on(): Boolean {
        val v = a("val") ?: return true
        return !(v == "0" || v.equals("false", true) || v.equals("off", true) || v.equals("none", true))
    }

    companion object {
        const val MAX_NODES = 4_000_000

        /** Parses [bytes]; throws if the part is implausibly large (guards memory on a phone). */
        fun parse(bytes: ByteArray): XNode {
            val p = XmlPull.fromBytes(bytes)
            return try { build(p) } finally { p.close() }
        }

        fun parse(text: String): XNode {
            val p = XmlPull.fromString(text)
            return try { build(p) } finally { p.close() }
        }

        private fun build(p: XmlPull): XNode {
            val root = XNode("#root")
            val stack = ArrayList<XNode>()
            stack.add(root)
            var count = 0
            while (true) {
                when (p.next()) {
                    XmlPull.Event.START -> {
                        if (++count > MAX_NODES) throw OfficeEngine.TooLarge("This document part is too large to display.")
                        val n = XNode(p.name)
                        if (p.attributeCount > 0) {
                            val arr = Array(p.attributeCount * 2) { "" }
                            for (i in 0 until p.attributeCount) { arr[i * 2] = p.attributeName(i); arr[i * 2 + 1] = p.attributeValue(i) }
                            n.attrs = arr
                        }
                        stack.last().children.add(n)
                        stack.add(n)
                    }
                    XmlPull.Event.END -> if (stack.size > 1) stack.removeAt(stack.size - 1)
                    XmlPull.Event.TEXT -> {
                        if (p.text.isNotEmpty() && stack.size > 1) {
                            if (++count > MAX_NODES) throw OfficeEngine.TooLarge("This document part is too large to display.")
                            val t = XNode("#text"); t.text = p.text
                            stack.last().children.add(t)
                        }
                    }
                    XmlPull.Event.EOF -> break
                }
            }
            return root.elements().firstOrNull() ?: root
        }
    }
}
