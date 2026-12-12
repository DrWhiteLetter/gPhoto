package com.gphoto

import com.gphoto.core.LibraryPage
import com.gphoto.core.Photo
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale

internal enum class MediaFilter(val title: Int) {
    All(R.string.library_all), Photos(R.string.library_photos), Videos(R.string.library_videos),
    Screenshots(R.string.library_screenshots);

    fun matches(photo: Photo): Boolean = when (this) {
        All -> true
        Photos -> !photo.isVideo
        Videos -> photo.isVideo
        Screenshots -> photo.metadata.isScreenshot
    }
}

internal class LibraryQuery(
    val text: String,
    val media: MediaFilter,
    locale: Locale,
    private val zone: ZoneId = ZoneId.systemDefault(),
) {
    private val terms = text.trim().split(Regex("\\s+")).filter(String::isNotEmpty)
    private val localDate = DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withLocale(locale)
    private val monthAndYear = DateTimeFormatter.ofPattern("LLLL uuuu", locale)

    fun matches(photo: Photo): Boolean {
        if (!media.matches(photo)) return false
        if (terms.isEmpty()) return true
        val filename = photo.filename.orEmpty()
        if (terms.all { filename.contains(it, ignoreCase = true) }) return true
        val date = photo.metadata.capturedAt?.atZone(zone)?.toLocalDate() ?: return false
        val dateText = "$date ${localDate.format(date)} ${monthAndYear.format(date)}"
        return terms.all { filename.contains(it, ignoreCase = true) || dateText.contains(it, ignoreCase = true) }
    }
}

internal data class LibrarySearch(
    val query: LibraryQuery? = null,
    val results: LibraryPage = LibraryPage(nextCursor = null),
    val autoLoad: Boolean = true,
)
