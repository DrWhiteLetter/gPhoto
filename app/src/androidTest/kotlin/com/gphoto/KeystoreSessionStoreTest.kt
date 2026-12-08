package com.gphoto

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class KeystoreSessionStoreTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun reopenedStoreReadsEncryptedSessionAndLogoutRevokesItsKey() {
        withStore { slot, file, store ->
            assertNull(store.load())
            store.save(SYNTHETIC_SESSION)
            val encrypted = file.readBytes()
            assertFalse(encrypted.toString(Charsets.ISO_8859_1).contains(SYNTHETIC_SESSION))

            val reopened = KeystoreSessionStore(context, slot)
            assertEquals(SYNTHETIC_SESSION, reopened.load())
            reopened.clear()
            assertNull(KeystoreSessionStore(context, slot).load())

            file.writeBytes(encrypted)
            assertThrows(UnreadableSessionException::class.java) {
                KeystoreSessionStore(context, slot).load()
            }
        }
    }

    @Test
    fun ciphertextCannotBeReadAfterTamperingOrInAnotherSlot() {
        withStore { _, file, store ->
            store.save(SYNTHETIC_SESSION)
            val encrypted = file.readBytes()
            withStore { _, otherFile, otherStore ->
                otherStore.save("other-synthetic-session")
                otherFile.writeBytes(encrypted)
                assertThrows(UnreadableSessionException::class.java) { otherStore.load() }
            }
            encrypted[encrypted.lastIndex] = (encrypted.last().toInt() xor 1).toByte()
            file.writeBytes(encrypted)
            assertThrows(UnreadableSessionException::class.java) { store.load() }
        }
    }

    private fun withStore(test: (String, File, KeystoreSessionStore) -> Unit) {
        val slot = "instrumentation-${UUID.randomUUID()}"
        val file = File(context.noBackupFilesDir, "session-$slot")
        val store = KeystoreSessionStore(context, slot)
        try {
            test(slot, file, store)
        } finally {
            store.clear()
            file.delete()
        }
    }

    private companion object {
        const val SYNTHETIC_SESSION = "gphoto-synthetic-session-for-keystore-test"
    }
}
