package org.logdroid.app

internal data class LogStyle(val name: String, val start: Int, val end: Int, val attributes: String)

internal data class RenderedLog(
    val text: String,
    val styles: List<LogStyle> = emptyList(),
    private val sourceOffsets: IntArray? = null
) {
    fun map(range: IntRange): IntRange? {
        val offsets = sourceOffsets ?: return range
        val start = offsets.getOrNull(range.first) ?: return null
        val end = offsets.getOrNull(range.last + 1) ?: return null
        return (start until end).takeUnless { it.isEmpty() }
    }
}

private val tagPattern = Regex("""<(/?)(b|strong|i|em|br|sub|sup|del|ins|mark|font|big|small|extrabig|extrasmall)(?=[\s/>])([^<>]{0,192})>""",
    RegexOption.IGNORE_CASE)
private val fontAttribute = Regex("""(?:^|\s)(color|face)\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s]+))""",
    RegexOption.IGNORE_CASE)
private data class MarkupToken(val range: IntRange, val name: String, val attributes: String, val opening: Boolean)

internal fun LogStyle.fontAttribute(name: String): String? =
    fontAttribute.findAll(attributes).firstOrNull { it.groupValues[1].equals(name, true) }
        ?.groupValues?.drop(2)?.firstOrNull { it.isNotEmpty() }

internal fun renderLogMarkup(source: String): RenderedLog {
    if ('<' !in source) return RenderedLog(source)
    val tokens = mutableListOf<MarkupToken>()
    val open = ArrayDeque<MarkupToken>()
    for (match in tagPattern.findAll(source)) {
        val name = match.groupValues[2].lowercase()
        val opening = match.groupValues[1].isEmpty()
        val attributes = match.groupValues[3].trim()
        val token = MarkupToken(match.range, name, attributes, opening)
        when {
            name == "br" && opening && attributes in setOf("", "/") -> tokens.add(token)
            name == "br" || attributes.isNotEmpty() && (!opening || name != "font") -> Unit
            opening -> open.addLast(token)
            open.lastOrNull()?.name == name -> {
                tokens.add(open.removeLast())
                tokens.add(token)
            }
            else -> open.clear()
        }
    }
    if (tokens.isEmpty()) return RenderedLog(source)
    val text = StringBuilder(source.length)
    val offsets = IntArray(source.length + 1)
    val styled = mutableListOf<LogStyle>()
    val spans = ArrayDeque<Pair<MarkupToken, Int>>()
    var cursor = 0
    for (token in tokens.sortedBy { it.range.first }) {
        while (cursor < token.range.first) {
            offsets[cursor] = text.length
            text.append(source[cursor++])
        }
        for (index in token.range) offsets[index] = text.length
        cursor = token.range.last + 1
        when {
            token.name == "br" -> text.append('\n')
            token.opening -> spans.addLast(token to text.length)
            else -> {
                val (opening, start) = spans.removeLast()
                if (start < text.length) styled.add(LogStyle(opening.name, start, text.length, opening.attributes))
            }
        }
    }
    while (cursor < source.length) {
        offsets[cursor] = text.length
        text.append(source[cursor++])
    }
    offsets[cursor] = text.length
    // Outer spans must be applied before the nested spans that override them.
    return RenderedLog(text.toString(), styled.asReversed(), offsets)
}
