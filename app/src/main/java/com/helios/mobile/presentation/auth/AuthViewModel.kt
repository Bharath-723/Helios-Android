package com.helios.mobile.presentation.auth

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.helios.mobile.domain.auth.AuthActionResult
import com.helios.mobile.domain.auth.AuthErrorCode
import com.helios.mobile.domain.auth.AuthRepository
import com.helios.mobile.domain.auth.AuthState
import com.helios.mobile.domain.auth.GoogleCredentialResult
import com.helios.mobile.domain.profile.UserProfileRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/**
 * Coordinates email/password sign-in, registration, password reset, Credential Manager Google
 * Sign-In, explicit account linking, and sign-out via [AuthRepository].
 */
class AuthViewModel(
    private val authRepository: AuthRepository,
    private val userProfileRepository: UserProfileRepository? = null,
) : ViewModel() {

    private val _infoMessage = MutableStateFlow<String?>(null)
    private val _errorState = MutableStateFlow<Pair<String, AuthErrorCode>?>(null)
    private val _requiresReauthForLinking = MutableStateFlow(false)

    // Volatile RAM-only token held solely between a link attempt and explicit password reauth.
    @Volatile
    private var pendingGoogleLinkToken: String? = null

    val uiState: StateFlow<AuthUiState> = combine(
        authRepository.authState,
        _infoMessage,
        _errorState,
        _requiresReauthForLinking,
    ) { authState, infoMessage, errorPair, requiresReauth ->
        val effectiveError = when {
            errorPair != null -> errorPair
            authState is AuthState.AuthenticationError -> authState.message to authState.code
            else -> null
        }
        AuthUiState(
            authState = authState,
            infoMessage = infoMessage,
            errorMessage = effectiveError?.first,
            errorCode = effectiveError?.second,
            requiresReauthenticationForLinking = requiresReauth,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(stopTimeoutMillis = 5_000L),
        initialValue = AuthUiState(authState = authRepository.authState.value),
    )

    fun signInWithEmail(email: String, password: String) {
        clearFeedbackState()
        viewModelScope.launch {
            when (val result = authRepository.signInWithEmail(email, password)) {
                is AuthActionResult.Success -> {
                    ensureProfileForCurrentSession()
                    _infoMessage.value = "Signed in as ${result.data.labelForChip}."
                }
                is AuthActionResult.Failure -> {
                    _errorState.value = result.message to result.code
                }
            }
        }
    }

    fun signUpWithEmail(email: String, password: String, displayName: String) {
        clearFeedbackState()
        viewModelScope.launch {
            when (val result = authRepository.signUpWithEmail(email, password, displayName)) {
                is AuthActionResult.Success -> {
                    ensureProfileForCurrentSession()
                    _infoMessage.value = "Account created for ${result.data.labelForChip}."
                }
                is AuthActionResult.Failure -> {
                    _errorState.value = result.message to result.code
                }
            }
        }
    }

    fun sendPasswordReset(email: String) {
        clearFeedbackState()
        viewModelScope.launch {
            when (val result = authRepository.sendPasswordReset(email)) {
                is AuthActionResult.Success -> {
                    _infoMessage.value =
                        "Password reset email requested. Check your inbox if an account exists."
                }
                is AuthActionResult.Failure -> {
                    _errorState.value = result.message to result.code
                }
            }
        }
    }

    fun continueWithGoogle(requestGoogleToken: suspend () -> GoogleCredentialResult) {
        clearFeedbackState()
        viewModelScope.launch {
            val credentialResult = try {
                requestGoogleToken()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (throwable: Throwable) {
                _errorState.value = (throwable.message ?: "Google Sign-In failed.") to AuthErrorCode.UNKNOWN
                return@launch
            }

            when (credentialResult) {
                is GoogleCredentialResult.Success -> {
                    when (val authResult = authRepository.signInWithGoogleIdToken(credentialResult.idToken)) {
                        is AuthActionResult.Success -> {
                            ensureProfileForCurrentSession()
                            _infoMessage.value = "Signed in with Google as ${authResult.data.labelForChip}."
                        }
                        is AuthActionResult.Failure -> {
                            _errorState.value = authResult.message to authResult.code
                        }
                    }
                }
                GoogleCredentialResult.Cancelled -> {
                    _infoMessage.value = "Google Sign-In cancelled."
                }
                is GoogleCredentialResult.Failure -> {
                    _errorState.value = credentialResult.message to credentialResult.code
                }
            }
        }
    }

    fun linkGoogleAccount(requestGoogleToken: suspend () -> GoogleCredentialResult) {
        clearFeedbackState()
        viewModelScope.launch {
            val credentialResult = try {
                requestGoogleToken()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (throwable: Throwable) {
                _errorState.value = (throwable.message ?: "Google credential request failed.") to AuthErrorCode.UNKNOWN
                return@launch
            }

            when (credentialResult) {
                is GoogleCredentialResult.Success -> {
                    when (val linkResult = authRepository.linkGoogleIdToken(credentialResult.idToken)) {
                        is AuthActionResult.Success -> {
                            pendingGoogleLinkToken = null
                            _requiresReauthForLinking.value = false
                            _infoMessage.value = "Google account linked successfully."
                        }
                        is AuthActionResult.Failure -> {
                            if (linkResult.code == AuthErrorCode.REAUTHENTICATION_REQUIRED) {
                                pendingGoogleLinkToken = credentialResult.idToken
                                _requiresReauthForLinking.value = true
                            }
                            _errorState.value = linkResult.message to linkResult.code
                        }
                    }
                }
                GoogleCredentialResult.Cancelled -> {
                    _infoMessage.value = "Google account linking cancelled."
                }
                is GoogleCredentialResult.Failure -> {
                    _errorState.value = credentialResult.message to credentialResult.code
                }
            }
        }
    }

    fun confirmReauthAndLinkGoogle(currentPassword: String) {
        val pendingToken = pendingGoogleLinkToken
        if (pendingToken.isNullOrBlank()) {
            _requiresReauthForLinking.value = false
            _errorState.value = "Select Link Google Account again to continue." to AuthErrorCode.VALIDATION_ERROR
            return
        }

        _errorState.value = null
        _infoMessage.value = null
        viewModelScope.launch {
            when (val reauth = authRepository.reauthenticateWithEmail(currentPassword)) {
                is AuthActionResult.Failure -> {
                    _errorState.value = reauth.message to reauth.code
                }
                is AuthActionResult.Success -> {
                    when (val link = authRepository.linkGoogleIdToken(pendingToken)) {
                        is AuthActionResult.Success -> {
                            pendingGoogleLinkToken = null
                            _requiresReauthForLinking.value = false
                            _infoMessage.value = "Reauthenticated and linked Google account."
                        }
                        is AuthActionResult.Failure -> {
                            pendingGoogleLinkToken = null
                            _requiresReauthForLinking.value = false
                            _errorState.value = link.message to link.code
                        }
                    }
                }
            }
        }
    }

    fun cancelPendingLink() {
        pendingGoogleLinkToken = null
        _requiresReauthForLinking.value = false
        clearFeedback()
    }

    fun signOut() {
        pendingGoogleLinkToken = null
        _requiresReauthForLinking.value = false
        clearFeedbackState()
        authRepository.signOut()
        _infoMessage.value = "Signed out. Local AI and Room history remain available."
    }

    fun ensureProfileForCurrentSession() {
        val repo = userProfileRepository ?: return
        viewModelScope.launch {
            // Atomic create-if-absent: never overwrites existing Firestore profile fields.
            repo.ensureProfileExists()
        }
    }

    fun clearFeedback() {
        clearFeedbackState()
    }

    private fun clearFeedbackState() {
        _infoMessage.value = null
        _errorState.value = null
        authRepository.clearError()
    }

    override fun onCleared() {
        pendingGoogleLinkToken = null
        super.onCleared()
    }

    companion object {
        fun provideFactory(
            authRepository: AuthRepository,
            userProfileRepository: UserProfileRepository? = null,
        ): ViewModelProvider.Factory =
            viewModelFactory {
                initializer {
                    AuthViewModel(
                        authRepository = authRepository,
                        userProfileRepository = userProfileRepository,
                    )
                }
            }
    }
}
