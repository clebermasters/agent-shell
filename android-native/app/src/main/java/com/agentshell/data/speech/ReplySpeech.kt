package com.agentshell.data.speech

import com.agentshell.data.model.ChatBlockType
import com.agentshell.data.model.ChatMessage
import com.agentshell.data.model.ChatMessageType
import org.commonmark.node.*
import org.commonmark.parser.Parser

fun ChatMessage.replyText(): String = when {
    messageType != ChatMessageType.ASSISTANT -> ""
    blocks.isEmpty() -> content.orEmpty()
    else -> blocks.filter { it.type.equals(ChatBlockType.TEXT.name, ignoreCase = true) }.mapNotNull { it.text }.joinToString("\n\n")
}

private val markdown = Parser.builder().build()

internal fun speechText(source: String): String = buildString {
    fun visit(node: Node) {
        when (node) {
            is Text -> append(node.literal)
            is Code -> append(node.literal)
            is FencedCodeBlock -> append(node.literal).append('\n')
            is IndentedCodeBlock -> append(node.literal).append('\n')
            is HardLineBreak, is SoftLineBreak -> append('\n')
            is HtmlInline, is HtmlBlock, is Image -> Unit
            else -> {
                var child = node.firstChild
                while (child != null) {
                    visit(child)
                    child = child.next
                }
                if (node is Paragraph || node is Heading) append("\n\n")
            }
        }
    }
    visit(markdown.parse(source))
}.trim()

internal fun speechSegments(text: String, limit: Int): Sequence<String> = sequence {
    var start = 0
    while (start < text.length) {
        var end = minOf(start + limit, text.length)
        if (end < text.length) {
            val region = text.substring(start, end)
            val boundary = listOf("\n\n", ". ", "! ", "? ", "\n", " ").firstNotNullOfOrNull { delimiter ->
                region.lastIndexOf(delimiter).takeIf { it >= limit / 3 }?.plus(delimiter.length)
            }
            if (boundary != null) end = start + boundary
            if (text[end - 1].isHighSurrogate()) end--
        }
        val chunk = text.substring(start, end).trim()
        if (chunk.isNotEmpty()) yield(chunk)
        start = end
    }
}
