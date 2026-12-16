package com.helios.mobile.data.remote.cloud

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.helios.mobile.data.local.HeliosDatabase
import com.helios.mobile.data.repository.ChatRepositoryImpl
import com.helios.mobile.domain.agent.execution.UnavailableLocalModelExecutor
import com.helios.mobile.domain.agent.orchestrator.DefaultAgentOrchestrator
import com.helios.mobile.domain.agent.planner.RuleBasedTaskPlanner
import com.helios.mobile.domain.agent.policy.DefaultExecutionPolicy
import com.helios.mobile.domain.agent.routing.DefaultCahraRouter
import com.helios.mobile.domain.agent.routing.DefaultRoutingContextProvider
import com.helios.mobile.domain.agent.routing.NetworkStatusProvider
import com.helios.mobile.domain.agent.routing.model.ModelAvailability
import com.helios.mobile.domain.agent.routing.model.NetworkAvailability
import com.helios.mobile.domain.agent.routing.model.RoutingConstraints
import com.helios.mobile.domain.agent.tool.CapabilityInfoTool
import com.helios.mobile.domain.agent.tool.DefaultToolRegistry
import com.helios.mobile.domain.agent.verification.DefaultResultVerifier
import com.helios.mobile.domain.cloud.CloudAuthConfig
import com.helios.mobile.domain.cloud.CloudEndpointConfig
import com.helios.mobile.domain.model.MessageRole
import com.helios.mobile.presentation.chat.ChatViewModel
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.Executors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class OkHttpCloudModelExecutorInstrumentedTest {

    private lateinit var database: HeliosDatabase
    private lateinit var cloudDir: File

    @Before
    fun setUp() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        database = Room.inMemoryDatabaseBuilder(context, HeliosDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        cloudDir = File(context.cacheDir, "instrumented_cloud_test").apply {
            deleteRecursively()
            mkdirs()
        }
    }

    @After
    fun tearDown() {
        database.close()
        cloudDir.deleteRecursively()
    }

    @Test
    fun androidNetworkStatusProviderReturnsTypedAvailabilitySafely() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val provider = AndroidNetworkStatusProvider(context)
        val availability = provider.currentAvailability()
        assertTrue(
            availability is NetworkAvailability.Available ||
                availability is NetworkAvailability.Unavailable
        )
    }

    @Test
    fun cloudSseStreamsFromLoopbackProxyAndPersistsOnceInRoomOnDevice(): Unit = runBlocking<Unit> {
        val serverSocket = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val port = serverSocket.localPort
        val serverExecutor = Executors.newSingleThreadExecutor()

        val serverFuture = serverExecutor.submit {
            serverSocket.accept().use { client ->
                val reader = client.getInputStream().bufferedReader()
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.isEmpty()) break
                }
                val body =
                    "data: {\"model\":\"device-proxy-model\",\"choices\":[{\"delta\":{\"content\":\"Device \"}}]}\n\n" +
                        "data: {\"model\":\"device-proxy-model\",\"choices\":[{\"delta\":{\"content\":\"SSE OK\"}}]}\n\n" +
                        "data: [DONE]\n\n"
                val response =
                    "HTTP/1.1 200 OK\r\n" +
                        "Content-Type: text/event-stream; charset=utf-8\r\n" +
                        "Connection: close\r\n\r\n" +
                        body
                client.getOutputStream().write(response.toByteArray(Charsets.UTF_8))
                client.getOutputStream().flush()
            }
        }

        try {
            val configStore = PropertiesCloudConfigStore(File(cloudDir, "cloud.properties")).apply {
                updateConfig {
                    CloudEndpointConfig(
                        baseUrl = "http://127.0.0.1:$port",
                        modelId = "device-proxy-model",
                        enabled = true,
                        allowCloudProcessing = true,
                        allowUnclassifiedInCloud = true,
                        authConfig = CloudAuthConfig.BearerSessionAuth(),
                    )
                }
            }
            val tokenProvider = SessionCloudAccessTokenProvider().apply {
                setSessionToken("device-test-token")
            }
            val executor = OkHttpCloudModelExecutor(
                baseClient = OkHttpClient(),
                configStore = configStore,
                tokenProvider = tokenProvider,
                allowDebugLoopbackHttp = true,
            )
            assertTrue(executor.availability() is ModelAvailability.Available)

            val repository = ChatRepositoryImpl(database.chatMessageDao())
            val orchestrator = DefaultAgentOrchestrator(
                taskPlanner = RuleBasedTaskPlanner(),
                toolRegistry = DefaultToolRegistry(listOf(CapabilityInfoTool())),
                executionPolicy = DefaultExecutionPolicy(),
                resultVerifier = DefaultResultVerifier(),
                cahraRouter = DefaultCahraRouter(),
                routingContextProvider = DefaultRoutingContextProvider(
                    localModelExecutor = UnavailableLocalModelExecutor(),
                    cloudModelExecutor = executor,
                    networkStatusProvider = object : NetworkStatusProvider {
                        override fun currentAvailability(): NetworkAvailability = NetworkAvailability.Available()
                    },
                    constraintsProvider = {
                        RoutingConstraints(allowCloudProcessing = true, allowUnclassifiedInCloud = true)
                    },
                ),
                cloudModelExecutor = executor,
            )

            val viewModel = ChatViewModel(repository, orchestrator)
            val collectJob = launch(Dispatchers.Main) { viewModel.uiState.collect {} }

            withTimeout(5_000L) {
                viewModel.uiState.first { !it.isLoading }
            }
            assertTrue(viewModel.sendMessage("Analyze Android connectivity"))
            withTimeout(5_000L) {
                viewModel.uiState.first { !it.isProcessing && it.messages.size == 2 }
            }

            assertNull(viewModel.uiState.value.streamingResponse)
            val savedEntities = database.chatMessageDao().observeMessages().first()
            val saved = repository.observeMessages().first()
            assertEquals(2, savedEntities.size)
            assertEquals(2, saved.size)
            assertEquals(MessageRole.USER, saved[0].role)
            assertEquals(MessageRole.ASSISTANT, saved[1].role)
            assertEquals("Device SSE OK", saved[1].text)

            collectJob.cancel()
            serverFuture.get(2, java.util.concurrent.TimeUnit.SECONDS)
        } finally {
            serverSocket.close()
            serverExecutor.shutdownNow()
        }
    }
}
