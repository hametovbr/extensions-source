package eu.kanade.tachiyomi.extension.ru.multimanga

internal data class ChapterTitleParts(
    val base: String?,
    val number: Float?,
    val label: String?,
)

/**
 * Разбор названий записей DLE-сайта: «Серия - глава 4 (перевод)».
 * Общий набор фикстур и ожидаемых результатов описан в docs/extensions-alignment.md.
 */
internal object ChapterTitles {
    private val MARKER_RU = Regex(
        """(?:глава|часть|chapter|part|page|страница|stage)\s*(\d+(?:\.\d+)?)""",
        RegexOption.IGNORE_CASE,
    )
    private val MARKER_EN = Regex(
        """(\d+)(?:st|nd|rd|th)?\s*(?:page|part|chapter)""",
        RegexOption.IGNORE_CASE,
    )

    // Обратный порядок встречается только в переводе названия: «(… 1 глава)».
    private val MARKER_REVERSED = Regex(
        """(\d+(?:\.\d+)?)\s*(?:глава|часть)""",
        RegexOption.IGNORE_CASE,
    )
    private val PART = Regex(
        """(?:часть|part)\s*(\d+(?:\.\d+)?)""",
        RegexOption.IGNORE_CASE,
    )
    private val TRAILING_PARENTHESES = Regex("""\s*\([^)]*\)\s*$""")
    private val WHITESPACE = Regex("""\s+""")

    private val BASE_TRIM = charArrayOf(' ', '-', '–', '—', ':', '|')
    private val LABEL_TRIM = charArrayOf(' ', '-', '–', '—', ':', '|', '.', ',', ';')

    fun parse(title: String): ChapterTitleParts {
        val cleaned = title.trimTrailingParentheses()
        val marker = findMarker(cleaned) ?: return ChapterTitleParts(null, null, null)
        val number = marker.groupValues[1].toFloatOrNull() ?: return ChapterTitleParts(null, null, null)

        // База может быть пустой («- глава 2»): группировать нечего, но имя и номер
        // главы всё равно нужны одиночной записи.
        val base = cleaned.substring(0, marker.range.first).trim(*BASE_TRIM).ifEmpty { null }
        val label = cleaned.substring(marker.range.first).trim(*LABEL_TRIM).ifEmpty { null }
        return ChapterTitleParts(base, numberWithPart(cleaned, marker, number), label)
    }

    /**
     * Название записи, у которой маркер главы есть только в хвостовых скобках:
     * «Title (перевод — 1 глава)» → «Title». Без этого такая запись навсегда
     * остаётся с длинным названием и не попадает в группировку серии.
     */
    fun baseOutsideParentheses(title: String): String? {
        var trimmed = title.trim()
        while (true) {
            val parentheses = TRAILING_PARENTHESES.find(trimmed) ?: return null
            if (containsMarker(parentheses.value)) {
                return trimmed.substring(0, parentheses.range.first).trim(*BASE_TRIM).ifEmpty { null }
            }
            val next = trimmed.removeRange(parentheses.range).trim()
            if (next == trimmed) return null
            trimmed = next
        }
    }

    fun normalizeBase(value: String): String = value
        .trim()
        .lowercase()
        .replace(WHITESPACE, " ")
        .trim(' ', '.', ',', ':', ';', '-')

    private fun findMarker(title: String): MatchResult? {
        val russian = MARKER_RU.find(title)
        val english = MARKER_EN.find(title)
        return when {
            russian == null -> english
            english == null -> russian
            english.range.first < russian.range.first -> english
            else -> russian
        }
    }

    // «Глава 1 — часть 5»: без составного номера части одной главы получают
    // одинаковый номер, и порядок чтения в списке теряется. Дробную главу
    // не трогаем — у неё уже занят десятый разряд.
    private fun numberWithPart(title: String, marker: MatchResult, chapter: Float): Float {
        if (chapter % 1f != 0f) return chapter
        val word = marker.value.lowercase()
        if (!word.startsWith("глава") && !word.startsWith("chapter")) return chapter
        val part = PART.find(title, marker.range.last + 1)?.groupValues?.get(1)?.toFloatOrNull() ?: return chapter
        if (part <= 0f || part >= 100f) return chapter
        return chapter + part / 100f
    }

    private fun containsMarker(text: String): Boolean = MARKER_RU.containsMatchIn(text) || MARKER_EN.containsMatchIn(text) || MARKER_REVERSED.containsMatchIn(text)

    private fun String.trimTrailingParentheses(): String {
        var result = trim()
        while (true) {
            val next = result.replace(TRAILING_PARENTHESES, "").trim()
            if (next == result) return result
            result = next
        }
    }
}
