package com.helios.mobile.data.firestore

import com.helios.mobile.domain.profile.CloudPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FirestoreDtosTest {

    @Test
    fun `profile DTO maps valid snapshot and rejects document-id or field mismatches`() {
        val rawValid = mapOf(
            "uid" to "uid-1",
            "displayName" to "Alice",
            "email" to "alice@helios.ai",
            "photoUrl" to "https://example.com/a.png",
            "createdAt" to 1_700_000_000_000L,
            "updatedAt" to 1_700_000_005_000L,
        )
        val dto = FirestoreUserProfileDto.fromRawMap(
            documentId = "uid-1",
            raw = rawValid,
            extractEpochMs = { it as? Long },
        )
        assertNotNull(dto)
        val domain = dto!!.toDomain("uid-1")
        assertNotNull(domain)
        assertEquals("uid-1", domain!!.uid)
        assertEquals("Alice", domain.displayName)
        assertEquals("alice@helios.ai", domain.email)
        assertFalse(domain.toString().contains("alice@helios.ai"))
        assertFalse(domain.toString().contains("Alice"))

        // Document ID != field uid must fail cleanly
        assertNull(
            FirestoreUserProfileDto.fromRawMap(
                documentId = "uid-other",
                raw = rawValid,
                extractEpochMs = { it as? Long },
            )
        )

        // Wrong field type must fail cleanly
        assertNull(
            FirestoreUserProfileDto.fromRawMap(
                documentId = "uid-1",
                raw = rawValid + ("displayName" to 123),
                extractEpochMs = { it as? Long },
            )
        )
    }

    @Test
    fun `preferences DTO maps valid snapshot rejects excessive model id or missing booleans`() {
        val rawPrefs = mapOf(
            "uid" to "uid-1",
            "cloudEnabled" to false,
            "allowCloudProcessing" to false,
            "allowUnclassifiedInCloud" to false,
            "preferredCloudModelId" to "gemini-3.5-flash-lite",
            "updatedAt" to 1_700_000_010_000L,
        )
        val dto = FirestoreCloudPreferencesDto.fromRawMap(
            expectedUid = "uid-1",
            raw = rawPrefs,
            extractEpochMs = { it as? Long },
        )
        assertNotNull(dto)
        val domain = dto!!.toDomain("uid-1")
        assertNotNull(domain)
        assertFalse(domain!!.cloudEnabled)
        assertFalse(domain.allowCloudProcessing)
        assertFalse(domain.allowUnclassifiedInCloud)
        assertEquals("gemini-3.5-flash-lite", domain.preferredCloudModelId)

        // Missing required boolean -> null
        assertNull(
            FirestoreCloudPreferencesDto.fromRawMap(
                expectedUid = "uid-1",
                raw = rawPrefs - "allowCloudProcessing",
                extractEpochMs = { it as? Long },
            )
        )

        // Model ID exceeding 100 chars -> null
        assertNull(
            FirestoreCloudPreferencesDto.fromRawMap(
                expectedUid = "uid-1",
                raw = rawPrefs + ("preferredCloudModelId" to "x".repeat(CloudPreferences.MAX_MODEL_ID_LENGTH + 1)),
                extractEpochMs = { it as? Long },
            )
        )

        // Fail-closed defaults keep cloud disabled
        val defaults = CloudPreferences.defaults("uid-1")
        assertFalse(defaults.cloudEnabled)
        assertFalse(defaults.allowCloudProcessing)
        assertFalse(defaults.allowUnclassifiedInCloud)
        assertTrue(defaults.preferredCloudModelId.isEmpty())
    }
}
