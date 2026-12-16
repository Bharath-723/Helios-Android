package com.helios.mobile.data.firestore

import com.google.firebase.Timestamp
import com.google.firebase.firestore.DocumentReference
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreException
import com.helios.mobile.data.auth.awaitResult
import com.helios.mobile.domain.profile.FirestoreErrorCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout

/**
 * Isolates Android Firebase Firestore SDK calls targeting Enterprise Native database `default`
 * so [FirebaseUserProfileRepository] can be unit tested deterministically on the JVM.
 */
internal interface FirestoreGateway {
    suspend fun ensureProfileIfAbsent(
        uid: String,
        displayName: String?,
        email: String?,
        photoUrl: String?,
    ): FirestoreUserProfileDto

    suspend fun getProfile(uid: String): FirestoreUserProfileDto?

    suspend fun updateProfileFields(
        uid: String,
        displayName: String?,
        photoUrl: String?,
    ): FirestoreUserProfileDto

    suspend fun getCloudPreferences(uid: String): FirestoreCloudPreferencesDto?

    suspend fun saveCloudPreferences(
        uid: String,
        cloudEnabled: Boolean,
        allowCloudProcessing: Boolean,
        allowUnclassifiedInCloud: Boolean,
        preferredCloudModelId: String,
    ): FirestoreCloudPreferencesDto
}

internal class DefaultFirestoreGateway(
    private val firestore: FirebaseFirestore,
) : FirestoreGateway {

    private fun profileRef(uid: String): DocumentReference =
        firestore.collection(USERS_COLLECTION).document(uid)

    private fun cloudPreferencesRef(uid: String): DocumentReference =
        profileRef(uid).collection(SETTINGS_SUBCOLLECTION).document(CLOUD_PREFERENCES_DOC_ID)

    override suspend fun ensureProfileIfAbsent(
        uid: String,
        displayName: String?,
        email: String?,
        photoUrl: String?,
    ): FirestoreUserProfileDto {
        val docRef = profileRef(uid)
        val snapshot = withTimeout(FIRESTORE_OPERATION_TIMEOUT_MS) {
            firestore.runTransaction { transaction ->
                val existing = transaction.get(docRef)
                if (!existing.exists()) {
                    val payload = buildMap<String, Any?> {
                        put("uid", uid)
                        put("displayName", displayName)
                        put("email", email)
                        put("photoUrl", photoUrl)
                        put("createdAt", FieldValue.serverTimestamp())
                        put("updatedAt", FieldValue.serverTimestamp())
                    }
                    transaction.set(docRef, payload)
                }
                existing
            }.awaitResult()
        }

        // If the transaction just created the document, read back the resolved snapshot.
        val finalSnapshot = if (snapshot.exists()) {
            snapshot
        } else {
            withTimeout(FIRESTORE_OPERATION_TIMEOUT_MS) { docRef.get().awaitResult() }
        }
        return finalSnapshot.toProfileDtoOrThrow(uid)
    }

    override suspend fun getProfile(uid: String): FirestoreUserProfileDto? {
        val snapshot = withTimeout(FIRESTORE_OPERATION_TIMEOUT_MS) {
            profileRef(uid).get().awaitResult()
        }
        if (!snapshot.exists()) return null
        return snapshot.toProfileDtoOrThrow(uid)
    }

    override suspend fun updateProfileFields(
        uid: String,
        displayName: String?,
        photoUrl: String?,
    ): FirestoreUserProfileDto {
        val docRef = profileRef(uid)
        val updates = mapOf(
            "displayName" to displayName,
            "photoUrl" to photoUrl,
            "updatedAt" to FieldValue.serverTimestamp(),
        )
        withTimeout(FIRESTORE_OPERATION_TIMEOUT_MS) {
            docRef.update(updates).awaitResult()
        }
        val updated = withTimeout(FIRESTORE_OPERATION_TIMEOUT_MS) {
            docRef.get().awaitResult()
        }
        return updated.toProfileDtoOrThrow(uid)
    }

    override suspend fun getCloudPreferences(uid: String): FirestoreCloudPreferencesDto? {
        val snapshot = withTimeout(FIRESTORE_OPERATION_TIMEOUT_MS) {
            cloudPreferencesRef(uid).get().awaitResult()
        }
        if (!snapshot.exists()) return null
        return snapshot.toCloudPreferencesDtoOrThrow(uid)
    }

    override suspend fun saveCloudPreferences(
        uid: String,
        cloudEnabled: Boolean,
        allowCloudProcessing: Boolean,
        allowUnclassifiedInCloud: Boolean,
        preferredCloudModelId: String,
    ): FirestoreCloudPreferencesDto {
        val docRef = cloudPreferencesRef(uid)
        val payload = mapOf(
            "uid" to uid,
            "cloudEnabled" to cloudEnabled,
            "allowCloudProcessing" to allowCloudProcessing,
            "allowUnclassifiedInCloud" to allowUnclassifiedInCloud,
            "preferredCloudModelId" to preferredCloudModelId,
            "updatedAt" to FieldValue.serverTimestamp(),
        )
        withTimeout(FIRESTORE_OPERATION_TIMEOUT_MS) {
            docRef.set(payload).awaitResult()
        }
        val saved = withTimeout(FIRESTORE_OPERATION_TIMEOUT_MS) {
            docRef.get().awaitResult()
        }
        return saved.toCloudPreferencesDtoOrThrow(uid)
    }

    private fun DocumentSnapshot.toProfileDtoOrThrow(expectedUid: String): FirestoreUserProfileDto {
        val dataMap = data ?: throw MalformedFirestoreDocumentException("User profile snapshot has no data.")
        return FirestoreUserProfileDto.fromRawMap(
            documentId = id,
            raw = dataMap,
            extractEpochMs = ::extractTimestampMillis,
        ) ?: throw MalformedFirestoreDocumentException("User profile data failed schema validation.")
            .also { check(expectedUid.isNotBlank()) }
    }

    private fun DocumentSnapshot.toCloudPreferencesDtoOrThrow(expectedUid: String): FirestoreCloudPreferencesDto {
        val dataMap = data ?: throw MalformedFirestoreDocumentException("Cloud preferences snapshot has no data.")
        return FirestoreCloudPreferencesDto.fromRawMap(
            expectedUid = expectedUid,
            raw = dataMap,
            extractEpochMs = ::extractTimestampMillis,
        ) ?: throw MalformedFirestoreDocumentException("Cloud preferences data failed schema validation.")
    }

    private fun extractTimestampMillis(value: Any?): Long? = when (value) {
        is Timestamp -> value.toDate().time
        is java.util.Date -> value.time
        is Long -> value
        else -> null
    }

    companion object {
        const val FIRESTORE_DATABASE_ID = "default"
        const val USERS_COLLECTION = "users"
        const val SETTINGS_SUBCOLLECTION = "settings"
        const val CLOUD_PREFERENCES_DOC_ID = "cloud_preferences"
        private const val FIRESTORE_OPERATION_TIMEOUT_MS = 10_000L
    }
}

