package com.helios.mobile.data.auth

import android.content.Context
import android.os.Bundle
import androidx.credentials.Credential
import androidx.credentials.CredentialManager
import androidx.credentials.CustomCredential
import androidx.credentials.GetCredentialRequest
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.credentials.exceptions.GetCredentialException
import androidx.credentials.exceptions.GetCredentialInterruptedException
import androidx.credentials.exceptions.GetCredentialProviderConfigurationException
import androidx.credentials.exceptions.GetCredentialUnsupportedException
import androidx.credentials.exceptions.NoCredentialException
import com.google.android.libraries.identity.googleid.GetGoogleIdOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import com.google.android.libraries.identity.googleid.GoogleIdTokenParsingException
import com.helios.mobile.domain.auth.AuthErrorCode
import com.helios.mobile.domain.auth.GoogleCredentialResult
import kotlinx.coroutines.CancellationException

/**
 * Encapsulates Android Credential Manager + Google Identity Services (`GetGoogleIdOption`)
 * so UI composables and ViewModels never interact with credential intents or Play Services APIs.
 */
class GoogleCredentialHelper(
    private val serverClientId: String,
) {
    /**
     * Launches the Android Credential Manager bottom sheet using [activityContext].
     *
     * When [preferAccountChooser] is `false`, attempts authorized-account fast path first and
     * automatically falls back to showing all device Google accounts if none are pre-authorized.
     */
    suspend fun requestGoogleIdToken(
        activityContext: Context,
        preferAccountChooser: Boolean = false,
    ): GoogleCredentialResult {
        if (serverClientId.isBlank()) {
            return GoogleCredentialResult.Failure(
                message = "Missing Firebase Web Client ID (default_web_client_id). Enable Google Sign-In in Firebase Console and refresh google-services.json.",
                code = AuthErrorCode.MISSING_SHA_OR_OAUTH_CONFIG,
            )
        }

        val credentialManager = CredentialManager.create(activityContext)
        return try {
            val response = try {
                val request = buildCredentialRequest(
                    filterByAuthorizedAccounts = !preferAccountChooser,
                    autoSelectEnabled = !preferAccountChooser,
                )
                credentialManager.getCredential(
                    request = request,
                    context = activityContext,
                )
            } catch (noAuthorized: NoCredentialException) {
                if (preferAccountChooser) {
                    throw noAuthorized
                }
                val chooserRequest = buildCredentialRequest(
                    filterByAuthorizedAccounts = false,
                    autoSelectEnabled = false,
                )
                credentialManager.getCredential(
                    request = chooserRequest,
                    context = activityContext,
                )
            }
            extractGoogleIdToken(response.credential)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (exception: GetCredentialException) {
            mapCredentialException(exception)
        } catch (exception: Throwable) {
            GoogleCredentialResult.Failure(
                message = exception.message?.takeIf { it.isNotBlank() }
                    ?: "Unexpected error while requesting Google credentials.",
                code = AuthErrorCode.UNKNOWN,
            )
        }
    }

    private fun buildCredentialRequest(
        filterByAuthorizedAccounts: Boolean,
        autoSelectEnabled: Boolean,
    ): GetCredentialRequest {
        val googleIdOption = GetGoogleIdOption.Builder()
            .setFilterByAuthorizedAccounts(filterByAuthorizedAccounts)
            .setServerClientId(serverClientId)
            .setAutoSelectEnabled(autoSelectEnabled)
            .build()

        return GetCredentialRequest.Builder()
            .addCredentialOption(googleIdOption)
            .build()
    }

    internal companion object {
        fun extractGoogleIdToken(
            credential: Credential,
            tokenParser: (Bundle) -> String = { bundle ->
                GoogleIdTokenCredential.createFrom(bundle).idToken
            },
        ): GoogleCredentialResult {
            if (credential !is CustomCredential ||
                credential.type != GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL
            ) {
                return GoogleCredentialResult.Failure(
                    message = "Unexpected credential type returned by Android Credential Manager.",
                    code = AuthErrorCode.INVALID_CREDENTIALS,
                )
            }
            return try {
                val idToken = tokenParser(credential.data)
                if (idToken.isBlank()) {
                    GoogleCredentialResult.Failure(
                        message = "Google Sign-In returned an empty ID token.",
                        code = AuthErrorCode.MISSING_SHA_OR_OAUTH_CONFIG,
                    )
                } else {
                    GoogleCredentialResult.Success(idToken = idToken)
                }
            } catch (parseError: GoogleIdTokenParsingException) {
                GoogleCredentialResult.Failure(
                    message = "Failed to parse Google ID token credential: ${parseError.message ?: "invalid payload"}",
                    code = AuthErrorCode.INVALID_CREDENTIALS,
                )
            }
        }

        fun mapCredentialException(exception: GetCredentialException): GoogleCredentialResult {
            val rawMessage = exception.message.orEmpty()
            val normalized = rawMessage.lowercase()

            return when (exception) {
                is GetCredentialCancellationException -> GoogleCredentialResult.Cancelled

                is NoCredentialException -> {
                    if (isDeveloperOrConfigMessage(normalized)) {
                        GoogleCredentialResult.Failure(
                            message = "Google Sign-In OAuth or SHA-1/SHA-256 configuration error (check Firebase Console SHA fingerprints and Web Client ID).",
                            code = AuthErrorCode.MISSING_SHA_OR_OAUTH_CONFIG,
                        )
                    } else {
                        GoogleCredentialResult.Failure(
                            message = "No Google account found on this device. Add a Google account in Android Settings or sign in with Email/Password.",
                            code = AuthErrorCode.NO_AUTHORIZED_ACCOUNT,
                        )
                    }
                }

                is GetCredentialProviderConfigurationException,
                is GetCredentialUnsupportedException -> GoogleCredentialResult.Failure(
                    message = "Google Credential Manager provider is unavailable on this device (Play Services missing or misconfigured).",
                    code = AuthErrorCode.MISSING_SHA_OR_OAUTH_CONFIG,
                )

                is GetCredentialInterruptedException -> GoogleCredentialResult.Failure(
                    message = "Google Sign-In was interrupted. Please try again.",
                    code = AuthErrorCode.NETWORK_ERROR,
                )

                else -> {
                    val (code, mappedMessage) = when {
                        isDeveloperOrConfigMessage(normalized) ->
                            AuthErrorCode.MISSING_SHA_OR_OAUTH_CONFIG to
                                "Google Sign-In developer configuration error (DEVELOPER_ERROR / status 10). Verify SHA-1, SHA-256, and default_web_client_id."
                        normalized.contains("network") || normalized.contains("timeout") ->
                            AuthErrorCode.NETWORK_ERROR to
                                "Network error during Google Sign-In. Check your connection and try again."
                        else ->
                            AuthErrorCode.UNKNOWN to
                                "Google Sign-In failed (${exception::class.simpleName})."
                    }
                    GoogleCredentialResult.Failure(message = mappedMessage, code = code)
                }
            }
        }

        private fun isDeveloperOrConfigMessage(normalized: String): Boolean =
            normalized.contains("developer_error") ||
                normalized.contains("10:") ||
                normalized.contains("[10]") ||
                normalized.contains("28444") ||
                normalized.contains("reauth failed") ||
                normalized.contains("sha") ||
                normalized.contains("oauth") ||
                normalized.contains("caller not configured")
    }
}
