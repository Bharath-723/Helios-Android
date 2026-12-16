package com.helios.mobile.data.auth

import com.helios.mobile.domain.auth.AuthActionResult
import com.helios.mobile.domain.auth.AuthErrorCode
import com.helios.mobile.domain.auth.AuthIdTokenResult
import com.helios.mobile.domain.auth.AuthProviderId
import com.helios.mobile.domain.auth.AuthState
import com.helios.mobile.domain.auth.AuthUser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class FirebaseAuthRepositoryTest {

    private val testDispatcher = UnconfinedTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `initial persisted session is restored automatically on startup`() = runTest(testDispatcher) {
        val restoredUser = AuthUser(
            uid = "uid-restored-1",
            email = "restored@helios.ai",
            displayName = "Restored User",
            providers = setOf(AuthProviderId.PASSWORD),
        )
        val gateway = FakeFirebaseAuthGateway(initialUser = restoredUser)
        val repository = FirebaseAuthRepository(
            gateway = gateway,
            scope = TestScope(testDispatcher),
        )

        assertEquals(AuthState.Authenticated(restoredUser), repository.authState.value)
        assertEquals(restoredUser, repository.currentUser())
    }

    @Test
    fun `email registration creates authenticated session and rejects weak passwords locally`() = runTest(testDispatcher) {
        val gateway = FakeFirebaseAuthGateway()
        val repository = FirebaseAuthRepository(gateway = gateway, scope = TestScope(testDispatcher))

        val weakResult = repository.signUpWithEmail("user@helios.ai", "123", "User")
        assertTrue(weakResult is AuthActionResult.Failure)
        assertEquals(AuthErrorCode.WEAK_PASSWORD, (weakResult as AuthActionResult.Failure).code)
        assertFalse(gateway.createAccountCalled)

        val okResult = repository.signUpWithEmail("  user@helios.ai ", "SecretPass123", "Helios Learner")
        assertTrue(okResult is AuthActionResult.Success)
        val created = (okResult as AuthActionResult.Success).data
        assertEquals("user@helios.ai", created.email)
        assertEquals("Helios Learner", created.displayName)
        assertEquals(AuthState.Authenticated(created), repository.authState.value)
        assertFalse(repository.authState.value.toString().contains("SecretPass123"))
    }

    @Test
    fun `email login and password reset and sign out update authState deterministically`() = runTest(testDispatcher) {
        val gateway = FakeFirebaseAuthGateway()
        val repository = FirebaseAuthRepository(gateway = gateway, scope = TestScope(testDispatcher))

        val resetBadEmail = repository.sendPasswordReset("not-an-email")
        assertEquals(AuthErrorCode.INVALID_EMAIL, (resetBadEmail as AuthActionResult.Failure).code)

        val resetOk = repository.sendPasswordReset("alice@helios.ai")
        assertTrue(resetOk is AuthActionResult.Success)
        assertEquals("alice@helios.ai", gateway.lastPasswordResetEmail)

        val loginResult = repository.signInWithEmail("alice@helios.ai", "GoodPassword1!")
        assertTrue(loginResult is AuthActionResult.Success)
        assertTrue(repository.authState.value is AuthState.Authenticated)

        repository.signOut()
        assertEquals(AuthState.Unauthenticated, repository.authState.value)
        assertNull(repository.currentUser())
    }

    @Test
    fun `google sign in collision does not auto link and requires explicit linking`() = runTest(testDispatcher) {
        val gateway = FakeFirebaseAuthGateway(
            googleSignInErrorCode = "ERROR_ACCOUNT_EXISTS_WITH_DIFFERENT_CREDENTIAL"
        )
        val repository = FirebaseAuthRepository(
            gateway = gateway,
            scope = TestScope(testDispatcher),
            mapError = { err ->
                val code = (err as? FakeFirebaseError)?.code ?: "UNKNOWN"
                FirebaseAuthExceptionMapper.mapErrorCode(code, err.message.orEmpty())
            },
        )

        val collisionResult = repository.signInWithGoogleIdToken("fake-google-id-token")
        assertTrue(collisionResult is AuthActionResult.Failure)
        assertEquals(
            AuthErrorCode.ACCOUNT_COLLISION_REQUIRES_LINKING,
            (collisionResult as AuthActionResult.Failure).code,
        )
        assertNull(repository.currentUser())
        val state = repository.authState.value as AuthState.AuthenticationError
        assertEquals(AuthErrorCode.ACCOUNT_COLLISION_REQUIRES_LINKING, state.code)
        assertFalse(state.toString().contains("fake-google-id-token"))
    }

    @Test
    fun `explicit google linking enforces reauthentication when recent login required`() = runTest(testDispatcher) {
        val passwordUser = AuthUser(
            uid = "uid-email-1",
            email = "alice@helios.ai",
            providers = setOf(AuthProviderId.PASSWORD),
        )
        val gateway = FakeFirebaseAuthGateway(
            initialUser = passwordUser,
            requireReauthBeforeLink = true,
        )
        val repository = FirebaseAuthRepository(
            gateway = gateway,
            scope = TestScope(testDispatcher),
            mapError = { err ->
                val code = (err as? FakeFirebaseError)?.code ?: "UNKNOWN"
                FirebaseAuthExceptionMapper.mapErrorCode(code, err.message.orEmpty())
            },
        )

        val firstLinkAttempt = repository.linkGoogleIdToken("google-token-abc")
        assertTrue(firstLinkAttempt is AuthActionResult.Failure)
        assertEquals(
            AuthErrorCode.REAUTHENTICATION_REQUIRED,
            (firstLinkAttempt as AuthActionResult.Failure).code,
        )

        val reauthResult = repository.reauthenticateWithEmail("CurrentPass123")
        assertTrue(reauthResult is AuthActionResult.Success)

        val secondLinkAttempt = repository.linkGoogleIdToken("google-token-abc")
        assertTrue(secondLinkAttempt is AuthActionResult.Success)
        val linkedUser = (secondLinkAttempt as AuthActionResult.Success).data
        assertTrue(AuthProviderId.GOOGLE in linkedUser.providers)
        assertTrue(AuthProviderId.PASSWORD in linkedUser.providers)
    }

    @Test
    fun `error code mapper handles sha developer errors disabled accounts and collisions`() {
        assertEquals(
            AuthErrorCode.USER_DISABLED,
            FirebaseAuthExceptionMapper.mapErrorCode("ERROR_USER_DISABLED").first,
        )
        assertEquals(
            AuthErrorCode.INVALID_CREDENTIALS,
            FirebaseAuthExceptionMapper.mapErrorCode("ERROR_INVALID_CREDENTIAL").first,
        )
        assertEquals(
            AuthErrorCode.EMAIL_ALREADY_IN_USE,
            FirebaseAuthExceptionMapper.mapErrorCode("ERROR_EMAIL_ALREADY_IN_USE").first,
        )
        assertEquals(
            AuthErrorCode.CREDENTIAL_ALREADY_IN_USE,
            FirebaseAuthExceptionMapper.mapErrorCode("ERROR_CREDENTIAL_ALREADY_IN_USE").first,
        )
        assertEquals(
            AuthErrorCode.MISSING_SHA_OR_OAUTH_CONFIG,
            FirebaseAuthExceptionMapper.mapErrorCode("ERROR_INVALID_IDP_RESPONSE").first,
        )
        assertEquals(
            AuthErrorCode.MISSING_SHA_OR_OAUTH_CONFIG,
            FirebaseAuthExceptionMapper.mapRawMessage("10: DEVELOPER_ERROR missing SHA").first,
        )
    }

    @Test
    fun `getIdToken acquires refreshes converts seconds to millis and handles signed out or failed calls`() =
        runTest(testDispatcher) {
            val user = AuthUser(
                uid = "uid-token-1",
                email = "token@helios.ai",
                providers = setOf(AuthProviderId.PASSWORD),
            )
            var sessionCallbackSignedIn: Boolean? = null
            val gateway = FakeFirebaseAuthGateway(initialUser = user)
            val repository = FirebaseAuthRepository(
                gateway = gateway,
                scope = TestScope(testDispatcher),
                mapError = { err ->
                    val code = (err as? FakeFirebaseError)?.code ?: "UNKNOWN"
                    FirebaseAuthExceptionMapper.mapErrorCode(code, err.message.orEmpty())
                },
                onSessionChanged = { signedIn -> sessionCallbackSignedIn = signedIn },
            )

            val normal = repository.getIdToken(forceRefresh = false) as AuthIdTokenResult.Success
            assertEquals("firebase-jwt-token-v1", normal.token)
            assertEquals(1_800_000_000_000L, normal.expiresAtEpochMs)
            assertFalse(normal.toString().contains("firebase-jwt-token-v1"))

            val refreshed = repository.getIdToken(forceRefresh = true) as AuthIdTokenResult.Success
            assertEquals("firebase-jwt-token-refreshed-v2", refreshed.token)

            gateway.idTokenErrorCode = "ERROR_NETWORK_REQUEST_FAILED"
            val failed = repository.getIdToken(forceRefresh = false)
            assertTrue(failed is AuthIdTokenResult.Failure)
            assertEquals(AuthErrorCode.NETWORK_ERROR, (failed as AuthIdTokenResult.Failure).code)

            repository.signOut()
            assertEquals(false, sessionCallbackSignedIn)
            assertEquals(AuthIdTokenResult.SignedOut, repository.getIdToken(forceRefresh = false))
        }
}

