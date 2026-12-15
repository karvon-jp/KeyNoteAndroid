package org.keynote.android.core

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/** KeyNote NF 2.1.3.1 encrypted KNT container support. */
object KntCrypto {
    const val HEADER_SIZE = 60
    private const val BLOWFISH_BLOCK_SIZE = 8

    data class Header(
        val version: ByteArray,
        val method: Int,
        val dataSize: Int,
        val noteCount: Int,
        val passwordCheck: ByteArray,
        val rawHeader: ByteArray
    )

    data class Decrypted(val payload: ByteArray, val header: Header)

    fun parseHeader(file: ByteArray): Header {
        require(file.size >= HEADER_SIZE) { "File is too short for a KeyNote encrypted header" }
        val b = ByteBuffer.wrap(file).order(ByteOrder.LITTLE_ENDIAN)
        require(b.int == 7) { "Unexpected KeyNote version-record length" }
        val version = file.copyOfRange(4, 11)
        b.position(11)
        require(b.int == 9) { "Unexpected encrypted-info record length" }
        val method = file[15].toInt() and 0xff
        b.position(16)
        val dataSize = b.int
        val noteCount = b.int
        require(b.int == 32) { "Unexpected password-check length" }
        val check = file.copyOfRange(28, 60)
        require(dataSize >= 0 && file.size - HEADER_SIZE == dataSize) {
            "Ciphertext length ${file.size - HEADER_SIZE} does not match declared size $dataSize"
        }
        return Header(version, method, dataSize, noteCount, check, file.copyOfRange(0, HEADER_SIZE))
    }

    /**
     * Creates an empty encrypted-container header for a new KeyNote NF 2.1.3.1
     * Blowfish notebook. The normal encrypt() method fills in the data size and
     * password check when the notebook is saved.
     */
    fun createEncryptionTemplate(noteCount: Int): ByteArray {
        require(noteCount >= 0) { "Note count cannot be negative" }
        val out = ByteArray(HEADER_SIZE)
        val b = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
        b.putInt(7)
        "GFKNE31".toByteArray(StandardCharsets.US_ASCII).copyInto(out, 4)
        b.position(11)
        b.putInt(9)
        b.put(0) // Blowfish, matching the currently supported KeyNote encryption method.
        b.putInt(0) // Empty ciphertext; encrypt() replaces this with the payload size.
        b.putInt(noteCount)
        b.putInt(32)
        // The password-check field is initially zeroed; encrypt() replaces it.
        return out
    }

    fun decrypt(file: ByteArray, password: CharArray): Decrypted {
        val h = parseHeader(file)
        require(h.method == 0) { "Unsupported KeyNote encryption method ${h.method}" }
        val (key, iv) = keyAndIv(password)
        val check = dcpCbc(key, iv, key, encrypt = true)
        require(MessageDigest.isEqual(check, h.passwordCheck)) { "Incorrect password or unsupported crypto variant" }
        val cipherText = file.copyOfRange(HEADER_SIZE, file.size)
        return Decrypted(dcpCbc(key, iv, cipherText, encrypt = false), h)
    }

    fun encrypt(originalFile: ByteArray, payload: ByteArray, password: CharArray, noteCount: Int? = null): ByteArray {
        val h = parseHeader(originalFile)
        require(h.method == 0) { "Unsupported KeyNote encryption method ${h.method}" }
        val (key, iv) = keyAndIv(password)
        val check = dcpCbc(key, iv, key, encrypt = true)
        val cipherText = dcpCbc(key, iv, payload, encrypt = true)
        val out = h.rawHeader.copyOf()
        val b = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
        b.position(16)
        b.putInt(payload.size)
        b.putInt(noteCount ?: h.noteCount)
        check.copyInto(out, 28)
        return out + cipherText
    }

    private fun keyAndIv(password: CharArray): Pair<ByteArray, ByteArray> {
        val bytes = String(password).toByteArray(StandardCharsets.UTF_8)
        val digest = MessageDigest.getInstance("SHA-1").digest(bytes)
        bytes.fill(0)
        val key = ByteArray(32) { 0xff.toByte() }
        digest.copyInto(key, 0)
        digest.fill(0)
        val iv = blowfishEcb(key, ByteArray(8) { 0xff.toByte() }, encrypt = true)
        return key to iv
    }

    /** DCPcrypt 1.3 CBC semantics, including its XOR-encrypted partial final block. */
    private fun dcpCbc(key: ByteArray, iv: ByteArray, input: ByteArray, encrypt: Boolean): ByteArray {
        require(iv.size == BLOWFISH_BLOCK_SIZE)
        val fullLength = input.size - (input.size % BLOWFISH_BLOCK_SIZE)
        val output = ByteArray(input.size)
        var chain = iv.copyOf()
        if (fullLength > 0) {
            val transformation = Cipher.getInstance("Blowfish/CBC/NoPadding")
            transformation.init(
                if (encrypt) Cipher.ENCRYPT_MODE else Cipher.DECRYPT_MODE,
                SecretKeySpec(key, "Blowfish"),
                IvParameterSpec(iv)
            )
            val full = transformation.doFinal(input, 0, fullLength)
            full.copyInto(output)
            chain = if (encrypt) full.copyOfRange(full.size - 8, full.size)
                    else input.copyOfRange(fullLength - 8, fullLength)
        }
        val tailLength = input.size - fullLength
        if (tailLength > 0) {
            val mask = blowfishEcb(key, chain, encrypt = true)
            for (i in 0 until tailLength) output[fullLength + i] = (input[fullLength + i].toInt() xor mask[i].toInt()).toByte()
        }
        return output
    }

    private fun blowfishEcb(key: ByteArray, block: ByteArray, encrypt: Boolean): ByteArray {
        val cipher = Cipher.getInstance("Blowfish/ECB/NoPadding")
        cipher.init(if (encrypt) Cipher.ENCRYPT_MODE else Cipher.DECRYPT_MODE, SecretKeySpec(key, "Blowfish"))
        return cipher.doFinal(block)
    }
}
