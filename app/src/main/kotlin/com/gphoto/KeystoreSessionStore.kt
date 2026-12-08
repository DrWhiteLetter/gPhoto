package com.gphoto

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import com.gphoto.core.SessionStore
import java.io.File
import java.io.FileNotFoundException
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal class UnreadableSessionException : java.io.IOException()

internal class KeystoreSessionStore(context: Context, private val slot: String) : SessionStore {
    private val file = AtomicFile(File(context.noBackupFilesDir, "session-$slot"))
    private val alias = "com.gphoto.session.$slot"

    override fun load(): String? = synchronized(lock) {
        val bytes = try {
            file.readFully()
        } catch (_: FileNotFoundException) {
            return@synchronized null
        }
        if (bytes.contentEquals(loggedOut)) return@synchronized null
        try {
            check(bytes.size in 30..MAX_BYTES && bytes[0] == 1.toByte())
            val key = keyStore().getKey(alias, null) as? SecretKey ?: error("Sitzungsschlüssel fehlt")
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, bytes, 1, 12))
            cipher.updateAAD(alias.encodeToByteArray())
            cipher.doFinal(bytes, 13, bytes.size - 13).decodeToString()
        } catch (_: Exception) {
            throw UnreadableSessionException()
        }
    }

    override fun save(session: String) = synchronized(lock) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        cipher.updateAAD(alias.encodeToByteArray())
        check(cipher.iv.size == 12)
        val data = byteArrayOf(1) + cipher.iv + cipher.doFinal(session.encodeToByteArray())
        check(data.size <= MAX_BYTES)
        write(data)
    }

    override fun clear() = synchronized(lock) {
        // Commit a tombstone before removing the key, so a kill cannot revive a confirmed logout.
        write(loggedOut)
        val keys = keyStore()
        if (keys.containsAlias(alias)) keys.deleteEntry(alias)
    }

    private fun write(data: ByteArray) {
        val stream = file.startWrite()
        try {
            stream.write(data)
            stream.fd.sync()
            file.finishWrite(stream)
        } catch (failure: Exception) {
            file.failWrite(stream)
            throw failure
        }
        // AtomicFile.finishWrite() logs rename failures. Verify before acknowledging the commit.
        check(file.readFully().contentEquals(data)) { "Sitzung konnte nicht gespeichert werden" }
    }

    private fun getOrCreateKey(): SecretKey {
        val existing = keyStore().getKey(alias, null) as? SecretKey
        if (existing != null) return existing
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(
                KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .build(),
            )
            generateKey()
        }
    }

    private fun keyStore() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    private companion object {
        const val MAX_BYTES = 1024 * 1024
        val lock = Any()
        val loggedOut = byteArrayOf(0)
    }
}