internal class FakeFirebaseError(
    val code: String,
    message: String = code,
) : RuntimeException(message)

internal class FakeFirebaseAuthGateway(
    initialUser: AuthUser? = null,
    private val googleSignInErrorCode: String? = null,
    private var requireReauthBeforeLink: Boolean = false,
) : FirebaseAuthGateway {

    private val authFlow = MutableStateFlow(initialUser)
    var createAccountCalled: Boolean = false
    var lastPasswordResetEmail: String? = null
    var idTokenErrorCode: String? = null
    val getIdTokenCalls = mutableListOf<Boolean>()

    override fun currentUser(): AuthUser? = authFlow.value

    override fun observeAuthUser(): Flow<AuthUser?> = authFlow

    override suspend fun createUserWithEmailAndPassword(
        email: String,
        password: String,
        displayName: String?,
    ): AuthUser {
        createAccountCalled = true
        val user = AuthUser(
            uid = "uid-new-1",
            email = email,
            displayName = displayName,
            providers = setOf(AuthProviderId.PASSWORD),
        )
        authFlow.value = user
        return user
    }

    override suspend fun signInWithEmailAndPassword(email: String, password: String): AuthUser {
        if (password == "wrong") {
            throw FakeFirebaseError("ERROR_INVALID_CREDENTIAL")
        }
        val user = AuthUser(
            uid = "uid-login-1",
            email = email,
            displayName = "HELIOS User",
            providers = setOf(AuthProviderId.PASSWORD),
        )
        authFlow.value = user
        return user
    }

    override suspend fun sendPasswordResetEmail(email: String) {
        lastPasswordResetEmail = email
    }

    override suspend fun signInWithGoogleIdToken(idToken: String): AuthUser {
        googleSignInErrorCode?.let { throw FakeFirebaseError(it) }
        val user = AuthUser(
            uid = "uid-google-1",
            email = "googleuser@helios.ai",
            displayName = "Google User",
            isEmailVerified = true,
            providers = setOf(AuthProviderId.GOOGLE),
        )
        authFlow.value = user
        return user
    }

    override suspend fun reauthenticateWithEmail(password: String) {
        if (password == "wrong") {
            throw FakeFirebaseError("ERROR_WRONG_PASSWORD")
        }
        requireReauthBeforeLink = false
    }

    override suspend fun linkWithGoogleIdToken(idToken: String): AuthUser {
        if (requireReauthBeforeLink) {
            throw FakeFirebaseError("ERROR_REQUIRES_RECENT_LOGIN")
        }
        val current = authFlow.value ?: error("No user signed in")
        val updated = current.copy(providers = current.providers + AuthProviderId.GOOGLE)
        authFlow.value = updated
        return updated
    }

    override suspend fun getIdToken(forceRefresh: Boolean): RawFirebaseIdToken? {
        if (authFlow.value == null) return null
        getIdTokenCalls.add(forceRefresh)
        idTokenErrorCode?.let { throw FakeFirebaseError(it) }
        return RawFirebaseIdToken(
            token = if (forceRefresh) "firebase-jwt-token-refreshed-v2" else "firebase-jwt-token-v1",
            expirationEpochSeconds = 1_800_000_000L,
        )
    }

    override fun signOut() {
        authFlow.value = null
    }
}
