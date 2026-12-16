package com.helios.mobile.data.auth

import com.google.firebase.auth.EmailAuthProvider
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.FirebaseUser
import com.google.firebase.auth.GoogleAuthProvider
import com.google.firebase.auth.UserProfileChangeRequest
import com.helios.mobile.domain.auth.AuthProviderId
import com.helios.mobile.domain.auth.AuthUser
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow

/**
 * Raw ID token string and UNIX epoch expiration seconds returned by Firebase Auth.
 */
internal data class RawFirebaseIdToken(
    val token: String,
    val expirationEpochSeconds: Long,
) {
    override fun toString(): String =
        "RawFirebaseIdToken(token=[REDACTED], expirationEpochSeconds=$expirationEpochSeconds)"
}

/**
 * Thin wrapper around [FirebaseAuth] isolating Android Play Services / Firebase SDK calls so
 * [FirebaseAuthRepository] can be tested deterministically on the JVM.
 */
internal interface FirebaseAuthGateway {
    fun currentUser(): AuthUser?

    fun observeAuthUser(): Flow<AuthUser?>

    suspend fun createUserWithEmailAndPassword(
        email: String,
        password: String,
        displayName: String?,
    ): AuthUser

    suspend fun signInWithEmailAndPassword(
        email: String,
        password: String,
    ): AuthUser

    suspend fun sendPasswordResetEmail(email: String)

    suspend fun signInWithGoogleIdToken(idToken: String): AuthUser

    suspend fun reauthenticateWithEmail(password: String)

    suspend fun linkWithGoogleIdToken(idToken: String): AuthUser

    suspend fun getIdToken(forceRefresh: Boolean): RawFirebaseIdToken?

    fun signOut()
}

internal class DefaultFirebaseAuthGateway(
    private val firebaseAuth: FirebaseAuth,
) : FirebaseAuthGateway {

    override fun currentUser(): AuthUser? = firebaseAuth.currentUser?.toDomainUser()

    override fun observeAuthUser(): Flow<AuthUser?> = callbackFlow {
        val listener = FirebaseAuth.AuthStateListener { auth ->
            trySend(auth.currentUser?.toDomainUser())
        }
        firebaseAuth.addAuthStateListener(listener)
        trySend(firebaseAuth.currentUser?.toDomainUser())
        awaitClose {
            firebaseAuth.removeAuthStateListener(listener)
        }
    }

    override suspend fun createUserWithEmailAndPassword(
        email: String,
        password: String,
        displayName: String?,
    ): AuthUser {
        val result = firebaseAuth.createUserWithEmailAndPassword(email, password).awaitResult()
        val firebaseUser = result.user ?: firebaseAuth.currentUser
            ?: error("Firebase created account without returning a current user.")

        val cleanedDisplayName = displayName?.trim()?.takeIf { it.isNotEmpty() }
        if (cleanedDisplayName != null) {
            try {
                val request = UserProfileChangeRequest.Builder()
                    .setDisplayName(cleanedDisplayName)
                    .build()
                firebaseUser.updateProfile(request).awaitResult()
                firebaseUser.reload().awaitResult()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Account creation succeeded; displayName can still be returned locally or updated later.
            }
        }
        return (firebaseAuth.currentUser ?: firebaseUser).toDomainUser()
            .let { mapped ->
                if (mapped.displayName.isNullOrBlank() && cleanedDisplayName != null) {
                    mapped.copy(displayName = cleanedDisplayName)
                } else {
                    mapped
                }
            }
    }

    override suspend fun signInWithEmailAndPassword(
        email: String,
        password: String,
    ): AuthUser {
        val result = firebaseAuth.signInWithEmailAndPassword(email, password).awaitResult()
        val firebaseUser = result.user ?: firebaseAuth.currentUser
            ?: error("Firebase sign-in succeeded without returning a current user.")
        return firebaseUser.toDomainUser()
    }

    override suspend fun sendPasswordResetEmail(email: String) {
        firebaseAuth.sendPasswordResetEmail(email).awaitResult()
    }

    override suspend fun signInWithGoogleIdToken(idToken: String): AuthUser {
        val credential = GoogleAuthProvider.getCredential(idToken, null)
        val result = firebaseAuth.signInWithCredential(credential).awaitResult()
        val firebaseUser = result.user ?: firebaseAuth.currentUser
            ?: error("Firebase Google sign-in succeeded without returning a current user.")
        return firebaseUser.toDomainUser()
    }

    override suspend fun reauthenticateWithEmail(password: String) {
        val user = firebaseAuth.currentUser
            ?: throw IllegalStateException("No authenticated user session available for reauthentication.")
        val email = user.email
            ?: throw IllegalStateException("Authenticated user does not have an email address for password reauthentication.")
        val credential = EmailAuthProvider.getCredential(email, password)
        user.reauthenticate(credential).awaitResult()
    }

    override suspend fun linkWithGoogleIdToken(idToken: String): AuthUser {
        val user = firebaseAuth.currentUser
            ?: throw IllegalStateException("Must be signed in before linking a Google account.")
        val credential = GoogleAuthProvider.getCredential(idToken, null)
        val result = user.linkWithCredential(credential).awaitResult()
        val updated = result.user ?: firebaseAuth.currentUser ?: user
        return updated.toDomainUser()
    }

    override suspend fun getIdToken(forceRefresh: Boolean): RawFirebaseIdToken? {
        val user = firebaseAuth.currentUser ?: return null
        val tokenResult = user.getIdToken(forceRefresh).awaitResult()
        val rawToken = tokenResult.token
            ?: throw IllegalStateException("Firebase Auth returned a null ID token.")
        return RawFirebaseIdToken(
            token = rawToken,
            expirationEpochSeconds = tokenResult.expirationTimestamp,
        )
    }

    override fun signOut() {
        firebaseAuth.signOut()
    }
}

internal fun FirebaseUser.toDomainUser(): AuthUser {
    val providerIds = providerData
        .map { it.providerId }
        .filter { it != "firebase" }
        .map { AuthProviderId.fromRaw(it) }
        .toSet()

    return AuthUser(
        uid = uid,
        email = email,
        displayName = displayName,
        photoUrl = photoUrl?.toString(),
        isEmailVerified = isEmailVerified,
        providers = providerIds,
    )
}
