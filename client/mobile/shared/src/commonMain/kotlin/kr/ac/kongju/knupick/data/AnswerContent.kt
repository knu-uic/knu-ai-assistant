package kr.ac.kongju.knupick.data

data class AnswerPart(val text: String? = null, val assetId: String? = null, val caption: String = "")

/** Server-resolved images only: no external URLs, HTML, queries or traversal. */
fun answerParts(text: String): List<AnswerPart> {
    val pattern = Regex("!\\[([^\\]\\n]*)\\]\\(/api/notice-assets/([1-9][0-9]*)/content\\)")
    val parts = mutableListOf<AnswerPart>()
    var last = 0
    for (match in pattern.findAll(text)) {
        if (match.range.first > last) parts += AnswerPart(text = text.substring(last, match.range.first))
        parts += AnswerPart(assetId = match.groupValues[2], caption = match.groupValues[1])
        last = match.range.last + 1
    }
    if (last < text.length) parts += AnswerPart(text = text.substring(last))
    return parts
}
