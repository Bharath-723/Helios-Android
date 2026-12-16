package com.helios.mobile.domain.llm

import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.ensureActive

/**
 * Parsed result for an optional user- or catalog-supplied SHA-256 checksum string.
 */
sealed interface Sha256Input {
    data object NotProvided : Sha256Input
    data class Valid(val normalizedHex: String) : Sha256Input
    data class Invalid(val reason: String) : Sha256Input
}

/**
 * Streaming SHA-256 helpers designed to hash large (~584 MB+) model files in fixed-size chunks
 * without buffering entire weights into heap memory.
 */
object Sha256Checksum {

    const val HEX_LENGTH = 64
    private const val BUFFER_BYTES = 64 * 1024
    private val HEX_DIGITS = "0123456789abcdef".toCharArray()
    private val SHA256_REGEX = Regex("^[0-9a-f]{64}$")

    fun parseOptional(raw: String?): Sha256Input {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) {
            return Sha256Input.NotProvided
        }
        val withoutPrefix = trimmed.removePrefix("sha256:").removePrefix("SHA256:").trim().lowercase()
        return if (SHA256_REGEX.matches(withoutPrefix)) {
            Sha256Input.Valid(withoutPrefix)
        } else {
            Sha256Input.Invalid(
                "Expected SHA-256 must be exactly 64 hexadecimal characters (0-9, a-f)."
            )
        }
    }

    /**
     * Copies [input] to [output] while computing SHA-256 in a single streaming pass.
     * Checks coroutine cancellation between buffer reads so large imports abort promptly.
     */
    suspend fun copyAndDigest(
        input: InputStream,
        output: OutputStream,
        onBytesCopied: (Long) -> Unit = {},
    ): Pair<Long, String> {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(BUFFER_BYTES)
        var totalCopied = 0L

        while (true) {
            coroutineContext.ensureActive()
            val readCount = input.read(buffer)
            if (readCount == -1) break
            output.write(buffer, 0, readCount)
            digest.update(buffer, 0, readCount)
            totalCopied += readCount
            onBytesCopied(totalCopied)
        }
        output.flush()
        return totalCopied to digest.digest().toLowerHex()
    }

    /**
     * Streams [input] in chunks and returns `(byteCount, lowercaseHexDigest)`.
     */
    suspend fun computeDigest(
        input: InputStream,
        onBytesRead: (Long) -> Unit = {},
    ): Pair<Long, String> {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(BUFFER_BYTES)
        var totalRead = 0L

        while (true) {
            coroutineContext.ensureActive()
            val readCount = input.read(buffer)
            if (readCount == -1) break
            digest.update(buffer, 0, readCount)
            totalRead += readCount
            onBytesRead(totalRead)
        }
        return totalRead to digest.digest().toLowerHex()
    }

    private fun ByteArray.toLowerHex(): String {
        val chars = CharArray(size * 2)
        forEachIndexed { index, byte ->
            val value = byte.toInt() and 0xFF
            chars[index * 2] = HEX_DIGITS[value ushr 4]
            chars[index * 2 + 1] = HEX_DIGITS[value and 0x0F]
        }
        return String(chars)
    }
}
