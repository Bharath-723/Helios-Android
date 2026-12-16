package com.helios.mobile.data.firestore

import com.helios.mobile.data.auth.FakeFirebaseAuthGateway
import com.helios.mobile.data.auth.FirebaseAuthRepository
import com.helios.mobile.data.remote.cloud.PropertiesCloudConfigStore
import com.helios.mobile.data.remote.cloud.SessionCloudAccessTokenProvider
import com.helios.mobile.domain.auth.AuthProviderId
import com.helios.mobile.domain.auth.AuthUser
import com.helios.mobile.domain.profile.CloudPreferences
import com.helios.mobile.domain.profile.FirestoreErrorCode
import com.helios.mobile.domain.profile.ProfileResult
import com.helios.mobile.presentation.cloud.CloudSettingsViewModel
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.TimeoutCancellationException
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
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class FirebaseUserProfileRepositoryTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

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
    fun `signed out operations return SIGNED_OUT without calling Firestore gateway`() = runTest(testDispatcher) {
        val authRepo = FirebaseAuthRepository(
            gateway = FakeFirebaseAuthGateway(initialUser = null),
            scope = TestScope(testDispatcher),
        )
        val firestoreGateway = FakeFirestoreGateway()
        val repo = FirebaseUserProfileRepository(authRepository = authRepo, gateway = firestoreGateway)

        val ensureRes = repo.ensureProfileExists()
        assertEquals(FirestoreErrorCode.SIGNED_OUT, (ensureRes as ProfileResult.Failure).code)
        assertEquals(FirestoreErrorCode.SIGNED_OUT, (repo.getProfile() as ProfileResult.Failure).code)
        assertEquals(FirestoreErrorCode.SIGNED_OUT, (repo.updateProfile("A", null) as ProfileResult.Failure).code)
        assertEquals(FirestoreErrorCode.SIGNED_OUT, (repo.getCloudPreferences() as ProfileResult.Failure).code)
        assertEquals(
            FirestoreErrorCode.SIGNED_OUT,
            (repo.saveCloudPreferences(true, true, false, "gemini-3.5-flash-lite") as ProfileResult.Failure).code,
        )
        assertEquals(0, firestoreGateway.totalCalls)
    }

    @Test
    fun `ensureProfileExists creates once and never overwrites existing profile on session restoration`() =
        runTest(testDispatcher) {
            val authUser = AuthUser(
                uid = "uid-owner-1",
                email = "owner@helios.ai",
                displayName = "Original Auth Name",
                photoUrl = "https://example.com/original.png",
                providers = setOf(AuthProviderId.GOOGLE),
            )
            val authRepo = FirebaseAuthRepository(
                gateway = FakeFirebaseAuthGateway(initialUser = authUser),
                scope = TestScope(testDispatcher),
            )
            val firestoreGateway = FakeFirestoreGateway()
            val repo = FirebaseUserProfileRepository(authRepository = authRepo, gateway = firestoreGateway)

            val created = (repo.ensureProfileExists() as ProfileResult.Success).data
            assertEquals("uid-owner-1", created.uid)
            assertEquals("Original Auth Name", created.displayName)
            assertEquals(1_000L, created.createdAtEpochMs)

            // User updates displayName in profile
            val updated = (repo.updateProfile("Custom Profile Name", null) as ProfileResult.Success).data
            assertEquals("Custom Profile Name", updated.displayName)
            assertEquals(1_000L, updated.createdAtEpochMs)
            assertTrue((updated.updatedAtEpochMs ?: 0L) > 1_000L)

            // Simulate subsequent session restoration calling ensureProfileExists() again:
            // existing displayName and createdAt must remain untouched.
            val restored = (repo.ensureProfileExists() as ProfileResult.Success).data
            assertEquals("Custom Profile Name", restored.displayName)
            assertEquals(1_000L, restored.createdAtEpochMs)
        }

    @Test
    fun `missing profile returns null and missing preferences return cloud-disabled defaults without persisting`() =
        runTest(testDispatcher) {
            val authUser = AuthUser(uid = "uid-owner-2", email = "u2@helios.ai")
            val authRepo = FirebaseAuthRepository(
                gateway = FakeFirebaseAuthGateway(initialUser = authUser),
                scope = TestScope(testDispatcher),
            )
            val firestoreGateway = FakeFirestoreGateway()
            val repo = FirebaseUserProfileRepository(authRepository = authRepo, gateway = firestoreGateway)

            val missingProfile = repo.getProfile() as ProfileResult.Success
            assertNull(missingProfile.data)

            val missingPrefs = (repo.getCloudPreferences() as ProfileResult.Success).data
            assertEquals("uid-owner-2", missingPrefs.uid)
            assertFalse(missingPrefs.cloudEnabled)
            assertFalse(missingPrefs.allowCloudProcessing)
            assertFalse(missingPrefs.allowUnclassifiedInCloud)
            assertEquals("", missingPrefs.preferredCloudModelId)
            assertNull(firestoreGateway.storedPreferences["uid-owner-2"])

            val savedPrefs = (repo.saveCloudPreferences(
                cloudEnabled = true,
                allowCloudProcessing = true,
                allowUnclassifiedInCloud = false,
                preferredCloudModelId = "gemini-3.5-flash-lite",
            ) as ProfileResult.Success).data
            assertEquals("uid-owner-2", savedPrefs.uid)
            assertTrue(savedPrefs.cloudEnabled)
            assertTrue(savedPrefs.allowCloudProcessing)
            assertFalse(savedPrefs.allowUnclassifiedInCloud)
            assertEquals("gemini-3.5-flash-lite", savedPrefs.preferredCloudModelId)

            // Sign-out must NOT delete Firestore documents
            authRepo.signOut()
            assertTrue(firestoreGateway.storedPreferences.containsKey("uid-owner-2"))
        }

    @Test
    fun `permission denied offline and length validation map to typed FirestoreErrorCode without raw exceptions`() =
        runTest(testDispatcher) {
            val authUser = AuthUser(uid = "uid-owner-3", email = "u3@helios.ai")
            val authRepo = FirebaseAuthRepository(
                gateway = FakeFirebaseAuthGateway(initialUser = authUser),
                scope = TestScope(testDispatcher),
            )
            val firestoreGateway = FakeFirestoreGateway()
            val repo = FirebaseUserProfileRepository(authRepository = authRepo, gateway = firestoreGateway)

            // Length validation rejects locally
            val longName = repo.updateProfile("a".repeat(CloudPreferences.MAX_DISPLAY_NAME_LENGTH + 1), null)
            assertEquals(FirestoreErrorCode.INVALID_DATA, (longName as ProfileResult.Failure).code)

            // Permission denied
            firestoreGateway.nextError = RuntimeException("PERMISSION_DENIED: Missing or insufficient permissions.")
            val permDenied = repo.getProfile() as ProfileResult.Failure
            assertEquals(FirestoreErrorCode.PERMISSION_DENIED, permDenied.code)

            // Offline / unavailable
            firestoreGateway.nextError = RuntimeException("UNAVAILABLE: Failed to get document because the client is offline.")
            val offline = repo.getCloudPreferences() as ProfileResult.Failure
            assertEquals(FirestoreErrorCode.UNAVAILABLE, offline.code)

            // Transaction failure then successful retry on next call
            firestoreGateway.nextError = RuntimeException("UNAVAILABLE: Transaction requires network.")
            val txFail = repo.ensureProfileExists() as ProfileResult.Failure
            assertEquals(FirestoreErrorCode.UNAVAILABLE, txFail.code)

            val txRetrySuccess = repo.ensureProfileExists() as ProfileResult.Success
            assertEquals("uid-owner-3", txRetrySuccess.data.uid)
        }

    @Test
    fun `CloudSettingsViewModel syncs only non-secret preference fields on explicit save and keeps local baseUrl intact`() =
        runTest(testDispatcher) {
            val authUser = AuthUser(uid = "uid-sync-1", email = "sync@helios.ai")
            val authRepo = FirebaseAuthRepository(
                gateway = FakeFirebaseAuthGateway(initialUser = authUser),
                scope = TestScope(testDispatcher),
            )
            val firestoreGateway = FakeFirestoreGateway()
            val profileRepo = FirebaseUserProfileRepository(authRepository = authRepo, gateway = firestoreGateway)
            val configStore = PropertiesCloudConfigStore(File(tempFolder.root, "cloud/endpoint.properties"))
            val tokenProvider = SessionCloudAccessTokenProvider()
            val viewModel = CloudSettingsViewModel(
                configStore = configStore,
                tokenManager = tokenProvider,
                allowDebugLoopbackHttp = false,
                userProfileRepository = profileRepo,
                ioDispatcher = testDispatcher,
            )
            val collectJob = backgroundScope.launch(testDispatcher) { viewModel.uiState.collect {} }

            val ok = viewModel.saveSettings(
                baseUrlInput = "https://gateway.helios.example",
                modelIdInput = "gemini-3.5-flash-lite",
                enabled = true,
                allowCloudProcessing = true,
                allowUnclassifiedInCloud = false,
                connectTimeoutMsInput = "8000",
                streamIdleTimeoutMsInput = "25000",
                rawSessionToken = "",
            )
            assertTrue(ok)
            assertEquals("https://gateway.helios.example", configStore.currentConfig().baseUrl)

            val synced = firestoreGateway.storedPreferences["uid-sync-1"]!!
            assertEquals("uid-sync-1", synced.uid)
            assertTrue(synced.cloudEnabled)
            assertTrue(synced.allowCloudProcessing)
            assertFalse(synced.allowUnclassifiedInCloud)
            assertEquals("gemini-3.5-flash-lite", synced.preferredCloudModelId)

            collectJob.cancel()
        }
}

