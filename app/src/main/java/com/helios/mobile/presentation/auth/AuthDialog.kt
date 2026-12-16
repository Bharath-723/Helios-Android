package com.helios.mobile.presentation.auth

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedSecureTextField
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.helios.mobile.domain.auth.AuthProviderId
import com.helios.mobile.domain.auth.AuthState
import com.helios.mobile.domain.auth.AuthUser

private enum class AuthDialogTab {
    SIGN_IN,
    CREATE_ACCOUNT,
}

/**
 * Compact header pill surfacing the user's current Firebase Authentication state without leaking
 * tokens or sensitive credentials.
 */
@Composable
fun AuthStatusChip(
    authState: AuthState,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val label = when (authState) {
        AuthState.Unauthenticated -> "Account: Sign in"
        is AuthState.Authenticating -> "Account: Signing in…"
        is AuthState.Authenticated -> "Account: ${authState.user.labelForChip}"
        is AuthState.AuthenticationError -> authState.previousUser?.let {
            "Account: ${it.labelForChip}"
        } ?: "Account: Auth error"
    }

    AssistChip(
        onClick = onClick,
        label = {
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        },
        modifier = modifier,
    )
}

/**
 * Modal authentication dialog supporting Email/Password login & registration, password reset,
 * Google Sign-In via Credential Manager, explicit Google account linking with reauthentication,
 * and sign-out.
 *
 * Security invariants:
 * - Password inputs use volatile `remember { TextFieldState() }` (never `rememberSaveable`).
 * - Passwords are cleared on submission and dialog disposal.
 * - No Firebase ID tokens or passwords are stored in UI state or persisted locally.
 */
@Composable
fun AuthDialog(
    uiState: AuthUiState,
    onDismiss: () -> Unit,
    onSignInWithEmail: (email: String, password: String) -> Unit,
    onSignUpWithEmail: (email: String, password: String, displayName: String) -> Unit,
    onSendPasswordReset: (email: String) -> Unit,
    onContinueWithGoogle: (preferAccountChooser: Boolean) -> Unit,
    onLinkGoogleAccount: () -> Unit,
    onConfirmReauthAndLinkGoogle: (currentPassword: String) -> Unit,
    onCancelPendingLink: () -> Unit,
    onSignOut: () -> Unit,
    onClearFeedback: () -> Unit,
) {
    var activeTab by remember { mutableStateOf(AuthDialogTab.SIGN_IN) }
    var emailInput by remember { mutableStateOf("") }
    var displayNameInput by remember { mutableStateOf("") }
    val passwordState = remember { TextFieldState() }
    val reauthPasswordState = remember { TextFieldState() }

    DisposableEffect(Unit) {
        onDispose {
            passwordState.clearText()
            reauthPasswordState.clearText()
            onCancelPendingLink()
            onClearFeedback()
        }
    }

    val signedInUser: AuthUser? = when (val state = uiState.authState) {
        is AuthState.Authenticated -> state.user
        is AuthState.AuthenticationError -> state.previousUser
        else -> null
    }

    Dialog(
        onDismissRequest = {
            passwordState.clearText()
            reauthPasswordState.clearText()
            onDismiss()
        },
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 24.dp),
            shape = MaterialTheme.shapes.large,
            tonalElevation = 6.dp,
        ) {
            Column(
                modifier = Modifier
                    .verticalScroll(rememberScrollState())
                    .padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "HELIOS Account",
                            style = MaterialTheme.typography.titleLarge,
                        )
                        Text(
                            text = "Local Gemma & Room chat work offline even when signed out.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    TextButton(
                        onClick = {
                            passwordState.clearText()
                            reauthPasswordState.clearText()
                            onDismiss()
                        }
                    ) {
                        Text("Close")
                    }
                }

                if (uiState.authState is AuthState.Authenticating) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp,
                        )
                        Text(
                            text = uiState.authState.actionLabel,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                }

                uiState.errorMessage?.let { errorMsg ->
                    Card(
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.errorContainer
                        )
                    ) {
                        Text(
                            text = errorMsg,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier.padding(12.dp),
                        )
                    }
                }

                uiState.infoMessage?.let { infoMsg ->
                    Card(
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.secondaryContainer
                        )
                    ) {
                        Text(
                            text = infoMsg,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                            modifier = Modifier.padding(12.dp),
                        )
                    }
                }

                if (signedInUser != null) {
                    AuthenticatedAccountSection(
                        user = signedInUser,
                        isBusy = uiState.isBusy,
                        requiresReauthForLinking = uiState.requiresReauthenticationForLinking,
                        reauthPasswordState = reauthPasswordState,
                        onLinkGoogleAccount = onLinkGoogleAccount,
                        onConfirmReauthAndLinkGoogle = {
                            val currentPassword = reauthPasswordState.text.toString()
                            reauthPasswordState.clearText()
                            onConfirmReauthAndLinkGoogle(currentPassword)
                        },
                        onCancelPendingLink = {
                            reauthPasswordState.clearText()
                            onCancelPendingLink()
                        },
                        onSignOut = onSignOut,
                    )
                } else {
                    UnauthenticatedSection(
                        activeTab = activeTab,
                        emailInput = emailInput,
                        displayNameInput = displayNameInput,
                        passwordState = passwordState,
                        isBusy = uiState.isBusy,
                        onTabSelect = { selected ->
                            activeTab = selected
                            onClearFeedback()
                        },
                        onEmailChange = {
                            emailInput = it
                            onClearFeedback()
                        },
                        onDisplayNameChange = { displayNameInput = it },
                        onSubmitEmailAuth = {
                            val rawPassword = passwordState.text.toString()
                            passwordState.clearText()
                            when (activeTab) {
                                AuthDialogTab.SIGN_IN -> onSignInWithEmail(emailInput, rawPassword)
                                AuthDialogTab.CREATE_ACCOUNT -> onSignUpWithEmail(
                                    emailInput,
                                    rawPassword,
                                    displayNameInput,
                                )
                            }
                        },
                        onForgotPassword = {
                            passwordState.clearText()
                            onSendPasswordReset(emailInput)
                        },
                        onContinueWithGoogle = onContinueWithGoogle,
                    )
                }
            }
        }
    }
}

