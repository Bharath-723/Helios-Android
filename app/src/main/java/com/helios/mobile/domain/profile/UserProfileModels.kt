package com.helios.mobile.domain.profile

import androidx.compose.runtime.Immutable

/**
 * Owner-scoped user profile stored at `users/{uid}` in Cloud Firestore (`default` database).
 * [toString] redacts personal details (`displayName`, `email`, `photoUrl`) so profile PII
 * cannot accidentally leak into diagnostics or logs.
 */
@Immutable
data class UserProfile(
    val uid: String,
    val displayName: String? = null,
    val email: String? = null,
    val photoUrl: String? = null,
    val createdAtEpochMs: Long? = null,
    val updatedAtEpochMs: Long? = null,
) {
    override fun toString(): String =
        "UserProfile(uid=[REDACTED], hasDisplayName=${!displayName.isNullOrBlank()}, " +
            "hasEmail=${!email.isNullOrBlank()}, createdAtEpochMs=$createdAtEpochMs, updatedAtEpochMs=$updatedAtEpochMs)"
}

/**
 * Owner-scoped cloud preference flags stored at `users/{uid}/settings/cloud_preferences`.
 *
 * Security & privacy invariants:
 * - Fail-closed defaults keep [cloudEnabled], [allowCloudProcessing], and
 *   [allowUnclassifiedInCloud] set to `false` when no remote preferences exist.
 * - Never stores device-local `baseUrl`, Firebase ID tokens, Gemini keys, or chat history.
 */
@Immutable
data class CloudPreferences(
    val uid: String = "",
    val cloudEnabled: Boolean = false,
    val allowCloudProcessing: Boolean = false,
    val allowUnclassifiedInCloud: Boolean = false,
    val preferredCloudModelId: String = "",
    val updatedAtEpochMs: Long? = null,
) {
    override fun toString(): String =
        "CloudPreferences(cloudEnabled=$cloudEnabled, allowCloudProcessing=$allowCloudProcessing, " +
            "allowUnclassifiedInCloud=$allowUnclassifiedInCloud, updatedAtEpochMs=$updatedAtEpochMs)"

    companion object {
        const val MAX_DISPLAY_NAME_LENGTH = 100
        const val MAX_EMAIL_LENGTH = 254
        const val MAX_PHOTO_URL_LENGTH = 1_024
        const val MAX_MODEL_ID_LENGTH = 100

        fun defaults(uid: String = ""): CloudPreferences = CloudPreferences(
            uid = uid,
            cloudEnabled = false,
            allowCloudProcessing = false,
            allowUnclassifiedInCloud = false,
            preferredCloudModelId = "",
            updatedAtEpochMs = null,
        )
    }
}

/**
 * Structured error codes mapped from Firestore SDK exceptions and repository guards.
 */
@Immutable
enum class FirestoreErrorCode {
    SIGNED_OUT,
    PERMISSION_DENIED,
    UNAVAILABLE,
    TIMEOUT,
    NOT_FOUND,
    INVALID_DATA,
    UNKNOWN,
}

/**
 * Typed operation result returned by [UserProfileRepository].
 */
sealed interface ProfileResult<out T> {
    data class Success<T>(val data: T) : ProfileResult<T>
    data class Failure(
        val message: String,
        val code: FirestoreErrorCode,
    ) : ProfileResult<Nothing>
}