private class FakeFirestoreGateway : FirestoreGateway {
    val storedProfiles = linkedMapOf<String, FirestoreUserProfileDto>()
    val storedPreferences = linkedMapOf<String, FirestoreCloudPreferencesDto>()
    var totalCalls = 0
    var nextError: Throwable? = null
    private var clockMs = 1_000L

    private fun checkError() {
        nextError?.let {
            nextError = null
            throw it
        }
    }

    override suspend fun ensureProfileIfAbsent(
        uid: String,
        displayName: String?,
        email: String?,
        photoUrl: String?,
    ): FirestoreUserProfileDto {
        totalCalls++
        checkError()
        val existing = storedProfiles[uid]
        if (existing != null) return existing
        val created = FirestoreUserProfileDto(
            uid = uid,
            displayName = displayName,
            email = email,
            photoUrl = photoUrl,
            createdAtEpochMs = clockMs,
            updatedAtEpochMs = clockMs,
        )
        storedProfiles[uid] = created
        return created
    }

    override suspend fun getProfile(uid: String): FirestoreUserProfileDto? {
        totalCalls++
        checkError()
        return storedProfiles[uid]
    }

    override suspend fun updateProfileFields(
        uid: String,
        displayName: String?,
        photoUrl: String?,
    ): FirestoreUserProfileDto {
        totalCalls++
        checkError()
        val existing = storedProfiles[uid] ?: error("Missing profile for $uid")
        clockMs += 500L
        val updated = existing.copy(
            displayName = displayName,
            photoUrl = photoUrl,
            updatedAtEpochMs = clockMs,
        )
        storedProfiles[uid] = updated
        return updated
    }

    override suspend fun getCloudPreferences(uid: String): FirestoreCloudPreferencesDto? {
        totalCalls++
        checkError()
        return storedPreferences[uid]
    }

    override suspend fun saveCloudPreferences(
        uid: String,
        cloudEnabled: Boolean,
        allowCloudProcessing: Boolean,
        allowUnclassifiedInCloud: Boolean,
        preferredCloudModelId: String,
    ): FirestoreCloudPreferencesDto {
        totalCalls++
        checkError()
        clockMs += 500L
        val dto = FirestoreCloudPreferencesDto(
            uid = uid,
            cloudEnabled = cloudEnabled,
            allowCloudProcessing = allowCloudProcessing,
            allowUnclassifiedInCloud = allowUnclassifiedInCloud,
            preferredCloudModelId = preferredCloudModelId,
            updatedAtEpochMs = clockMs,
        )
        storedPreferences[uid] = dto
        return dto
    }
}
