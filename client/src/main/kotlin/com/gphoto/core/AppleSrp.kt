package com.gphoto.core

import java.math.BigInteger
import java.nio.CharBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

// Apple SRP-6a variant, based on Rclone v1.76.0 backend/iclouddrive/api/srp.go.
internal class AppleSrp(private val secret: BigInteger = newSecret()) {
    val publicValue: ByteArray = pad(generator.modPow(secret, modulus))

    data class Proof(val m1: ByteArray, val m2: ByteArray)

    fun prove(username: String, key: ByteArray, salt: ByteArray, serverValue: ByteArray): Proof {
        require(serverValue.size in 1..256)
        val server = positive(serverValue)
        require(server.signum() > 0 && server < modulus)
        val paddedServer = pad(server)
        val x = positive(hash(salt, hash(byteArrayOf(58), key)))
        val u = positive(hash(publicValue, paddedServer))
        require(u.signum() > 0)
        val base = (server - multiplier * generator.modPow(x, modulus)).mod(modulus)
        require(base.signum() > 0)
        val sessionKey = hash(pad(base.modPow(secret + u * x, modulus)))
        try {
            val group = hash(pad(generator))
            val modulusHash = hash(pad(modulus))
            for (index in group.indices) {
                group[index] = (group[index].toInt() xor modulusHash[index].toInt()).toByte()
            }
            val m1 = hash(group, hash(username.encodeToByteArray()), salt, publicValue, paddedServer, sessionKey)
            return Proof(m1, hash(publicValue, m1, sessionKey))
        } finally {
            sessionKey.fill(0)
        }
    }

    companion object {
        private val modulus = BigInteger(
            "AC6BDB41324A9A9BF166DE5E1389582FAF72B6651987EE07FC3192943DB56050" +
                "A37329CBB4A099ED8193E0757767A13DD52312AB4B03310DCD7F48A9DA04FD50" +
                "E8083969EDB767B0CF6095179A163AB3661A05FBD5FAAAE82918A9962F0B93B8" +
                "55F97993EC975EEAA80D740ADBF4FF747359D041D5C33EA71D281E446B14773B" +
                "CA97B43A23FB801676BD207A436C6481F1D2B9078717461A5B9D32E688F87748" +
                "544523B524B0D57D5EA77A2775D2ECFA032CFBDBF52FB37861602790" +
                "04E57AE6AF874E7303CE53299CCC041C7BC308D82A5698F3A8D0C38271AE35F8" +
                "E9DBFBB694B5C803D89F7AE435DE236D525F54759B65E372FCD68EF20FA7111F" +
                "9E4AFF73",
            16,
        )
        private val generator = BigInteger.valueOf(2)
        private val multiplier = positive(hash(pad(modulus), pad(generator)))
        private val random = SecureRandom()

        fun deriveKey(password: CharArray, salt: ByteArray, iterations: Int, protocol: String): ByteArray {
            require(iterations in 1..1_000_000 && salt.size in 1..256)
            require(protocol == "s2k" || protocol == "s2k_fo")
            val encoded = Charsets.UTF_8.encode(CharBuffer.wrap(password))
            val passwordHash = MessageDigest.getInstance("SHA-256").apply { update(encoded) }.digest()
            if (encoded.hasArray()) encoded.array().fill(0)
            val key = if (protocol == "s2k_fo") {
                val digits = "0123456789abcdef"
                ByteArray(passwordHash.size * 2) { index ->
                    val byte = passwordHash[index / 2].toInt() and 255
                    digits[if (index % 2 == 0) byte ushr 4 else byte and 15].code.toByte()
                }
            } else {
                passwordHash
            }

            try {
                // A 32-byte PBKDF2-HMAC-SHA256 key uses a single output block.
                val mac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, algorithm)) }
                var round = mac.doFinal(salt + byteArrayOf(0, 0, 0, 1))
                val result = round.copyOf()
                repeat(iterations - 1) {
                    val next = mac.doFinal(round)
                    round.fill(0)
                    round = next
                    for (index in result.indices) {
                        result[index] = (result[index].toInt() xor round[index].toInt()).toByte()
                    }
                }
                round.fill(0)
                return result
            } finally {
                key.fill(0)
                passwordHash.fill(0)
            }
        }

        private fun hash(vararg inputs: ByteArray): ByteArray =
            MessageDigest.getInstance("SHA-256").apply { inputs.forEach { update(it) } }.digest()

        private fun newSecret(): BigInteger = BigInteger(256, random).setBit(255)
        private fun positive(bytes: ByteArray): BigInteger = BigInteger(1, bytes)

        private fun pad(number: BigInteger): ByteArray {
            val bytes = number.toByteArray()
            val length = minOf(bytes.size, 256)
            return ByteArray(256).also { bytes.copyInto(it, 256 - length, bytes.size - length) }
        }
    }
}
