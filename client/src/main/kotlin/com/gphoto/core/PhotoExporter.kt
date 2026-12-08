package com.gphoto.core

import java.io.File
import java.io.IOException
import java.io.OutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

interface ExportTarget {
    fun open(): OutputStream
    fun remove()
}

/** Finish downloading before publishing a document. Roll back a failed copy to the selected provider. */
class PhotoExporter(private val staging: File) {
    fun discardAbandonedStages() {
        staging.listFiles()?.filter { it.name.startsWith("photo-") }?.forEach { it.delete() }
    }

    suspend fun export(library: PhotoLibrary, photo: Photo, createTarget: () -> ExportTarget) =
        withContext(Dispatchers.IO) {
            if (!staging.isDirectory && !staging.mkdirs()) throw IOException("Export staging unavailable")
            val file = File.createTempFile("photo-", ".part", staging)
            var target: ExportTarget? = null
            var committed = false
            try {
                file.outputStream().use { library.download(photo, it) }
                ensureActive()
                target = createTarget()
                target.open().use { output ->
                    file.inputStream().use { input ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val size = input.read(buffer)
                            if (size < 0) break
                            output.write(buffer, 0, size)
                        }
                    }
                }
                ensureActive()
                committed = true
            } finally {
                file.delete()
                if (!committed) target?.remove()
            }
        }
}
