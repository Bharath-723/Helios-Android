package com.helios.mobile.data.auth

import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.credentials.exceptions.GetCredentialCustomException
import androidx.credentials.exceptions.GetCredentialInterruptedException
import androidx.credentials.exceptions.GetCredentialProviderConfigurationException
import androidx.credentials.exceptions.GetCredentialUnsupportedException
import androidx.credentials.exceptions.NoCredentialException
import com.helios.mobile.domain.auth.AuthErrorCode
import com.helios.mobile.domain.auth.GoogleCredentialResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GoogleCredentialHelperTest {

    @Test
    fun `credential cancellation maps cleanly to Cancelled`() {
        val result = GoogleCredentialHelper.mapCredentialException(
            GetCredentialCancellationException("User dismissed bottom sheet")
        )
        assertEquals(GoogleCredentialResult.Cancelled, result)
    }

    @Test
    fun `no credential without developer error maps to NO_AUTHORIZED_ACCOUNT`() {
        val result = GoogleCredentialHelper.mapCredentialException(
            NoCredentialException("No credentials available")
        )
        assertTrue(result is GoogleCredentialResult.Failure)
        assertEquals(AuthErrorCode.NO_AUTHORIZED_ACCOUNT, (result as GoogleCredentialResult.Failure).code)
    }

    @Test
    fun `developer error code 10 and provider configuration errors map to MISSING_SHA_OR_OAUTH_CONFIG`() {
        val devErr = GoogleCredentialHelper.mapCredentialException(
            GetCredentialCustomException(
                type = "android.credentials.GetCredentialException.TYPE_UNKNOWN",
                errorMessage = "10: DEVELOPER_ERROR [28444]",
            )
        )
        assertEquals(
            AuthErrorCode.MISSING_SHA_OR_OAUTH_CONFIG,
            (devErr as GoogleCredentialResult.Failure).code,
        )

        val providerMissing = GoogleCredentialHelper.mapCredentialException(
            GetCredentialProviderConfigurationException("Provider missing")
        )
        assertEquals(
            AuthErrorCode.MISSING_SHA_OR_OAUTH_CONFIG,
            (providerMissing as GoogleCredentialResult.Failure).code,
        )

        val unsupported = GoogleCredentialHelper.mapCredentialException(
            GetCredentialUnsupportedException("Unsupported")
        )
        assertEquals(
            AuthErrorCode.MISSING_SHA_OR_OAUTH_CONFIG,
            (unsupported as GoogleCredentialResult.Failure).code,
        )
    }

    @Test
    fun `interrupted credential flow maps to NETWORK_ERROR`() {
        val interrupted = GoogleCredentialHelper.mapCredentialException(
            GetCredentialInterruptedException("Interrupted")
        )
        assertEquals(
            AuthErrorCode.NETWORK_ERROR,
            (interrupted as GoogleCredentialResult.Failure).code,
        )
    }

    @Test
    fun `google credential success redacts raw id token in toString`() {
        val rawIdToken = "eyJhbGciOiJSUzI1NiIsInR5cCI6IkpXVCJ9.sensitive-payload"
        val success = GoogleCredentialResult.Success(idToken = rawIdToken)
        assertFalse(success.toString().contains(rawIdToken))
        assertTrue(success.toString().contains("[REDACTED]"))
    }
}
