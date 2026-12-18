package com.helios.mobile.data.di

import android.content.Context
import android.content.pm.ApplicationInfo
import android.util.Log
import com.google.firebase.Firebase
import com.google.firebase.auth.auth
import com.google.firebase.firestore.FirebaseFirestore
import com.helios.mobile.R
import com.helios.mobile.data.auth.DefaultFirebaseAuthGateway
import com.helios.mobile.data.auth.FirebaseAuthRepository
import com.helios.mobile.data.firestore.DefaultFirestoreGateway
import com.helios.mobile.data.firestore.FirebaseUserProfileRepository
import com.helios.mobile.data.local.HeliosDatabase
import com.helios.mobile.data.local.llm.ContentResolverModelSourceOpener
import com.helios.mobile.data.local.llm.DefaultLiteRtEngineSessionFactory
import com.helios.mobile.data.local.llm.FileLocalModelRepository
import com.helios.mobile.data.local.llm.LiteRtLmLocalModelExecutor
import com.helios.mobile.data.local.llm.StatFsStorageSpaceChecker
import com.helios.mobile.data.remote.cloud.AndroidNetworkStatusProvider
import com.helios.mobile.data.remote.cloud.OkHttpCloudModelExecutor
import com.helios.mobile.data.remote.cloud.PropertiesCloudConfigStore
import com.helios.mobile.data.remote.cloud.SessionCloudAccessTokenProvider
import okhttp3.OkHttpClient
import com.helios.mobile.data.repository.ChatRepositoryImpl
import com.helios.mobile.data.repository.TaskExecutionRepositoryImpl
import com.helios.mobile.data.system.AndroidSystemToolsGateway
import com.helios.mobile.data.system.LifecycleForegroundActivityHost
import com.helios.mobile.domain.auth.AuthIdTokenResult
import com.helios.mobile.domain.auth.AuthRepository
import com.helios.mobile.domain.cloud.CloudAuthResult
import com.helios.mobile.domain.cloud.CloudAuthToken
import com.helios.mobile.domain.cloud.CloudConfigStore
import com.helios.mobile.domain.cloud.CloudSessionTokenManager
import com.helios.mobile.domain.llm.LocalExecutionBackend
import com.helios.mobile.domain.llm.LocalModelRepository
import com.helios.mobile.domain.llm.LocalRuntimeController
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import com.helios.mobile.domain.agent.execution.CloudModelExecutor
import com.helios.mobile.domain.agent.execution.DefaultToolExecutionAdapter
import com.helios.mobile.domain.agent.execution.LocalModelExecutor
import com.helios.mobile.domain.agent.execution.ToolExecutionAdapter
import com.helios.mobile.domain.agent.orchestrator.AgentOrchestrator
import com.helios.mobile.domain.agent.orchestrator.DefaultAgentOrchestrator
import com.helios.mobile.domain.agent.planner.RuleBasedTaskPlanner
import com.helios.mobile.domain.agent.planner.TaskPlanner
import com.helios.mobile.domain.agent.policy.DefaultExecutionPolicy
import com.helios.mobile.domain.agent.policy.ExecutionApprovalCoordinator
import com.helios.mobile.domain.agent.policy.ExecutionPolicy
import com.helios.mobile.domain.agent.policy.InMemoryExecutionApprovalCoordinator
import com.helios.mobile.domain.agent.routing.CahraRouter
import com.helios.mobile.domain.agent.routing.DefaultCahraRouter
import com.helios.mobile.domain.agent.routing.DefaultRoutingContextProvider
import com.helios.mobile.domain.agent.routing.NetworkStatusProvider
import com.helios.mobile.domain.agent.routing.RequestAnalyzer
import com.helios.mobile.domain.agent.routing.RoutingContextProvider
import com.helios.mobile.domain.agent.routing.RuleBasedRequestAnalyzer
import com.helios.mobile.domain.agent.routing.model.RoutingConstraints
import com.helios.mobile.domain.agent.tool.BatteryStatusTool
import com.helios.mobile.domain.agent.tool.CapabilityInfoTool
import com.helios.mobile.domain.agent.tool.ClipboardWriteTool
import com.helios.mobile.domain.agent.tool.DefaultToolRegistry
import com.helios.mobile.domain.agent.tool.DeviceInfoTool
import com.helios.mobile.domain.agent.tool.InstalledAppsTool
import com.helios.mobile.domain.agent.tool.LaunchAppTool
import com.helios.mobile.domain.agent.tool.NetworkStatusTool
import com.helios.mobile.domain.agent.tool.SystemToolsGateway
import com.helios.mobile.domain.agent.tool.ToolRegistry
import com.helios.mobile.domain.agent.verification.DefaultModelResultVerifier
import com.helios.mobile.domain.agent.memory.StartupRecoveryCoordinator
import com.helios.mobile.domain.agent.verification.DefaultResultVerifier
import com.helios.mobile.domain.agent.verification.ModelResultVerifier
import com.helios.mobile.domain.agent.verification.ResultVerifier
import com.helios.mobile.domain.profile.UserProfileRepository
import com.helios.mobile.domain.repository.ChatRepository
import com.helios.mobile.domain.repository.TaskExecutionRepository

