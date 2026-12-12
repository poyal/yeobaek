package com.poyal.yeobaek.data

import java.text.Normalizer

internal data class ComicSeries(val parentKey: String, val title: String)
internal data class RecentBookItem(val books: List<Book>, val series: ComicSeries? = null) {
    val book get() = books.first()
    val count get() = books.size
}

/** Input is already in most-recent-first order and filtered by filename and reading status. */
internal fun recentBookItems(books: List<Book>, series: Map<String, ComicSeries>): List<RecentBookItem> =
    books.groupBy { series[it.id]?.let { s -> "folder:${s.parentKey}" } ?: "book:${it.id}" }.values.map { matches ->
        RecentBookItem(matches, series[matches.first().id])
    }

private val spaces = Regex("""\s+""")
private val catalogNumber = Regex("""^\d+\s+""")
private val episode = Regex(
    """(?:제\s*|(?:vol(?:ume)?|ch(?:apter)?)\.?\s*)?\d+(?:\s*[.\-~]\s*\d+)*\s*(?:권|화|회)?(?:\s*\([^()]*완\))?$""",
    RegexOption.IGNORE_CASE,
)
private val extra = Regex("""(?:번외편?|특별편|단편|외전|보너스)(?:\s*[-:].*|\s*\d+\s*화)?$""")

/** Inspect the whole parent listing, including unread volumes and unpacked copies of archives. */
internal fun comicSeriesTitle(parent: String, entries: List<DocumentEntry>): String? {
    fun normalize(name: String) = Normalizer.normalize(name, Normalizer.Form.NFKC).trim().replace(spaces, " ")
    val names = mutableSetOf<String>()
    var volumeCount = 0
    for (entry in entries) {
        val name = when {
            entry.directory -> entry.name
            entry.archive -> entry.name.substringBeforeLast('.', entry.name)
            entry.supported -> return null
            else -> continue
        }
        volumeCount++
        names += normalize(name)
    }
    if (volumeCount < 2) return null
    val folder = normalize(parent)
    if (names.size == 1) {
        val title = names.single().replaceFirst(catalogNumber, "")
        return if (folder.isNotEmpty() && indexedEpisode(title, folder)) parent else names.single()
    }
    // Strip a download index only when it varies. A shared leading number can be part of the title.
    val indices = names.map { catalogNumber.find(it)?.value }
    val indexed = indices.none { it == null } && indices.distinct().size > 1
    val titles = if (indexed) names.map { it.replaceFirst(catalogNumber, "") } else names
    // Long downloaded names may lose the trailing episode; the distinct indices still identify the volumes.
    val first = titles.first()
    if (indexed && titles.all { it.equals(first, ignoreCase = true) }) {
        return if (folder.startsWith(first, ignoreCase = true)) parent else first
    }
    if (indexed && folder.isNotEmpty() && titles.all { indexedEpisode(it, folder) }) return parent
    var common: String? = null
    for (title in titles) {
        val suffix = extra.find(title) ?: episode.find(title) ?: return null
        val stem = title.substring(0, suffix.range.first).trimEnd(' ', '-', '_', '.')
        if (common != null && !common.equals(stem, ignoreCase = true)) return null
        common = stem
    }
    return common?.ifBlank { parent }
}

private fun indexedEpisode(title: String, folder: String): Boolean {
    if (!title.startsWith(folder, ignoreCase = true)) return false
    val detail = title.substring(folder.length).trim()
    if (detail.endsWith("전편") || detail.endsWith("후편") || extra.containsMatchIn(detail)) return true
    val number = episode.find(detail) ?: return false
    val subtitle = detail.substring(0, number.range.first).trim().replace(" ", "")
    if (subtitle.isEmpty()) return true
    // Some catalogs repeat the title (or its parenthesized alias) before the episode number.
    val name = folder.replace(" ", "")
    return name.contains(subtitle, ignoreCase = true) || subtitle.contains(name, ignoreCase = true) ||
        (name.length >= 4 && name.length == subtitle.length && name.indices.count { name[it] != subtitle[it] } == 1)
}
