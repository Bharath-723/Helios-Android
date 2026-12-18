package com.helios.mobile

import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.helios.mobile.data.auth.GoogleCredentialHelper
import com.helios.mobile.domain.auth.AuthState
import com.helios.mobile.presentation.auth.AuthDialog
import com.helios.mobile.presentation.auth.AuthViewModel
import com.helios.mobile.presentation.chat.ChatViewModel
import com.helios.mobile.presentation.chat.HeliosScreen
import com.helios.mobile.presentation.cloud.CloudSettingsDialog
import com.helios.mobile.presentation.cloud.CloudSettingsViewModel
import com.helios.mobile.presentation.model.LocalModelManagerDialog
import com.helios.mobile.presentation.model.LocalModelViewModel
import com.helios.mobile.ui.theme.HeliosTheme

class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        enableEdgeToEdge()

        val appContainer = (application as HeliosApplication).container
        appContainer.foregroundActivityHost.attach(this)

        setContent {
            HeliosTheme {
                val viewModel: ChatViewModel = viewModel(
                    factory = ChatViewModel.provideFactory(
                        chatRepository = appContainer.chatRepository,
                        agentOrchestrator = appContainer.agentOrchestrator,
                        approvalCoordinator = appContainer.approvalCoordinator,
                        taskExecutionRepository = appContainer.taskExecutionRepository,
                        startupRecoveryCoordinator = appContainer.startupRecoveryCoordinator,
                        telemetryLogger = { metricsLine ->
                            Log.i("HeliosLocalLlmUi", metricsLine)
                        },
                    )
                )
                val localModelViewModel: LocalModelViewModel = viewModel(
                    factory = LocalModelViewModel.provideFactory(
                        repository = appContainer.localModelRepository,
                        runtimeController = appContainer.localRuntimeController,
                    )
                )
                val cloudSettingsViewModel: CloudSettingsViewModel = viewModel(
                    factory = CloudSettingsViewModel.provideFactory(
                        configStore = appContainer.cloudConfigStore,
                        tokenManager = appContainer.cloudTokenManager,
                        allowDebugLoopbackHttp = appContainer.allowDebugLoopbackHttp,
                        userProfileRepository = appContainer.userProfileRepository,
                    )
                )
                val authViewModel: AuthViewModel = viewModel(
                    factory = AuthViewModel.provideFactory(
                        authRepository = appContainer.authRepository,
                        userProfileRepository = appContainer.userProfileRepository,
                    )
                )
                val googleCredentialHelper = remember(appContainer.googleWebClientId) {
                    GoogleCredentialHelper(serverClientId = appContainer.googleWebClientId)
                }
                val uiState by viewModel.uiState.collectAsStateWithLifecycle()
                val localModelUiState by localModelViewModel.uiState.collectAsStateWithLifecycle()
                val cloudSettingsUiState by cloudSettingsViewModel.uiState.collectAsStateWithLifecycle()
                val authUiState by authViewModel.uiState.collectAsStateWithLifecycle()
                val restoredUid = (authUiState.authState as? AuthState.Authenticated)?.user?.uid
                LaunchedEffect(restoredUid) {
                    if (restoredUid != null) {
                        authViewModel.ensureProfileForCurrentSession()
                    }
                }
                var draftMessage by rememberSaveable { mutableStateOf("") }
                var isModelManagerOpen by rememberSaveable { mutableStateOf(false) }
                var isCloudSettingsOpen by rememberSaveable { mutableStateOf(false) }
                var isAuthDialogOpen by rememberSaveable { mutableStateOf(false) }

                val modelPickerLauncher = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.OpenDocument()
                ) { selectedUri ->
                    if (selectedUri != null) {
                        localModelViewModel.importFromUri(selectedUri.toString())
                    }
                }

                HeliosScreen(
                    uiState = uiState,
                    draftMessage = draftMessage,
                    onDraftMessageChange = { updatedText ->
                        draftMessage = updatedText
                        viewModel.clearValidationError()
                    },
                    onSendMessage = {
                        if (viewModel.sendMessage(draftMessage)) {
                            draftMessage = ""
                        }
                    },
                    onRetryFailedMessage = viewModel::retryFailedMessage,
                    onRestoreFailedMessage = { failedMessage ->
                        draftMessage = if (draftMessage.isBlank()) {
                            failedMessage.text
                        } else {
                            "$draftMessage\n${failedMessage.text}"
                        }
                        viewModel.dismissFailedMessage(failedMessage.id)
                    },
                    onDismissFailedMessage = viewModel::dismissFailedMessage,
                    onDismissStorageError = viewModel::clearStorageError,
                    onDismissAgentStatus = viewModel::clearAgentStatus,
                    onDismissRecoveryTask = viewModel::dismissRecoveryNotice,
                    onRetryPendingResponse = viewModel::retryPendingResponse,
                    onDismissLegacyMissingReply = viewModel::dismissLegacyMissingReply,
                    onApprovePendingConfirmation = viewModel::approvePendingConfirmation,
                    onDenyPendingConfirmation = viewModel::denyPendingConfirmation,
                    localModelStatus = localModelUiState.status,
                    localRuntimeState = localModelUiState.runtimeState,
                    onOpenModelManager = {
                        localModelViewModel.refreshStorage()
                        isModelManagerOpen = true
                    },
                    cloudConfig = cloudSettingsUiState.config,
                    cloudTokenStatus = cloudSettingsUiState.tokenStatus,
                    allowDebugLoopbackHttp = cloudSettingsUiState.allowDebugLoopbackHttp,
                    onOpenCloudSettings = {
                        cloudSettingsViewModel.refreshTokenStatus()
                        isCloudSettingsOpen = true
                    },
                    authState = authUiState.authState,
                    onOpenAuthDialog = { isAuthDialogOpen = true },
                    onCancelProcessing = viewModel::cancelCurrentRequest,
                )

                if (isAuthDialogOpen) {
                    AuthDialog(
                        uiState = authUiState,
                        onDismiss = { isAuthDialogOpen = false },
                        onSignInWithEmail = authViewModel::signInWithEmail,
                        onSignUpWithEmail = authViewModel::signUpWithEmail,
                        onSendPasswordReset = authViewModel::sendPasswordReset,
                        onContinueWithGoogle = { preferChooser ->
                            authViewModel.continueWithGoogle {
                                googleCredentialHelper.requestGoogleIdToken(
                                    activityContext = this@MainActivity,
                                    preferAccountChooser = preferChooser,
                                )
                            }
                        },
                        onLinkGoogleAccount = {
                            authViewModel.linkGoogleAccount {
                                googleCredentialHelper.requestGoogleIdToken(
                                    activityContext = this@MainActivity,
                                    preferAccountChooser = true,
                                )
                            }
                        },
                        onConfirmReauthAndLinkGoogle = authViewModel::confirmReauthAndLinkGoogle,
                        onCancelPendingLink = authViewModel::cancelPendingLink,
                        onSignOut = authViewModel::signOut,
                        onClearFeedback = authViewModel::clearFeedback,
                    )
                }

                if (isCloudSettingsOpen) {
                    CloudSettingsDialog(
                        uiState = cloudSettingsUiState,
                        onDismiss = { isCloudSettingsOpen = false },
                        onSaveSettings = cloudSettingsViewModel::saveSettings,
                        onClearToken = cloudSettingsViewModel::clearSessionToken,
                        onResetSettings = cloudSettingsViewModel::resetSettings,
                        onClearMessages = cloudSettingsViewModel::clearMessages,
                    )
                }

                if (isModelManagerOpen) {
                    LocalModelManagerDialog(
                        uiState = localModelUiState,
                        onDismiss = { isModelManagerOpen = false },
                        onExpectedSha256Change = localModelViewModel::updateExpectedSha256,
                        onPickModelFile = {
                            // Use */* so Android file pickers do not filter out .litertlm files.
                            modelPickerLauncher.launch(arrayOf("*/*"))
                        },
                        onCancelImport = localModelViewModel::cancelImport,
                        onVerifyInstalled = localModelViewModel::verifyInstalledModel,
                        onRemoveModel = localModelViewModel::removeInstalledModel,
                        onDismissFailure = localModelViewModel::dismissFailure,
                        onRefresh = localModelViewModel::refresh,
                        onLoadCpuModel = localModelViewModel::loadCpuModel,
                        onLoadGpuModel = localModelViewModel::loadGpuModelExperimental,
                        onUnloadModel = localModelViewModel::unloadModel,
                    )
                }
            }
        }
    }
}
