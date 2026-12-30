package com.gphoto.core

/**
 * Merge a contiguous part of the current listing into the known one. Photos with the same ID and
 * revision are anchors and keep their instance. Known photos between two anchors that the service
 * no longer lists there are dropped. Returns null when nothing connects the two lists.
 */
fun LibraryPage.reconcile(window: List<Photo>, startsAtNewest: Boolean = false): LibraryPage? {
    val live = LinkedHashMap<String, Photo>(window.size * 2)
    window.forEach { live.putIfAbsent(it.id, it) }
    val order = HashMap<String, Int>(live.size * 2)
    live.keys.forEachIndexed { index, id -> order[id] = index }

    val anchors = HashMap<String, Photo>()
    var first = -1
    var last = -1
    var previous = -1
    var sameOrder = true
    var superseded = false
    photos.forEachIndexed { index, photo ->
        val current = live[photo.id] ?: return@forEachIndexed
        if (current.previewRevision != photo.previewRevision) {
            superseded = true
            return@forEachIndexed
        }
        val position = order.getValue(photo.id)
        if (position < previous) sameOrder = false
        previous = position
        if (first < 0) first = index
        last = index
        photo.confirmFrom(current)
        anchors[photo.id] = photo
    }
    if (anchors.isEmpty()) return null

    val before = ArrayList<Photo>(photos.size + live.size)
    val after = ArrayList<Photo>()
    var dropped = 0
    photos.forEachIndexed { index, photo ->
        when {
            photo.id in live -> Unit
            // A reordered window cannot prove that something in between has been deleted.
            sameOrder && (index in first..last || startsAtNewest && index < first) -> dropped++
            index < first -> before += photo
            else -> after += photo
        }
    }
    if (dropped == 0 && !superseded && anchors.size == live.size) return this
    live.values.mapTo(before) { anchors[it.id] ?: it }
    before += after
    return copy(photos = before, nextCursor = nextCursor?.plus(before.size - photos.size)?.coerceAtLeast(0))
}

/** Refresh the newest end. Falls back to the current listing if it no longer meets the saved one. */
suspend fun PhotoLibrary.refreshNewest(known: LibraryPage): LibraryPage {
    var head = LibraryPage()
    repeat(MAX_SYNC_PAGES) {
        val cursor = head.nextCursor ?: return head
        val page = browsePage(cursor)
        head = head.append(page.copy(nextCursor = page.nextCursor?.takeIf { it > cursor }))
        known.reconcile(head.photos, startsAtNewest = true)?.let { return it }
    }
    return head
}

/** The next page after the known list. An estimated edge is first located with an overlapping page. */
suspend fun PhotoLibrary.loadOlder(known: LibraryPage): PhotoPage? {
    var cursor = known.nextCursor ?: return null
    if (!known.edgeConfirmed) {
        val revisions = known.photos.associate { it.id to it.previewRevision }
        cursor = (cursor - pageSize / 2).coerceAtLeast(0)
        repeat(MAX_SYNC_PAGES) {
            val page = browsePage(cursor)
            if (cursor == 0L || page.photos.any { it.id in revisions && revisions[it.id] == it.previewRevision }) {
                return page.copy(nextCursor = page.nextCursor?.takeIf { it > cursor })
            }
            cursor = (cursor - pageSize).coerceAtLeast(0)
        }
    }
    val page = browsePage(cursor)
    return page.copy(nextCursor = page.nextCursor?.takeIf { it > cursor })
}

fun LibraryPage.extend(older: PhotoPage): LibraryPage =
    (reconcile(older.photos) ?: append(older)).copy(nextCursor = older.nextCursor, edgeConfirmed = true)

/**
 * Confirm a saved photo by listing the ranks around its position. Additions and deletions elsewhere
 * can have shifted that position, so follow the capture date for a few pages.
 */
suspend fun confirmAround(
    target: Photo, pageSize: Int, current: () -> LibraryPage,
    load: suspend (Long) -> PhotoPage, merge: suspend (photos: List<Photo>, startsAtNewest: Boolean) -> Unit,
): Boolean {
    val index = current().photos.indexOfFirst { it === target }
    if (index < 0) return true
    var start = (index - pageSize / 2).coerceAtLeast(0).toLong()
    var direction = 0
    var distance = pageSize
    repeat(MAX_LOCATE_PAGES) {
        val page = load(start)
        merge(page.photos, start == 0L)
        if (!target.awaitingCloud || current().photos.none { it === target }) return true
        val date = target.metadata.capturedAt
        val dates = page.photos.mapNotNull { it.metadata.capturedAt }
        val step = when {
            page.photos.isEmpty() -> -1
            date == null || dates.isEmpty() -> return false
            date > dates.max() -> -1
            date < dates.min() -> 1
            else -> return false
        }
        if (step < 0 && start == 0L) return false
        if (step == -direction) {
            // The position lies between two pages. One page across their boundary settles it.
            if (distance < pageSize) return false
            distance = pageSize / 2
        }
        direction = step
        start = (start + step * distance).coerceAtLeast(0)
    }
    return false
}

private const val MAX_SYNC_PAGES = 20
private const val MAX_LOCATE_PAGES = 6
