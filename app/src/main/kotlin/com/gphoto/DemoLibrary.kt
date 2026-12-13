package com.gphoto

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import androidx.core.graphics.createBitmap
import com.gphoto.core.Photo
import com.gphoto.core.DatedPhotoPage
import com.gphoto.core.PhotoDateRange
import com.gphoto.core.PhotoYearSpan
import com.gphoto.core.PhotoLibrary
import com.gphoto.core.PhotoPage
import com.gphoto.core.PhotoTrash
import com.gphoto.core.PhotoMetadata
import com.gphoto.core.PreviewSize
import com.gphoto.core.VideoLibrary
import com.gphoto.core.VideoPurpose
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.time.Instant
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import kotlin.random.Random
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Seeded landscape illustrations. All renditions are generated locally from the same seed. */
internal class DemoLibrary(private val openVideo: (() -> InputStream)? = null) : PhotoLibrary, PhotoTrash, VideoLibrary {
    override val pageSize = 9

    private var photos = (1..18).map { number ->
        Photo(
            "demo-$number", "gPhoto-%02d.jpg".format(java.util.Locale.ROOT, number), "image/jpeg",
            metadata = PhotoMetadata(
                capturedAt = Instant.parse("2026-02-08T12:00:00Z").minus((number - 1L) * 4, ChronoUnit.DAYS),
                width = 1800, height = 1440, isScreenshot = number == 18,
            ),
            previewRevision = "demo-1",
        )
    } + listOfNotNull(openVideo?.let {
        Photo(
            "demo-video", "gPhoto-Demo.mp4", "video/mp4", isVideo = true,
            metadata = PhotoMetadata(width = 480, height = 270), previewRevision = "demo-1",
        )
    })

    override suspend fun page(cursor: Long, limit: Int): PhotoPage {
        require(cursor >= 0 && limit in 1..pageSize)
        val offset = cursor.coerceAtMost(photos.size.toLong()).toInt()
        val page = photos.drop(offset).take(limit)
        return PhotoPage(page, (offset + page.size).toLong().takeIf { it < photos.size })
    }

    override suspend fun findDate(period: PhotoDateRange): DatedPhotoPage? {
        val index = photos.indexOfFirst { it.metadata.capturedAt in period }
        if (index < 0) return null
        return DatedPhotoPage(index.toLong(), page(index.toLong()), photos[index])
    }

    override suspend fun yearSpan(zone: ZoneId): PhotoYearSpan? {
        val years = photos.mapNotNull { it.metadata.capturedAt?.atZone(zone)?.year }
        return if (years.isEmpty()) null else PhotoYearSpan(years.first(), years.last())
    }

    override fun canMoveToTrash(photo: Photo) = photos.any { it.id == photo.id }

    override suspend fun moveToTrash(photo: Photo) {
        check(canMoveToTrash(photo))
        photos = photos.filterNot { it.id == photo.id }
    }

    override suspend fun preview(photo: Photo, size: PreviewSize): ByteArray? {
        if (photo.isVideo) return null
        return ByteArrayOutputStream().use { output ->
            render(photo, if (size == PreviewSize.Thumbnail) 360 else 900, output)
            output.toByteArray()
        }
    }

    override suspend fun download(photo: Photo, destination: OutputStream) {
        if (photo.isVideo) check(video(photo, VideoPurpose.Playback, destination))
        else render(photo, 1800, destination)
    }

    override suspend fun video(photo: Photo, purpose: VideoPurpose, destination: OutputStream): Boolean {
        if (!photo.isVideo || openVideo == null) return false
        withContext(Dispatchers.IO) { openVideo.invoke().use { it.copyTo(destination) } }
        return true
    }

    private suspend fun render(photo: Photo, width: Int, output: OutputStream) = withContext(Dispatchers.Default) {
        val seed = photo.id.substringAfter('-').toInt()
        val random = Random(seed)
        val palette = palettes[(seed - 1) % palettes.size]
        val bitmap = createBitmap(width, width * 4 / 5, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(bitmap)
            canvas.scale(width / 1000f, width / 1000f)
            val brush = Paint(Paint.ANTI_ALIAS_FLAG)
            brush.shader = LinearGradient(0f, 0f, 0f, 800f, palette[0], palette[1], Shader.TileMode.CLAMP)
            canvas.drawRect(0f, 0f, 1000f, 800f, brush)
            brush.shader = null
            brush.color = palette[2]
            canvas.drawCircle(180f + random.nextInt(640), 130f + random.nextInt(210), 55f + random.nextInt(80), brush)

            repeat(4) { layer ->
                val baseline = 360f + layer * 90f
                val peaks = Path().apply {
                    moveTo(0f, 810f)
                    repeat(13) { point ->
                        lineTo(point * 84f, baseline + random.nextInt(-120, 115))
                    }
                    lineTo(1008f, 810f)
                    close()
                }
                brush.color = palette[3 + layer]
                canvas.drawPath(peaks, brush)
            }
            brush.color = 0x20FFFFFF
            repeat(90) {
                val x = random.nextInt(1000).toFloat()
                val y = random.nextInt(810).toFloat()
                canvas.drawCircle(x, y, random.nextInt(1, 4).toFloat(), brush)
            }
            check(bitmap.compress(Bitmap.CompressFormat.JPEG, 91, output))
        } finally {
            bitmap.recycle()
        }
    }

    private companion object {
        val palettes = listOf(
            intArrayOf(0xFF1F5259.toInt(), 0xFFF9B97C.toInt(), 0xFFFFDEAA.toInt(), 0xFF86A5A2.toInt(), 0xFF4F827B.toInt(), 0xFF34615E.toInt(), 0xFF183D3B.toInt()),
            intArrayOf(0xFF352A52.toInt(), 0xFFF8A88D.toInt(), 0xFFFFD6AF.toInt(), 0xFF9A799B.toInt(), 0xFF6D5379.toInt(), 0xFF4F385F.toInt(), 0xFF2C274C.toInt()),
            intArrayOf(0xFF4C6465.toInt(), 0xFFD9C894.toInt(), 0xFFFFE6B9.toInt(), 0xFFA3AC74.toInt(), 0xFF737C51.toInt(), 0xFF516248.toInt(), 0xFF293F34.toInt()),
            intArrayOf(0xFF355889.toInt(), 0xFFB4E2DC.toInt(), 0xFFE5F6ED.toInt(), 0xFF8DA8C2.toInt(), 0xFF607FAA.toInt(), 0xFF39618C.toInt(), 0xFF274363.toInt()),
            intArrayOf(0xFF843F48.toInt(), 0xFFF7B77F.toInt(), 0xFFFFE4A2.toInt(), 0xFFC68977.toInt(), 0xFFAA6659.toInt(), 0xFF8A4F48.toInt(), 0xFF5C393A.toInt()),
        )
    }
}
