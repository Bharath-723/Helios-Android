package com.helios.mobile.data.firestore

import com.helios.mobile.domain.profile.CloudPreferences
import com.helios.mobile.domain.profile.UserProfile

/**
 * Explicit Firestore representation of `users/{uid}` prior to persistence or after snapshot read.
 */
internal data class FirestoreUserProfileDto(
    val uid: String,
    val displayName: String? = null,
    val email: String? = null,
    val photoUrl: String? = null,
    val createdAtEpochMs: Long? = null,
    val updatedAtEpochMs: Long? = null,
) {
    fun toDomain(expectedUid: String): UserProfile? {
        val cleanedUid = uid.trim()
        if (cleanedUid.isEmpty() || cleanedUid != expectedUid) {
            return null
        }
        return UserProfile(
            uid = cleanedUid,
            displayName = displayName?.trim()?.takeIf { it.isNotEmpty() }
                ?.take(CloudPreferences.MAX_DISPLAY_NAME_LENGTH),
            email = email?.trim()?.takeIf { it.isNotEmpty() }
                ?.take(CloudPreferences.MAX_EMAIL_LENGTH),
            photoUrl = photoUrl?.trim()?.takeIf { it.isNotEmpty() }
                ?.take(CloudPreferences.MAX_PHOTO_URL_LENGTH),
            createdAtEpochMs = createdAtEpochMs,
            updatedAtEpochMs = updatedAtEpochMs,
        )
    }

    companion object {
        fun fromRawMap(
            documentId: String,
            raw: Map<String, Any?>,
            extractEpochMs: (Any?) -> Long?,
        ): FirestoreUserProfileDto? {
            val uid = raw["uid"] as? String ?: return null
            if (uid != documentId) return null
            val displayName = raw["displayName"]?.let { it as? String ?: return null }
            val email = raw["email"]?.let { it as? String ?: return null }
            val photoUrl = raw["photoUrl"]?.let { it as? String ?: return null }
            return FirestoreUserProfileDto(
                uid = uid,
                displayName = displayName,
                email = email,
                photoUrl = photoUrl,
                createdAtEpochMs = extractEpochMs(raw["createdAt"]),
                updatedAtEpochMs = extractEpochMs(raw["updatedAt"]),
            )
        }
    }
}

/**
 * Explicit Firestore representation of `users/{uid}/settings/cloud_preferences`.
 */
internal data class FirestoreCloudPreferencesDto(
    val uid: String,
    val cloudEnabled: Boolean,
    val allowCloudProcessing: Boolean,
    val allowUnclassifiedInCloud: Boolean,
    val preferredCloudModelId: String,
    val updatedAtEpochMs: Long? = null,
) {
    fun toDomain(expectedUid: String): CloudPreferences? {
        val cleanedUid = uid.trim()
        if (cleanedUid.isEmpty() || cleanedUid != expectedUid) {
            return null
        }
        return CloudPreferences(
            uid = cleanedUid,
            cloudEnabled = cloudEnabled,
            allowCloudProcessing = allowCloudProcessing,
            allowUnclassifiedInCloud = allowUnclassifiedInCloud,
            preferredCloudModelId = preferredCloudModelId.trim()
                .take(CloudPreferences.MAX_MODEL_ID_LENGTH),
            updatedAtEpochMs = updatedAtEpochMs,
        )
    }

    companion object {
        fun fromRawMap(
            expectedUid: String,
            raw: Map<String, Any?>,
            extractEpochMs: (Any?) -> Long?,
        ): FirestoreCloudPreferencesDto? {
            val uid = raw["uid"] as? String ?: return null
            if (uid != expectedUid) return null
            val cloudEnabled = raw["cloudEnabled"] as? Boolean ?: return null
            val allowCloudProcessing = raw["allowCloudProcessing"] as? Boolean ?: return null
            val allowUnclassified = raw["allowUnclassifiedInCloud"] as? Boolean ?: return null
            val preferredModelId = raw["preferredCloudModelId"] as? String ?: return null
            if (preferredModelId.length > CloudPreferences.MAX_MODEL_ID_LENGTH) return null
            return FirestoreCloudPreferencesDto(
                uid = uid,
                cloudEnabled = cloudEnabled,
                allowCloudProcessing = allowCloudProcessing,
                allowUnclassifiedInCloud = allowUnclassified,
                preferredCloudModelId = preferredModelId,
                updatedAtEpochMs = extractEpochMs(raw["updatedAt"]),
            )
        }
    }
}