@Composable
private fun AuthenticatedAccountSection(
    user: AuthUser,
    isBusy: Boolean,
    requiresReauthForLinking: Boolean,
    reauthPasswordState: TextFieldState,
    onLinkGoogleAccount: () -> Unit,
    onConfirmReauthAndLinkGoogle: () -> Unit,
    onCancelPendingLink: () -> Unit,
    onSignOut: () -> Unit,
) {
    Card(
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant
        )
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = user.displayName?.takeIf { it.isNotBlank() } ?: "Signed-in User",
                style = MaterialTheme.typography.titleMedium,
            )
            user.email?.let { email ->
                Text(
                    text = email,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
            Text(
                text = "Providers: ${
                    user.providers.joinToString { it.displayLabel }.ifBlank { "Firebase" }
                }",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = if (user.isEmailVerified) "Email verified" else "Email verification pending",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }

    if (AuthProviderId.GOOGLE !in user.providers) {
        HorizontalDivider()
        Text(
            text = "Account Linking",
            style = MaterialTheme.typography.titleSmall,
        )
        Text(
            text = "Accounts are never merged automatically by email. Link Google explicitly while signed in.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        if (requiresReauthForLinking) {
            OutlinedSecureTextField(
                state = reauthPasswordState,
                label = { Text("Current Password to Confirm Link") },
                modifier = Modifier.fillMaxWidth(),
                enabled = !isBusy,
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Button(
                    onClick = onConfirmReauthAndLinkGoogle,
                    enabled = !isBusy,
                    modifier = Modifier.weight(1f),
                ) {
                    Text("Verify & Link")
                }
                OutlinedButton(
                    onClick = onCancelPendingLink,
                    enabled = !isBusy,
                ) {
                    Text("Cancel")
                }
            }
        } else {
            OutlinedButton(
                onClick = onLinkGoogleAccount,
                enabled = !isBusy,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("Link Google Account")
            }
        }
    }

    HorizontalDivider()
    OutlinedButton(
        onClick = onSignOut,
        enabled = !isBusy,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text("Sign Out")
    }
}

@Composable
private fun UnauthenticatedSection(
    activeTab: AuthDialogTab,
    emailInput: String,
    displayNameInput: String,
    passwordState: TextFieldState,
    isBusy: Boolean,
    onTabSelect: (AuthDialogTab) -> Unit,
    onEmailChange: (String) -> Unit,
    onDisplayNameChange: (String) -> Unit,
    onSubmitEmailAuth: () -> Unit,
    onForgotPassword: () -> Unit,
    onContinueWithGoogle: (preferAccountChooser: Boolean) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (activeTab == AuthDialogTab.SIGN_IN) {
            Button(
                onClick = { onTabSelect(AuthDialogTab.SIGN_IN) },
                enabled = !isBusy,
                modifier = Modifier.weight(1f),
            ) {
                Text("Sign In")
            }
            OutlinedButton(
                onClick = { onTabSelect(AuthDialogTab.CREATE_ACCOUNT) },
                enabled = !isBusy,
                modifier = Modifier.weight(1f),
            ) {
                Text("Create Account")
            }
        } else {
            OutlinedButton(
                onClick = { onTabSelect(AuthDialogTab.SIGN_IN) },
                enabled = !isBusy,
                modifier = Modifier.weight(1f),
            ) {
                Text("Sign In")
            }
            Button(
                onClick = { onTabSelect(AuthDialogTab.CREATE_ACCOUNT) },
                enabled = !isBusy,
                modifier = Modifier.weight(1f),
            ) {
                Text("Create Account")
            }
        }
    }

    OutlinedTextField(
        value = emailInput,
        onValueChange = onEmailChange,
        label = { Text("Email") },
        singleLine = true,
        enabled = !isBusy,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
        modifier = Modifier.fillMaxWidth(),
    )

    if (activeTab == AuthDialogTab.CREATE_ACCOUNT) {
        OutlinedTextField(
            value = displayNameInput,
            onValueChange = onDisplayNameChange,
            label = { Text("Display Name (optional)") },
            singleLine = true,
            enabled = !isBusy,
            modifier = Modifier.fillMaxWidth(),
        )
    }

    OutlinedSecureTextField(
        state = passwordState,
        label = { Text("Password (min 6 chars)") },
        enabled = !isBusy,
        modifier = Modifier.fillMaxWidth(),
    )

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (activeTab == AuthDialogTab.SIGN_IN) {
            TextButton(
                onClick = onForgotPassword,
                enabled = !isBusy,
            ) {
                Text("Forgot password?")
            }
        } else {
            Text(
                text = "Uses Firebase Email/Password auth.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Button(
            onClick = onSubmitEmailAuth,
            enabled = !isBusy,
        ) {
            Text(
                if (activeTab == AuthDialogTab.SIGN_IN) "Sign In" else "Create Account"
            )
        }
    }

    HorizontalDivider()

    OutlinedButton(
        onClick = { onContinueWithGoogle(false) },
        enabled = !isBusy,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text("Continue with Google")
    }

    TextButton(
        onClick = { onContinueWithGoogle(true) },
        enabled = !isBusy,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text("Choose Google Account")
    }
}