/**
 * Manual dependency injection container scoped to the application process.
 */
interface AppContainer {
    val chatRepository: ChatRepository
    val taskExecutionRepository: TaskExecutionRepository
    val startupRecoveryCoordinator: StartupRecoveryCoordinator
    val agentOrchestrator: AgentOrchestrator
    val localModelRepository: LocalModelRepository
    val localRuntimeController: LocalRuntimeController
    val cloudConfigStore: CloudConfigStore
    val cloudTokenManager: CloudSessionTokenManager
    val allowDebugLoopbackHttp: Boolean
    val authRepository: AuthRepository
    val googleWebClientId: String
    val userProfileRepository: UserProfileRepository
    val foregroundActivityHost: LifecycleForegroundActivityHost
    val approvalCoordinator: ExecutionApprovalCoordinator
}

class DefaultAppContainer(context: Context) : AppContainer {

    private val appContext = context.applicationContext

    override val foregroundActivityHost: LifecycleForegroundActivityHost by lazy {
        LifecycleForegroundActivityHost()
    }

    override val approvalCoordinator: ExecutionApprovalCoordinator by lazy {
        InMemoryExecutionApprovalCoordinator()
    }

    override val allowDebugLoopbackHttp: Boolean =
        (appContext.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0

    override val cloudConfigStore: CloudConfigStore by lazy {
        PropertiesCloudConfigStore(
            configFile = File(appContext.filesDir, "cloud/cloud_endpoint.properties")
        )
    }

    private val isFirebaseSignedIn = AtomicBoolean(false)

    override val cloudTokenManager: CloudSessionTokenManager by lazy {
        SessionCloudAccessTokenProvider(
            backendTokenExchanger = { fetchFirebaseCloudToken(forceRefresh = false) },
            backendTokenRefresher = { fetchFirebaseCloudToken(forceRefresh = true) },
            isBackendAuthReady = { isFirebaseSignedIn.get() },
        )
    }

    override val googleWebClientId: String by lazy {
        runCatching { appContext.getString(R.string.default_web_client_id) }.getOrDefault("")
    }

    override val authRepository: AuthRepository by lazy {
        FirebaseAuthRepository(
            gateway = DefaultFirebaseAuthGateway(firebaseAuth = Firebase.auth),
            onSessionChanged = { isSignedIn ->
                isFirebaseSignedIn.set(isSignedIn)
                if (!isSignedIn) {
                    cloudTokenManager.clearSessionToken()
                } else {
                    cloudTokenManager.currentStatus()
                }
            },
        )
    }

    private val firestoreDatabase: FirebaseFirestore by lazy {
        FirebaseFirestore.getInstance(DefaultFirestoreGateway.FIRESTORE_DATABASE_ID)
    }

    override val userProfileRepository: UserProfileRepository by lazy {
        FirebaseUserProfileRepository(
            authRepository = authRepository,
            gateway = DefaultFirestoreGateway(firestore = firestoreDatabase),
        )
    }

    private suspend fun fetchFirebaseCloudToken(forceRefresh: Boolean): CloudAuthResult {
        return when (val result = authRepository.getIdToken(forceRefresh = forceRefresh)) {
            is AuthIdTokenResult.Success -> CloudAuthResult.Authorized(
                CloudAuthToken(
                    accessToken = result.token,
                    expiresAtEpochMs = result.expiresAtEpochMs,
                )
            )

            AuthIdTokenResult.SignedOut -> CloudAuthResult.Unavailable(
                "Sign in with Firebase in Account settings before using Cloud AI."
            )

            is AuthIdTokenResult.Failure -> CloudAuthResult.Failed(result.message)
        }
    }

    private val database: HeliosDatabase by lazy {
        HeliosDatabase.getInstance(appContext)
    }

    override val chatRepository: ChatRepository by lazy {
        ChatRepositoryImpl(chatMessageDao = database.chatMessageDao())
    }

    override val taskExecutionRepository: TaskExecutionRepository by lazy {
        TaskExecutionRepositoryImpl(database = database)
    }

    override val startupRecoveryCoordinator: StartupRecoveryCoordinator by lazy {
        StartupRecoveryCoordinator(taskExecutionRepository = taskExecutionRepository)
    }

    override val localModelRepository: LocalModelRepository by lazy {
        FileLocalModelRepository(
            modelsDir = File(appContext.filesDir, "models"),
            sourceOpener = ContentResolverModelSourceOpener(appContext),
            storageChecker = StatFsStorageSpaceChecker(),
            isModelInUse = { isLocalModelInUse() },
        )
    }

    private val localModelEngineExecutor: LiteRtLmLocalModelExecutor by lazy {
        LiteRtLmLocalModelExecutor(
            modelRepository = localModelRepository,
            sessionFactory = DefaultLiteRtEngineSessionFactory(),
            cacheDirForBackendProvider = { backend ->
                val subDir = when (backend) {
                    LocalExecutionBackend.CPU -> "litertlm/cpu"
                    LocalExecutionBackend.GPU -> "litertlm/gpu"
                }
                File(appContext.cacheDir, subDir).apply { mkdirs() }.absolutePath
            },
            telemetryLogger = { metricsLine ->
                Log.i("HeliosLocalLlm", metricsLine)
            },
        )
    }

    private fun isLocalModelInUse(): Boolean = localModelEngineExecutor.isModelInUse()

    private val systemToolsGateway: SystemToolsGateway by lazy {
        AndroidSystemToolsGateway(
            context = appContext,
            foregroundActivityProvider = foregroundActivityHost,
        )
    }

    private val taskPlanner: TaskPlanner by lazy {
        RuleBasedTaskPlanner(
            installedAppsProvider = { systemToolsGateway.listInstalledApps() }
        )
    }

    private val toolRegistry: ToolRegistry by lazy {
        DefaultToolRegistry(
            tools = listOf(
                CapabilityInfoTool(),
                DeviceInfoTool(gateway = systemToolsGateway),
                BatteryStatusTool(gateway = systemToolsGateway),
                NetworkStatusTool(gateway = systemToolsGateway),
                InstalledAppsTool(gateway = systemToolsGateway),
                LaunchAppTool(gateway = systemToolsGateway),
                ClipboardWriteTool(gateway = systemToolsGateway),
            )
        )
    }

    private val executionPolicy: ExecutionPolicy by lazy {
        DefaultExecutionPolicy()
    }

    private val resultVerifier: ResultVerifier by lazy {
        DefaultResultVerifier()
    }

    private val localModelExecutor: LocalModelExecutor
        get() = localModelEngineExecutor

    override val localRuntimeController: LocalRuntimeController
        get() = localModelEngineExecutor

    private val okHttpClient: OkHttpClient by lazy {
        OkHttpClient()
    }

    private val cloudModelExecutor: CloudModelExecutor by lazy {
        OkHttpCloudModelExecutor(
            baseClient = okHttpClient,
            configStore = cloudConfigStore,
            tokenProvider = cloudTokenManager,
            allowDebugLoopbackHttp = allowDebugLoopbackHttp,
            telemetryLogger = { metricsLine ->
                Log.i("HeliosCloudLlm", metricsLine)
            },
        )
    }

    private val networkStatusProvider: NetworkStatusProvider by lazy {
        AndroidNetworkStatusProvider(appContext)
    }

    private val routingContextProvider: RoutingContextProvider by lazy {
        DefaultRoutingContextProvider(
            localModelExecutor = localModelExecutor,
            cloudModelExecutor = cloudModelExecutor,
            networkStatusProvider = networkStatusProvider,
            constraintsProvider = {
                val cloudConfig = cloudConfigStore.currentConfig()
                RoutingConstraints(
                    allowCloudProcessing = cloudConfig.allowCloudProcessing,
                    allowUnclassifiedInCloud = cloudConfig.allowUnclassifiedInCloud,
                )
            },
        )
    }

    private val requestAnalyzer: RequestAnalyzer by lazy {
        RuleBasedRequestAnalyzer()
    }

    private val cahraRouter: CahraRouter by lazy {
        DefaultCahraRouter()
    }

    private val modelResultVerifier: ModelResultVerifier by lazy {
        DefaultModelResultVerifier()
    }

    private val toolExecutionAdapter: ToolExecutionAdapter by lazy {
        DefaultToolExecutionAdapter(
            toolRegistry = toolRegistry,
            executionPolicy = executionPolicy,
            resultVerifier = resultVerifier,
            maxSteps = DefaultAgentOrchestrator.DEFAULT_MAX_STEPS,
            approvalCoordinator = approvalCoordinator,
            taskExecutionRepository = taskExecutionRepository,
        )
    }

    override val agentOrchestrator: AgentOrchestrator by lazy {
        DefaultAgentOrchestrator(
            taskPlanner = taskPlanner,
            toolRegistry = toolRegistry,
            executionPolicy = executionPolicy,
            resultVerifier = resultVerifier,
            requestAnalyzer = requestAnalyzer,
            cahraRouter = cahraRouter,
            routingContextProvider = routingContextProvider,
            localModelExecutor = localModelExecutor,
            cloudModelExecutor = cloudModelExecutor,
            modelResultVerifier = modelResultVerifier,
            taskExecutionRepository = taskExecutionRepository,
            toolExecutionAdapter = toolExecutionAdapter
        )
    }
}
