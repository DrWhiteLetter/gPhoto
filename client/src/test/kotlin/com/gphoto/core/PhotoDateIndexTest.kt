package com.gphoto.core

import java.io.ByteArrayOutputStream
import java.time.Instant
import java.time.ZoneOffset
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class PhotoDateIndexTest {
    @Test
    fun `raw time buckets are sorted and converted to cumulative ranks`() {
        val first = Instant.parse("1968-12-31T23:00:00Z")
        val second = Instant.parse("2025-01-01T00:00:00Z")
        val distribution = dateDistribution(3_600_000, listOf(second to 60L, first to 80_000L))
        val index = assertNotNull(PhotoDateIndex.decode(distribution))
        assertEquals(PhotoYearSpan(1968, 2025), index.yearSpan(ZoneOffset.UTC))
        val period = PhotoDateRange(second, second.plusSeconds(3_600))
        assertEquals(PhotoDateIndex.RankHint(80_000, 80_059), index.hint(period))
        assertNull(index.hint(PhotoDateRange(first.plusSeconds(3_600), second)))
    }

    @Test
    fun `corrupt overlapping and overflowing buckets cannot suggest a rank`() {
        val start = Instant.parse("2025-01-01T00:00:00Z")
        assertNull(PhotoDateIndex.decode("not base64"))
        assertNull(PhotoDateIndex.decode("Gig=")) // Truncated length-delimited bucket.
        assertNull(PhotoDateIndex.decode(dateDistribution(3_600_000, listOf(start to 1L, start.plusSeconds(1) to 2L))))
        assertNull(PhotoDateIndex.decode(dateDistribution(1, listOf(start to Long.MAX_VALUE, start.plusSeconds(1) to 1L))))
    }
}

internal fun dateDistribution(widthMillis: Long, buckets: List<Pair<Instant, Long>>): String {
    fun ByteArrayOutputStream.varint(value: Long) {
        var remaining = value
        while (remaining and 0x7f.inv().toLong() != 0L) {
            write((remaining.toInt() and 0x7f) or 0x80)
            remaining = remaining ushr 7
        }
        write(remaining.toInt())
    }
    val encoded = ByteArrayOutputStream().apply {
        write(16)
        varint(widthMillis)
        for ((start, count) in buckets) {
            val bucket = ByteArrayOutputStream().apply {
                write(32)
                varint(start.toEpochMilli())
                write(40)
                varint(count)
            }.toByteArray()
            write(26)
            varint(bucket.size.toLong())
            write(bucket)
        }
    }
    return Base64.getEncoder().encodeToString(encoded.toByteArray())
}
