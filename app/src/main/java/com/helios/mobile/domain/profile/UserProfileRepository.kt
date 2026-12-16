package com.helios.mobile.domain.profile

/**
 * Repository managing owner-scoped user profiles (`users/{uid}`) and cloud preferences
 * (`users/{uid}/settings/cloud_preferences`) for the signed-in Firebase user.
 */
interface UserProfileRepository {
    /**
     * Atomically creates `users/{uid}` if absent using fields from the signed-in Firebase user.
     * Must never overwrite existing profile data during session restoration.
     */
    suspend fun ensureProfileExists(): ProfileResult<UserProfile>

    suspend fun getProfile(): ProfileResult<UserProfile?>

    suspend fun updateProfile(
        displayName: String?,
        photoUrl: String?,
    ): ProfileResult<UserProfile>

    /**
     * Fetches `users/{uid}/settings/cloud_preferences`.
     * Missing remote documents return fail-closed [CloudPreferences.defaults] without writing.
     */
    suspend fun getCloudPreferences(): ProfileResult<CloudPreferences>

    /**
     * Persists explicit user-chosen cloud preferences for the currently authenticated user.
     */
    suspend fun saveCloudPreferences(
        cloudEnabled: Boolean,
        allowCloudProcessing: Boolean,
        allowUnclassifiedInCloud: Boolean,
        preferredCloudModelId: String,
    ): ProfileResult<CloudPreferences>
}
