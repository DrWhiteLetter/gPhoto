package com.gphoto

import android.os.Bundle
import androidx.core.os.bundleOf
import androidx.lifecycle.SavedStateHandle
import com.gphoto.core.ApplePhase
import com.gphoto.core.FailureReason
import com.gphoto.core.Photo

/** Only identifiers and finished counts survive recreation. Never persist URLs, grants or upload jobs. */
internal class TransferState(private val saved: SavedStateHandle) {
    fun rememberExport(owner: String?, photo: Photo, rank: Long?) {
        saved["export"] = owner?.let {
            bundleOf("owner" to it, "id" to photo.id, "revision" to photo.previewRevision, "rank" to (rank ?: -1L))
        }
    }

    fun takeExport(): ExportRequest? {
        val data = saved.remove<Bundle>("export") ?: return null
        return ExportRequest(
            data.getString("owner") ?: return null, data.getString("id") ?: return null,
            data.getString("revision"), data.getLong("rank", -1),
        )
    }

    data class ExportRequest(val owner: String, val id: String, val revision: String?, val rank: Long) {
        fun matches(photo: Photo) = photo.id == id && photo.previewRevision == revision
    }

    fun rememberResult(owner: String?, result: IncomingPhotos.Result) {
        saved["uploadResult"] = owner?.let {
            bundleOf(
                "owner" to it, "uploaded" to result.uploaded, "duplicates" to result.duplicates,
                "skipped" to result.skipped, "total" to result.total, "problem" to result.importProblem?.name,
                "failed" to (result.failure != null), "reason" to result.failure?.reason?.name,
                "status" to (result.failure?.status ?: 0), "phase" to result.failure?.phase?.name,
            )
        }
    }

    fun result(owner: String?): IncomingPhotos.Result? {
        val data = saved.get<Bundle>("uploadResult") ?: return null
        if (owner == null || data.getString("owner") != owner) return null
        val failure = if (!data.getBoolean("failed")) null else Feedback(
            Action.Upload, FailureReason.entries.find { it.name == data.getString("reason") },
            data.getInt("status").takeIf { it > 0 }, ApplePhase.entries.find { it.name == data.getString("phase") },
        )
        return IncomingPhotos.Result(
            data.getInt("uploaded"), data.getInt("duplicates"), data.getInt("skipped"), data.getInt("total"),
            ImportProblem.entries.find { it.name == data.getString("problem") }, failure,
        )
    }

    fun dismissResult() {
        saved.remove<Bundle>("uploadResult")
    }
}
