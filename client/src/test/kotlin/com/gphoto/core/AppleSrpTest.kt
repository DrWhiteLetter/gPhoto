package com.gphoto.core

import java.math.BigInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

@OptIn(ExperimentalStdlibApi::class)
class AppleSrpTest {
    @Test
    fun `both Apple password derivation variants match fixed vectors`() {
        val password = "test_password".toCharArray()
        val salt = "test_salt_value!".encodeToByteArray()
        assertEquals("8bfd9c828eefeafd5482cd1a6ce1335154348b310dda0092bd936889993187c3",
            AppleSrp.deriveKey(password, salt, 1000, "s2k").toHexString())
        assertEquals("8a16082c4f4999ab710d849aa148d203f2770e14e46fc9217cd4b5c1a48c2dc6",
            AppleSrp.deriveKey(password, salt, 1000, "s2k_fo").toHexString())
    }

    @Test
    fun `both proofs match the independently computed Rclone challenge vector`() {
        val srp = AppleSrp(BigInteger.valueOf(0x42))
        val proof = srp.prove("testuser@apple.com", ByteArray(32) { it.toByte() }, "fixed_salt_for_test!".encodeToByteArray(),
            (
                "2d730fe1c547318c10a3174705f5104b438cf8f4b0a3f8cf80e5b9ee643605545" +
                "0974e88bf465c5cb2b519156a84c7c544c59024ef15ba1960540bc99c9438d0d10" +
                "29433a546f4636683754d7e63615f17a0fa495e3ef4a93cba5d998a8aa4551d4b" +
                "6b7721ee2dbf6dddc01b9a8f8918dee008cadc41a7ed3432a89f31524516cbba5" +
                "3b1f461b7f52ac922b04707bdb3a59d554ee8efbf38a94571603025791cea7182" +
                "09e868f7fbfd632b916d8f6f65c00345f8fbe95aa2b1372fb41b3595c3d27364e" +
                "89481914c54439575948c925b347575f33eaf943654e8167108f0c5d2cd92acfa1" +
                "87e220c1ceab3dd89bd8a2a0014df4dafbcc05288814fa552b83238"
            ).hexToByteArray(),
        )
        assertEquals("8cf9df88fe669d8860a124f5ec55cf1191d8f0816041f49db896a4b4367e9a48", proof.m1.toHexString())
        assertEquals("6163272b795fa35333fccfe75a241b693bf677efe80a46a7556630414fc78fd8", proof.m2.toHexString())
    }

    @Test
    fun `reject zero server public value`() {
        assertFailsWith<IllegalArgumentException> {
            AppleSrp().prove("test", ByteArray(32), byteArrayOf(1), byteArrayOf(0))
        }
    }
}
