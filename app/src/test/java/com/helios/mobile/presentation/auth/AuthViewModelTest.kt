package com.helios.mobile.presentation.auth

import com.helios.mobile.data.auth.FakeFirebaseAuthGateway
import com.helios.mobile.data.auth.FakeFirebaseError
import com.helios.mobile.data.auth.FirebaseAuthExceptionMapper
import com.helios.mobile.data.auth.FirebaseAuthRepository
import com.helios.mobile.domain.auth.AuthErrorCode
import com.helios.mobile.domain.auth.AuthProviderId
import com.helios.mobile.domain.auth.AuthState
import com.helios.mobile.domain.auth.AuthUser
import com.helios.mobile.domain.auth.GoogleCredentialResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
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
class AuthViewModelTest {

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
    fun `google sign in success and cancellation and missing OAuth error update UI state`() = runTest(testDispatcher) {
        val gateway = FakeFirebaseAuthGateway()
        val repository = FirebaseAuthRepository(gateway = gateway, scope = TestScope(testDispatcher))
        val viewModel = AuthViewModel(authRepository = repository)
        val collectJob = backgroundScope.launch(testDispatcher) { viewModel.uiState.collect {} }

        // 1. Missing OAuth / SHA config
        viewModel.continueWithGoogle {
            GoogleCredentialResult.Failure(
                message = "Missing Web Client ID",
                code = AuthErrorCode.MISSING_SHA_OR_OAUTH_CONFIG,
            )
        }
        assertEquals(AuthErrorCode.MISSING_SHA_OR_OAUTH_CONFIG, viewModel.uiState.value.errorCode)
        assertEquals(AuthState.Unauthenticated, viewModel.uiState.value.authState)

        // 2. User cancellation clears error and notifies cleanly without crashing
        viewModel.continueWithGoogle { GoogleCredentialResult.Cancelled }
        assertNull(viewModel.uiState.value.errorMessage)
        assertEquals("Google Sign-In cancelled.", viewModel.uiState.value.infoMessage)

        // 3. Google sign-in success never exposes ID token in uiState
        val secretGoogleToken = "google-id-token-secret-xyz"
        viewModel.continueWithGoogle { GoogleCredentialResult.Success(secretGoogleToken) }
        val state = viewModel.uiState.value
        assertTrue(state.authState is AuthState.Authenticated)
        assertFalse(state.toString().contains(secretGoogleToken))

        // 4. Sign-out resets state cleanly
        viewModel.signOut()
        assertEquals(AuthState.Unauthenticated, viewModel.uiState.value.authState)

        collectJob.cancel()
    }

    @Test
    fun `explicit google linking prompts reauthentication keeps token out of uiState and succeeds after password verify`() =
        runTest(testDispatcher) {
            val existingUser = AuthUser(
                uid = "uid-pw-1",
                email = "bob@helios.ai",
                providers = setOf(AuthProviderId.PASSWORD),
            )
            val gateway = FakeFirebaseAuthGateway(
                initialUser = existingUser,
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
            val viewModel = AuthViewModel(authRepository = repository)
            val collectJob = backgroundScope.launch(testDispatcher) { viewModel.uiState.collect {} }

            val secretLinkToken = "link-google-token-secret-888"
            viewModel.linkGoogleAccount { GoogleCredentialResult.Success(secretLinkToken) }

            val promptState = viewModel.uiState.value
            assertTrue(promptState.requiresReauthenticationForLinking)
            assertEquals(AuthErrorCode.REAUTHENTICATION_REQUIRED, promptState.errorCode)
            assertFalse(promptState.toString().contains(secretLinkToken))

            viewModel.confirmReauthAndLinkGoogle("BobPassword123")
            val finalState = viewModel.uiState.value
            assertFalse(finalState.requiresReauthenticationForLinking)
            val authedUser = (finalState.authState as AuthState.Authenticated).user
            assertTrue(AuthProviderId.GOOGLE in authedUser.providers)
            assertFalse(finalState.toString().contains("BobPassword123"))

            collectJob.cancel()
        }
}
