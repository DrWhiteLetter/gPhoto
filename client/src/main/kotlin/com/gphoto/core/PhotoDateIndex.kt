package com.gphoto.core

import java.time.Instant
import java.time.ZoneId
import java.util.Base64

/** Time buckets supplied by the iCloud Photos library info record. */
internal class PhotoDateIndex private constructor(private val buckets: List<Bucket>) {
    private data class Bucket(
        val start: Instant, val endExclusive: Instant, val firstRank: Long, val endRankExclusive: Long,
    )

    data class RankHint(val firstRank: Long, val checkThroughRank: Long)

    fun yearSpan(zone: ZoneId): PhotoYearSpan? {
        val first = buckets.first().start.atZone(zone).year
        val last = buckets.last().endExclusive.minusMillis(1).atZone(zone).year
        return if (first in 1..9999 && last in 1..9999) PhotoYearSpan(first, last) else null
    }

    fun hint(period: PhotoDateRange, newestFirst: Boolean = false): RankHint? {
        val order = if (newestFirst) buckets.asReversed() else buckets
        val bucket = order.firstOrNull { it.endExclusive > period.start && it.start < period.endExclusive } ?: return null
        val count = buckets.last().endRankExclusive
        val start = if (newestFirst) count - bucket.endRankExclusive else bucket.firstRank
        val end = if (newestFirst) count - bucket.firstRank else bucket.endRankExclusive
        return RankHint(start, minOf(end, count - 1))
    }

    private data class CountedBucket(val start: Long, val count: Long)

    companion object {
        private const val MAX_ENCODED_SIZE = 2 * 1024 * 1024
        private const val MAX_BUCKETS = 50_000

        fun decode(encoded: String): PhotoDateIndex? {
            if (encoded.isEmpty() || encoded.length > MAX_ENCODED_SIZE) return null
            return try {
                val reader = WireReader(Base64.getDecoder().decode(encoded))
                var width = 0L
                val counts = mutableListOf<CountedBucket>()
                while (reader.hasRemaining) {
                    when (val tag = reader.tag()) {
                        16 -> width = reader.varint()
                        26 -> {
                            if (counts.size == MAX_BUCKETS) return null
                            readBucket(reader.message())?.let(counts::add)
                        }
                        else -> reader.skip(tag)
                    }
                }
                if (width <= 0 || counts.isEmpty()) return null
                var rank = 0L
                var previousEnd = Long.MIN_VALUE
                val buckets = counts.sortedBy(CountedBucket::start).map { bucket ->
                    val end = Math.addExact(bucket.start, width)
                    val endRank = Math.addExact(rank, bucket.count)
                    if (bucket.start < previousEnd) return null
                    Bucket(Instant.ofEpochMilli(bucket.start), Instant.ofEpochMilli(end), rank, endRank).also {
                        rank = endRank
                        previousEnd = end
                    }
                }
                PhotoDateIndex(buckets)
            } catch (_: IllegalArgumentException) {
                null
            } catch (_: ArithmeticException) {
                null
            }
        }

        private fun readBucket(reader: WireReader): CountedBucket? {
            var start = 0L
            var count = 0L
            while (reader.hasRemaining) {
                when (val tag = reader.tag()) {
                    32 -> start = reader.varint()
                    40 -> count = reader.varint()
                    else -> reader.skip(tag)
                }
            }
            require(count >= 0)
            return if (count > 0) CountedBucket(start, count) else null
        }
    }
}

private class WireReader(
    private val bytes: ByteArray, private var position: Int = 0, private val end: Int = bytes.size,
) {
    val hasRemaining get() = position < end

    fun tag(): Int {
        val tag = varint()
        require(tag in 8..Int.MAX_VALUE)
        return tag.toInt()
    }

    fun varint(): Long {
        var value = 0L
        for (shift in 0..63 step 7) {
            require(position < end)
            val octet = bytes[position++].toInt() and 0xff
            require(shift != 63 || octet <= 1)
            value = value or ((octet and 0x7f).toLong() shl shift)
            if (octet < 0x80) return value
        }
        throw IllegalArgumentException()
    }

    fun message(): WireReader {
        val length = length()
        val start = position
        advance(length)
        return WireReader(bytes, start, position)
    }

    fun skip(tag: Int) {
        when (tag and 7) {
            0 -> varint()
            1 -> advance(8)
            2 -> advance(length())
            5 -> advance(4)
            else -> throw IllegalArgumentException()
        }
    }

    private fun length(): Int {
        val length = varint()
        require(length in 0..Int.MAX_VALUE)
        return length.toInt()
    }

    private fun advance(length: Int) {
        require(length <= end - position)
        position += length
    }
}
