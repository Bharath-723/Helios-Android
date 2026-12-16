package com.helios.mobile.domain.llm

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class Sha256ChecksumTest {

    @Test
    fun `parseOptional accepts valid hashes in mixed case or with sha256 prefix`() {
        val upper = "B94D27B9934D3E08A52E52D7DA7DABFAC484EFE37A5380EE9088F7ACE2EFCDE9"
        val withPrefix = "  sha256:$upper  "

        val parsed = Sha256Checksum.parseOptional(withPrefix)

        assertTrue(parsed is Sha256Input.Valid)
        assertEquals(upper.lowercase(), (parsed as Sha256Input.Valid).normalizedHex)
    }

    @Test
    fun `parseOptional distinguishes blank from malformed checksum`() {
        assertEquals(Sha256Input.NotProvided, Sha256Checksum.parseOptional("   "))
        assertEquals(Sha256Input.NotProvided, Sha256Checksum.parseOptional(null))

        val tooShort = Sha256Checksum.parseOptional("abcd1234")
        val nonHex = Sha256Checksum.parseOptional("z".repeat(64))

        assertTrue(tooShort is Sha256Input.Invalid)
        assertTrue(nonHex is Sha256Input.Invalid)
    }

    @Test
    fun `copyAndDigest computes exact SHA-256 across multi-chunk streams`() = runTest {
        val payload = ByteArray(150_000) { index -> (index % 251).toByte() }
        val output = ByteArrayOutputStream()
        val reportedCounts = mutableListOf<Long>()

        val (copiedBytes, copyHash) = Sha256Checksum.copyAndDigest(
            input = ByteArrayInputStream(payload),
            output = output,
            onBytesCopied = { reportedCounts += it },
        )
        val (readBytes, readHash) = Sha256Checksum.computeDigest(ByteArrayInputStream(payload))

        assertEquals(payload.size.toLong(), copiedBytes)
        assertEquals(payload.size.toLong(), readBytes)
        assertEquals(readHash, copyHash)
        assertTrue(output.toByteArray().contentEquals(payload))
        assertTrue(reportedCounts.last() == payload.size.toLong())
    }

    @Test
    fun `copyAndDigest matches well-known hello world SHA-256 vector`() = runTest {
        val payload = "hello world".toByteArray(Charsets.UTF_8)
        val output = ByteArrayOutputStream()

        val (_, hash) = Sha256Checksum.copyAndDigest(
            input = ByteArrayInputStream(payload),
            output = output,
        )

        assertEquals("b94d27b9934d3e08a52e52d7da7dabfac484efe37a5380ee9088f7ace2efcde9", hash)
    }

    @Test
    fun `copyAndDigest propagates CancellationException promptly`() = runTest {
        val blockingFirstChunk = object : InputStream() {
            var reads = 0
            override fun read(): Int = 1
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                reads++
                b[off] = 42
                return 1
            }
        }
        lateinit var parentJob: Job
        var cancelledProperly = false

        parentJob = launch(start = CoroutineStart.LAZY) {
            try {
                Sha256Checksum.copyAndDigest(
                    input = blockingFirstChunk,
                    output = ByteArrayOutputStream(),
                ) {
                    parentJob.cancel(CancellationException("stop mid copy"))
                }
                fail("Expected CancellationException")
            } catch (cancel: CancellationException) {
                cancelledProperly = true
                throw cancel
            }
        }
        parentJob.start()
        parentJob.join()

        assertTrue(cancelledProperly)
    }
}
