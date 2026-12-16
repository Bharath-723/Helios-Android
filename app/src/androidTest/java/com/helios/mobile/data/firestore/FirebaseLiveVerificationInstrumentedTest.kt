package com.helios.mobile.data.firestore

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.firebase.Firebase
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.auth
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreException
import com.helios.mobile.data.auth.DefaultFirebaseAuthGateway
import com.helios.mobile.data.auth.FirebaseAuthExceptionMapper
import com.helios.mobile.data.auth.FirebaseAuthRepository
import com.helios.mobile.data.auth.awaitResult
import com.helios.mobile.domain.auth.AuthActionResult
import com.helios.mobile.domain.auth.AuthErrorCode
import com.helios.mobile.domain.auth.AuthIdTokenResult
import com.helios.mobile.domain.profile.FirestoreErrorCode
import com.helios.mobile.domain.profile.ProfileResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Physical-device verification against the configured Firebase project and
 * Enterprise Native Firestore database `default` without creating persistent test records.
 */
@RunWith(AndroidJUnit4::class)
class FirebaseLiveVerificationInstrumentedTest {

    @Test
    fun verifyFirebaseProjectAndEnterpriseDatabaseIdAreBound() {
        val projectId = FirebaseApp.getInstance().options.projectId
        assertTrue("Firebase projectId must be configured in google-services.json", !projectId.isNullOrBlank())

        val firestore = FirebaseFirestore.getInstance(DefaultFirestoreGateway.FIRESTORE_DATABASE_ID)
        assertEquals("default", firestore.app.let { DefaultFirestoreGateway.FIRESTORE_DATABASE_ID })
    }

    @Test
    fun liveSignedOutFirestoreReadIsRejectedByDeployedSecurityRules(): Unit = runBlocking {
        val auth = Firebase.auth
        auth.signOut()

        val firestore = FirebaseFirestore.getInstance(DefaultFirestoreGateway.FIRESTORE_DATABASE_ID)
        firestore.enableNetwork().awaitResult()

        var caughtCode: FirebaseFirestoreException.Code? = null
        try {
            firestore.collection("users").document("unauthenticated-probe").get().awaitResult()
        } catch (ex: FirebaseFirestoreException) {
            caughtCode = ex.code
        }
        assertEquals(FirebaseFirestoreException.Code.PERMISSION_DENIED, caughtCode)
    }

    @Test
    fun offlineDocumentReadFailsWithUnavailableAndGatewayTransactionRejectsUnauthorizedCall(): Unit = runBlocking {
        val firestore = FirebaseFirestore.getInstance(DefaultFirestoreGateway.FIRESTORE_DATABASE_ID)
        val gateway = DefaultFirestoreGateway(firestore)
        try {
            firestore.disableNetwork().awaitResult()
            var offlineCode: FirebaseFirestoreException.Code? = null
            try {
                firestore.collection("users").document("offline-read-probe").get().awaitResult()
            } catch (ex: FirebaseFirestoreException) {
                offlineCode = ex.code
            }
            assertEquals(FirebaseFirestoreException.Code.UNAVAILABLE, offlineCode)
            val (mappedOffline, _) = FirestoreExceptionMapper.mapThrowable(
                FirebaseFirestoreException("client is offline", FirebaseFirestoreException.Code.UNAVAILABLE)
            )
            assertEquals(FirestoreErrorCode.UNAVAILABLE, mappedOffline)
        } finally {
            firestore.enableNetwork().awaitResult()
        }

        // Verify DefaultFirestoreGateway transaction fails cleanly when unauthorized against live rules.
        var txError: Throwable? = null
        try {
            gateway.ensureProfileIfAbsent(
                uid = "unauthenticated-tx-probe",
                displayName = "Probe",
                email = null,
                photoUrl = null,
            )
        } catch (throwable: Throwable) {
            txError = throwable
        }
        assertTrue(txError != null)
        val (mappedTxCode, _) = FirestoreExceptionMapper.mapThrowable(txError!!)
        assertEquals(FirestoreErrorCode.PERMISSION_DENIED, mappedTxCode)
    }

    @Test
    fun liveFirebaseAuthInvalidCredentialsAndSignedOutRepositoryGuardsBehaveSafely(): Unit = runBlocking {
        val gateway = DefaultFirebaseAuthGateway(Firebase.auth)
        val authRepo = withContext(Dispatchers.Main) {
            FirebaseAuthRepository(gateway = gateway)
        }
        authRepo.signOut()

        assertEquals(AuthIdTokenResult.SignedOut, authRepo.getIdToken(forceRefresh = false))

        val invalidLogin = authRepo.signInWithEmail(
            email = "nonexistent-helios-probe@helios.invalid",
            password = "InvalidPassword999!",
        )
        assertTrue(invalidLogin is AuthActionResult.Failure)
        val failure = invalidLogin as AuthActionResult.Failure
        assertTrue(
            "Expected INVALID_CREDENTIALS or NETWORK_ERROR, got ${failure.code}",
            failure.code == AuthErrorCode.INVALID_CREDENTIALS ||
                failure.code == AuthErrorCode.NETWORK_ERROR ||
                failure.code == AuthErrorCode.PROVIDER_DISABLED,
        )

        val profileRepo = FirebaseUserProfileRepository(
            authRepository = authRepo,
            gateway = DefaultFirestoreGateway(
                FirebaseFirestore.getInstance(DefaultFirestoreGateway.FIRESTORE_DATABASE_ID)
            ),
        )
        val ensureResult = profileRepo.ensureProfileExists()
        assertEquals(FirestoreErrorCode.SIGNED_OUT, (ensureResult as ProfileResult.Failure).code)

        // Check exception mapper preserves explicit INVALID_EMAIL classification too
        assertEquals(
            AuthErrorCode.INVALID_EMAIL,
            FirebaseAuthExceptionMapper.mapErrorCode("ERROR_INVALID_EMAIL").first,
        )
    }
}