internal class MalformedFirestoreDocumentException(message: String) : RuntimeException(message)

internal object FirestoreExceptionMapper {
    fun mapThrowable(throwable: Throwable): Pair<FirestoreErrorCode, String> {
        if (throwable is TimeoutCancellationException) {
            return FirestoreErrorCode.TIMEOUT to
                "Cloud Firestore operation timed out or device is offline."
        }
        if (throwable is CancellationException) throw throwable
        if (throwable is MalformedFirestoreDocumentException) {
            return FirestoreErrorCode.INVALID_DATA to
                (throwable.message ?: "Stored Firestore document has an invalid format.")
        }
        if (throwable is FirebaseFirestoreException) {
            return when (throwable.code) {
                FirebaseFirestoreException.Code.PERMISSION_DENIED ->
                    FirestoreErrorCode.PERMISSION_DENIED to
                        "Permission denied accessing Firestore user data."

                FirebaseFirestoreException.Code.UNAVAILABLE ->
                    FirestoreErrorCode.UNAVAILABLE to
                        "Cloud Firestore is currently unavailable or offline."

                FirebaseFirestoreException.Code.DEADLINE_EXCEEDED ->
                    FirestoreErrorCode.TIMEOUT to
                        "Cloud Firestore request timed out. Please try again."

                FirebaseFirestoreException.Code.NOT_FOUND ->
                    FirestoreErrorCode.NOT_FOUND to
                        "Requested Firestore document does not exist."

                FirebaseFirestoreException.Code.INVALID_ARGUMENT,
                FirebaseFirestoreException.Code.FAILED_PRECONDITION ->
                    FirestoreErrorCode.INVALID_DATA to
                        "Firestore rejected the document fields or preconditions."

                FirebaseFirestoreException.Code.UNAUTHENTICATED ->
                    FirestoreErrorCode.SIGNED_OUT to
                        "Authentication expired. Please sign in again."

                else ->
                    FirestoreErrorCode.UNKNOWN to
                        "Cloud Firestore operation failed (${throwable.code.name})."
            }
        }
        val normalized = throwable.message.orEmpty().lowercase()
        return when {
            normalized.contains("permission_denied") || normalized.contains("permission denied") ->
                FirestoreErrorCode.PERMISSION_DENIED to "Permission denied accessing Firestore user data."
            normalized.contains("unavailable") || normalized.contains("offline") ->
                FirestoreErrorCode.UNAVAILABLE to "Cloud Firestore is currently unavailable or offline."
            normalized.contains("timeout") || normalized.contains("deadline") ->
                FirestoreErrorCode.TIMEOUT to "Cloud Firestore request timed out."
            else ->
                FirestoreErrorCode.UNKNOWN to "Unexpected Cloud Firestore error."
        }
    }
}
