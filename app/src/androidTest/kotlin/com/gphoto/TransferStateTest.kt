package com.gphoto

import androidx.lifecycle.SavedStateHandle
import com.gphoto.core.ApplePhase
import com.gphoto.core.FailureReason
import com.gphoto.core.Photo
import org.junit.Assert.*
import org.junit.Test

class TransferStateTest {
    @Test
    fun exportIdentityIsSingleUseAndRejectsChangedPhotos() {
        val handle = SavedStateHandle()
        fun photo(id: String, revision: String) = Photo(id, null, "image/jpeg", previewRevision = revision)
        TransferState(handle).rememberExport("owner", photo("a", "1"), 42)
        val restored = TransferState(handle)
        val request = requireNotNull(restored.takeExport())
        assertEquals("owner", request.owner)
        assertEquals(42L, request.rank)
        assertTrue(request.matches(photo("a", "1")))
        assertFalse(request.matches(photo("b", "1")))
        assertFalse(request.matches(photo("a", "2")))
        assertNull(restored.takeExport())
    }

    @Test
    fun uploadSummaryIsAccountBoundAndDismissible() {
        val handle = SavedStateHandle()
        val result = IncomingPhotos.Result(1, 2, 3, 7, ImportProblem.InvalidImage,
            Feedback(Action.Upload, FailureReason.UploadUnconfirmed, 503, ApplePhase.Upload))
        TransferState(handle).rememberResult("owner", result)
        val restored = TransferState(handle)
        assertNull(restored.result("other"))
        assertNull(restored.result(null))
        assertEquals(result, restored.result("owner"))
        restored.dismissResult()
        assertNull(TransferState(handle).result("owner"))
    }
}
