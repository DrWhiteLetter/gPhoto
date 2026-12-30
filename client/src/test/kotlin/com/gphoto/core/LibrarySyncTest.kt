package com.gphoto.core

import java.io.OutputStream
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class LibrarySyncTest {
    private fun photo(number: Int, revision: String = "1", cached: Boolean = false) = Photo(
        "p$number", null, "image/jpeg", metadata = PhotoMetadata(Instant.ofEpochSecond(number * 60L)),
        previewRevision = revision, awaitingCloud = cached,
    )

    /** Ranks run from the newest photo (highest number) to the oldest. */
    private class Library(var photos: List<Photo>, override val pageSize: Int = 10) : PhotoLibrary {
        val cursors = mutableListOf<Long>()
        override suspend fun page(cursor: Long, limit: Int): PhotoPage {
            cursors += cursor
            val page = photos.drop(cursor.toInt()).take(limit)
            return PhotoPage(page, (cursor + page.size).takeIf { page.isNotEmpty() })
        }
        override suspend fun preview(photo: Photo, size: PreviewSize): ByteArray? = null
        override suspend fun download(photo: Photo, destination: OutputStream) = Unit
    }

    private fun live(numbers: Iterable<Int>) = numbers.map { photo(it) }
    private fun saved(numbers: Iterable<Int>): LibraryPage {
        val photos = numbers.map { photo(it, cached = true) }
        return LibraryPage(photos, photos.size.toLong(), edgeConfirmed = false)
    }
    private fun LibraryPage.numbers() = photos.map { it.id.drop(1).toInt() }

    @Test
    fun `an unchanged window confirms photos in place without replacing the list`() {
        val known = saved(100 downTo 1)
        assertSame(known, known.reconcile(live(60 downTo 51)))
        assertEquals((60 downTo 51).toList(), known.photos.filterNot { it.awaitingCloud }.map { it.id.drop(1).toInt() })
    }

    @Test
    fun `additions deletions and edits between anchors are applied at their position`() {
        val known = saved((20 downTo 1).filterNot { it == 12 })
        val window = (15 downTo 8).filterNot { it == 10 }.map { photo(it, if (it == 9) "edited" else "1") }
        val merged = requireNotNull(known.reconcile(window))
        assertEquals((20 downTo 1).filterNot { it == 10 }, merged.numbers())
        assertEquals("edited", merged.photos.single { it.id == "p9" }.previewRevision)
        assertEquals(known.nextCursor, merged.nextCursor)
    }

    @Test
    fun `an unrelated or reordered window never removes known photos`() {
        val known = saved(20 downTo 1)
        assertNull(known.reconcile(live(listOf(90, 89))))
        assertSame(known, known.reconcile(live(listOf(5, 15))))
        // A photo moved by a date edit has another revision and is not an anchor.
        val moved = requireNotNull(known.reconcile(live(20 downTo 18) + photo(2, "moved") + live(17 downTo 15)))
        assertEquals(listOf(20, 19, 18, 2) + (17 downTo 3) + 1, moved.numbers())
    }

    @Test
    fun `the newest end is refreshed across several new pages and drops deleted photos`() = runBlocking {
        val library = Library(live((125 downTo 1).filterNot { it == 99 }))
        val merged = library.refreshNewest(saved(100 downTo 41))
        assertEquals((125 downTo 41).filterNot { it == 99 }, merged.numbers())
        assertEquals(listOf(0L, 10L, 20L), library.cursors)
        assertFalse(merged.edgeConfirmed)
        assertEquals(84L, merged.nextCursor)
    }

    @Test
    fun `a saved list from another library is replaced`() = runBlocking {
        val library = Library(live(5 downTo 1))
        assertEquals((5 downTo 1).toList(), library.refreshNewest(saved(900 downTo 800)).numbers())
        assertTrue(Library(emptyList()).refreshNewest(saved(5 downTo 1)).photos.isEmpty())
    }

    @Test
    fun `older pages continue without gaps when the saved edge has shifted`() = runBlocking {
        for (deleted in listOf(emptySet(), (70..95).toSet())) {
            for (added in listOf(0, 25)) {
                val expected = (100 + added downTo 1).filterNot { it in deleted }
                val library = Library(live(expected))
                // Only the newest page was refreshed. Deeper changes are not known yet.
                var known = saved((100 + added downTo 41))
                repeat(20) { library.loadOlder(known)?.let { known = known.extend(it) } }
                assertTrue(known.edgeConfirmed)
                assertEquals((40 downTo 1).toList(), known.numbers().takeLast(40))
                assertEquals(known.numbers(), known.numbers().distinct())
            }
        }
    }

    @Test
    fun `confirming a distant photo loads its neighbourhood only`() = runBlocking {
        val library = Library(live(5000 downTo 1), pageSize = 100)
        var known = saved(5000 downTo 1)
        suspend fun confirm(target: Photo) = confirmAround(target, 100, { known }, library::browsePage) { photos, newest ->
            known = known.reconcile(photos, newest) ?: known
        }
        val target = known.photos[3000]
        assertTrue(confirm(target))
        assertFalse(target.awaitingCloud)
        assertEquals(listOf(2950L), library.cursors)
        assertEquals(100, known.photos.count { !it.awaitingCloud })

        // 150 older additions elsewhere shift the position by more than one page.
        library.photos = live((5150 downTo 5001) + (5000 downTo 1))
        library.cursors.clear()
        val shifted = known.photos[1000]
        assertTrue(confirm(shifted))
        assertFalse(shifted.awaitingCloud)
        assertEquals(listOf(950L, 1050L, 1150L), library.cursors)

        library.photos = library.photos.filterNot { it.id == "p500" }
        val deleted = known.photos.single { it.id == "p500" }
        assertTrue(confirm(deleted))
        assertTrue(known.photos.none { it.id == "p500" })
        assertEquals(4999, known.photos.size)
    }
}
