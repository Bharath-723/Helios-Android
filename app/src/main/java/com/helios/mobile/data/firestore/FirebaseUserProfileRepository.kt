package com.helios.mobile.data.firestore

import com.helios.mobile.domain.auth.AuthRepository
import com.helios.mobile.domain.auth.AuthUser
import com.helios.mobile.domain.profile.CloudPreferences
import com.helios.mobile.domain.profile.FirestoreErrorCode
import com.helios.mobile.domain.profile.ProfileResult
import com.helios.mobile.domain.profile.UserProfile
import com.helios.mobile.domain.profile.UserProfileRepository
import kotlinx.coroutines.CancellationException

/**
 * Owner-scoped [UserProfileRepository] backed by Enterprise Cloud Firestore (`default`).
 *
 * Security & privacy guarantees:
 * - Always resolves the active UID exclusively from [AuthRepository.currentUser].
 * - Never accepts or reads arbitrary user IDs from UI parameters.
 * - Uses atomic create-if-absent semantics for `users/{uid}` so session restoration never
 *   overwrites existing profile data or `createdAt`.
 * - Returns fail-closed defaults for missing `cloud_preferences` without auto-persisting them.
 * - Never logs emails, display names, photo URLs, tokens, or chat content.
 */
internal class FirebaseUserProfileRepository(
    private val authRepository: AuthRepository,
    private val gateway: FirestoreGateway,
    private val mapError: (Throwable) -> Pair<FirestoreErrorCode, String> = FirestoreExceptionMapper::mapThrowable,
) : UserProfileRepository {

    override suspend fun ensureProfileExists(): ProfileResult<UserProfile> {
        val user = authenticatedUserOrNull()
            ?: return ProfileResult.Failure(
                message = SIGNED_OUT_MESSAGE,
                code = FirestoreErrorCode.SIGNED_OUT,
            )

        return try {
            val dto = gateway.ensureProfileIfAbsent(
                uid = user.uid,
                displayName = normalizeOptionalString(
                    user.displayName,
                    CloudPreferences.MAX_DISPLAY_NAME_LENGTH,
                ),
                email = normalizeOptionalString(user.email, CloudPreferences.MAX_EMAIL_LENGTH),
                photoUrl = normalizeOptionalString(user.photoUrl, CloudPreferences.MAX_PHOTO_URL_LENGTH),
            )
            val domain = dto.toDomain(user.uid)
                ?: return ProfileResult.Failure(
                    message = "Firestore profile UID did not match the authenticated user.",
                    code = FirestoreErrorCode.INVALID_DATA,
                )
            ProfileResult.Success(domain)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (throwable: Throwable) {
            val (code, message) = mapError(throwable)
            ProfileResult.Failure(message = message, code = code)
        }
    }

    override suspend fun getProfile(): ProfileResult<UserProfile?> {
        val user = authenticatedUserOrNull()
            ?: return ProfileResult.Failure(
                message = SIGNED_OUT_MESSAGE,
                code = FirestoreErrorCode.SIGNED_OUT,
            )

        return try {
            val dto = gateway.getProfile(user.uid) ?: return ProfileResult.Success(null)
            val domain = dto.toDomain(user.uid)
                ?: return ProfileResult.Failure(
                    message = "Firestore profile UID did not match the authenticated user.",
                    code = FirestoreErrorCode.INVALID_DATA,
                )
            ProfileResult.Success(domain)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (throwable: Throwable) {
            val (code, message) = mapError(throwable)
            ProfileResult.Failure(message = message, code = code)
        }
    }

    override suspend fun updateProfile(
        displayName: String?,
        photoUrl: String?,
    ): ProfileResult<UserProfile> {
        val user = authenticatedUserOrNull()
            ?: return ProfileResult.Failure(
                message = SIGNED_OUT_MESSAGE,
                code = FirestoreErrorCode.SIGNED_OUT,
            )

        val cleanedDisplayName = displayName?.trim()?.takeIf { it.isNotEmpty() }
        if (cleanedDisplayName != null && cleanedDisplayName.length > CloudPreferences.MAX_DISPLAY_NAME_LENGTH) {
            return ProfileResult.Failure(
                message = "Display name cannot exceed ${CloudPreferences.MAX_DISPLAY_NAME_LENGTH} characters.",
                code = FirestoreErrorCode.INVALID_DATA,
            )
        }
        val cleanedPhotoUrl = photoUrl?.trim()?.takeIf { it.isNotEmpty() }
        if (cleanedPhotoUrl != null && cleanedPhotoUrl.length > CloudPreferences.MAX_PHOTO_URL_LENGTH) {
            return ProfileResult.Failure(
                message = "Photo URL cannot exceed ${CloudPreferences.MAX_PHOTO_URL_LENGTH} characters.",
                code = FirestoreErrorCode.INVALID_DATA,
            )
        }

        return try {
            gateway.ensureProfileIfAbsent(
                uid = user.uid,
                displayName = normalizeOptionalString(
                    user.displayName,
                    CloudPreferences.MAX_DISPLAY_NAME_LENGTH,
                ),
                email = normalizeOptionalString(user.email, CloudPreferences.MAX_EMAIL_LENGTH),
                photoUrl = normalizeOptionalString(user.photoUrl, CloudPreferences.MAX_PHOTO_URL_LENGTH),
            )
            val updatedDto = gateway.updateProfileFields(
                uid = user.uid,
                displayName = cleanedDisplayName,
                photoUrl = cleanedPhotoUrl,
            )
            val domain = updatedDto.toDomain(user.uid)
                ?: return ProfileResult.Failure(
                    message = "Updated Firestore profile UID did not match the authenticated user.",
                    code = FirestoreErrorCode.INVALID_DATA,
                )
            ProfileResult.Success(domain)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (throwable: Throwable) {
            val (code, message) = mapError(throwable)
            ProfileResult.Failure(message = message, code = code)
        }
    }

    override suspend fun getCloudPreferences(): ProfileResult<CloudPreferences> {
        val user = authenticatedUserOrNull()
            ?: return ProfileResult.Failure(
                message = SIGNED_OUT_MESSAGE,
                code = FirestoreErrorCode.SIGNED_OUT,
            )

        return try {
            val dto = gateway.getCloudPreferences(user.uid)
                ?: return ProfileResult.Success(CloudPreferences.defaults(uid = user.uid))
            val domain = dto.toDomain(user.uid)
                ?: return ProfileResult.Failure(
                    message = "Stored cloud preferences UID did not match the authenticated user.",
                    code = FirestoreErrorCode.INVALID_DATA,
                )
            ProfileResult.Success(domain)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (throwable: Throwable) {
            val (code, message) = mapError(throwable)
            ProfileResult.Failure(message = message, code = code)
        }
    }

    override suspend fun saveCloudPreferences(
        cloudEnabled: Boolean,
        allowCloudProcessing: Boolean,
        allowUnclassifiedInCloud: Boolean,
        preferredCloudModelId: String,
    ): ProfileResult<CloudPreferences> {
        val user = authenticatedUserOrNull()
            ?: return ProfileResult.Failure(
                message = SIGNED_OUT_MESSAGE,
                code = FirestoreErrorCode.SIGNED_OUT,
            )

        val cleanedModelId = preferredCloudModelId.trim()
        if (cleanedModelId.length > CloudPreferences.MAX_MODEL_ID_LENGTH) {
            return ProfileResult.Failure(
                message = "Preferred cloud model ID cannot exceed ${CloudPreferences.MAX_MODEL_ID_LENGTH} characters.",
                code = FirestoreErrorCode.INVALID_DATA,
            )
        }

        return try {
            val savedDto = gateway.saveCloudPreferences(
                uid = user.uid,
                cloudEnabled = cloudEnabled,
                allowCloudProcessing = allowCloudProcessing,
                allowUnclassifiedInCloud = allowUnclassifiedInCloud,
                preferredCloudModelId = cleanedModelId,
            )
            val domain = savedDto.toDomain(user.uid)
                ?: return ProfileResult.Failure(
                    message = "Saved cloud preferences UID did not match the authenticated user.",
                    code = FirestoreErrorCode.INVALID_DATA,
                )
            ProfileResult.Success(domain)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (throwable: Throwable) {
            val (code, message) = mapError(throwable)
            ProfileResult.Failure(message = message, code = code)
        }
    }

    private fun authenticatedUserOrNull(): AuthUser? =
        authRepository.currentUser()?.takeIf { it.uid.isNotBlank() }

    private fun normalizeOptionalString(raw: String?, maxLength: Int): String? =
        raw?.trim()?.takeIf { it.isNotEmpty() }?.take(maxLength)

    companion object {
        private const val SIGNED_OUT_MESSAGE = "Sign in with Firebase to access your cloud profile and preferences."
    }
}
