package com.example.universalviewer.md

/** Parsed Markdown. Plain data only: nothing here knows about Android, HTML or the network. */
sealed interface Inline {
    data class Text(val text: String) : Inline
    data class Code(val text: String) : Inline
    data class Math(val tex: String) : Inline
    data class Emphasis(val children: List<Inline>) : Inline
    data class Strong(val children: List<Inline>) : Inline
    data class Strike(val children: List<Inline>) : Inline
    data class Link(val children: List<Inline>, val url: String) : Inline
    data class Image(val alt: String, val url: String) : Inline
    object LineBreak : Inline
}

enum class Align { NONE, LEFT, CENTER, RIGHT }

sealed interface Block {
    data class Heading(val level: Int, val content: List<Inline>) : Block
    data class Paragraph(val content: List<Inline>) : Block
    data class Code(val language: String, val text: String) : Block
    data class Quote(val blocks: List<Block>) : Block
    data class Item(val task: Boolean, val checked: Boolean, val blocks: List<Block>)
    data class ListBlock(val ordered: Boolean, val start: Int, val tight: Boolean, val items: List<Item>) : Block
    data class Table(val aligns: List<Align>, val header: List<List<Inline>>, val rows: List<List<List<Inline>>>) : Block
    data class Math(val tex: String) : Block
    data class FrontMatter(val text: String) : Block
    object Rule : Block
}

class MarkdownDocument(val blocks: List<Block>, val truncated: Boolean)
