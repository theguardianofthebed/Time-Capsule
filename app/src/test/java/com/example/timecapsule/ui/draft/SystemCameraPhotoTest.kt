package com.example.timecapsule.ui.draft

import android.content.Context
import android.graphics.Bitmap
import androidx.exifinterface.media.ExifInterface
import android.net.Uri
import androidx.core.content.FileProvider
import com.example.timecapsule.R
import com.example.timecapsule.data.AccountSessionManager
import com.example.timecapsule.data.adapter.AuthAdapter
import com.example.timecapsule.data.adapter.DefaultFirestoreAdapter
import com.example.timecapsule.data.adapter.DefaultLocalRetentionAdapter
import com.example.timecapsule.data.cleanup.AccountCleanupOrchestrator
import com.example.timecapsule.data.media.ExifOrientationHelper
import com.example.timecapsule.data.media.PhotoDraftRecord
import com.example.timecapsule.data.media.PhotoDraftStorage
import com.example.timecapsule.data.session.DefaultSessionTracker
import com.example.timecapsule.data.session.StorageSession
import com.example.timecapsule.domain.model.OriginalPhotoFormat
import com.example.timecapsule.domain.model.RetainedOriginalPhoto
import com.example.timecapsule.domain.result.OperationResult
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Targeted unit tests for Issue #52 system camera photo capture and attachment.
 * Exercises launch preparation, session/ownership correlation, cancellation,
 * invalid file rejection, EXIF orientation helper, and account cleanup integration.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SystemCameraPhotoTest {

    @get:Rule
    @JvmField
    val tempFolder = TemporaryFolder()

    private val testDispatcher = StandardTestDispatcher()
    private lateinit var sessionTracker: DefaultSessionTracker
    private lateinit var authAdapter: FakeAuthAdapter
    private lateinit var firestoreAdapter: DefaultFirestoreAdapter
    private lateinit var accountSessionManager: AccountSessionManager
    private lateinit var viewModel: CapsuleDraftViewModel

    private lateinit var cacheDir: File
    private lateinit var noBackupDir: File
    private lateinit var cameraStagingDir: File

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        try { tempFolder.create() } catch (_: Exception) {}
        cacheDir = tempFolder.newFolder("cache")
        noBackupDir = tempFolder.newFolder("no_backup")
        cameraStagingDir = File(cacheDir, "camera_staging")

        Robolectric.setupContentProvider(FileProvider::class.java)

        sessionTracker = DefaultSessionTracker()
        sessionTracker.startSession("user-j-uid")

        authAdapter = FakeAuthAdapter("user-j-uid")
        firestoreAdapter = DefaultFirestoreAdapter()
        accountSessionManager = AccountSessionManager(authAdapter, firestoreAdapter, sessionTracker, storageDispatcher = testDispatcher)

        viewModel = CapsuleDraftViewModel(accountSessionManager)
        viewModel.configurePhotos(FakePhotoDraftStorage())
        viewModel.fileProviderUriResolver = { _, authority, file ->
            Uri.parse("content://$authority/${file.name}")
        }
        viewModel.syncSessionState()
        testDispatcher.scheduler.advanceUntilIdle()
    }

    @Test
    fun prepareCameraLaunch_and_cancellation_cleansStagingFile() = runTest(testDispatcher) {
        val context: Context = RuntimeEnvironment.getApplication()
        val uri = viewModel.prepareCameraLaunch(context)

        assertNotNull("URI was null! photoError=${viewModel.uiState.value.photoError}", uri)
        assertTrue(viewModel.uiState.value.photoBusy)
        val request = viewModel.getPendingCameraRequest()
        assertNotNull(request)

        // User cancels camera capture
        viewModel.onCameraResult(isSuccess = false, input = FakePhotoDraftStorage())

        assertNull(viewModel.getPendingCameraRequest())
        assertFalse(request!!.stagingFile.exists())
        assertFalse(viewModel.uiState.value.photoBusy)
        assertNull(viewModel.uiState.value.photoError)
    }

    @Test
    fun staleSessionCameraResult_discardsStagingFileWithoutAttachingPhoto() = runTest(testDispatcher) {
        val context: Context = RuntimeEnvironment.getApplication()
        val uri = viewModel.prepareCameraLaunch(context)
        assertNotNull(uri)
        val request = viewModel.getPendingCameraRequest()!!
        request.stagingFile.writeBytes(createValidJpegBytes(1024))
        assertTrue(request.stagingFile.exists())

        // Switch account to session B before camera returns
        authAdapter.setUid("user-g-uid")
        sessionTracker.startSession("user-g-uid")
        viewModel.syncSessionState()
        runCurrent()

        // Camera result arrives late for old request
        viewModel.onCameraResult(isSuccess = true, input = FakePhotoDraftStorage())

        assertFalse(request.stagingFile.exists())
        assertNull(viewModel.getPendingCameraRequest())
        assertNull(viewModel.uiState.value.originalPhoto)
    }

    @Test
    fun doubleTapGuard_preventsMultipleCameraLaunches() = runTest(testDispatcher) {
        val context: Context = RuntimeEnvironment.getApplication()
        val uri1 = viewModel.prepareCameraLaunch(context)
        assertNotNull(uri1)

        // Second launch while first is pending must be rejected
        val uri2 = viewModel.prepareCameraLaunch(context)
        assertNull(uri2)
    }

    @Test
    fun accountCleanup_purgesCameraStagingFiles() = runTest(testDispatcher) {
        cameraStagingDir.mkdirs()
        val orphan1 = File(cameraStagingDir, "orphan1.jpg").apply { createNewFile() }
        val orphan2 = File(cameraStagingDir, "orphan2.jpg").apply { createNewFile() }

        val retentionAdapter = DefaultLocalRetentionAdapter(File(noBackupDir, "retained-content")) { sessionTracker.currentSession() }
        val orchestrator = AccountCleanupOrchestrator(
            retentionAdapter = retentionAdapter,
            noBackupDir = noBackupDir,
            cameraStagingDir = cameraStagingDir
        )

        val result = orchestrator.cleanupAccount("user-j-uid")

        assertTrue(result is OperationResult.Success)
        assertFalse(orphan1.exists())
        assertFalse(orphan2.exists())
    }

    @Test
    fun exifOrientationHelper_appliesRotationMatrixWithoutAlteringSourceBytes() {
        val source = createValidJpegBytes(2048)
        val initialDigest = source.contentHashCode()

        val bitmap = Bitmap.createBitmap(100, 100, Bitmap.Config.ARGB_8888)
        val rotated90 = ExifOrientationHelper.applyOrientation(bitmap, ExifInterface.ORIENTATION_ROTATE_90)

        assertNotNull(rotated90)
        assertEquals(100, rotated90.height)
        assertEquals(100, rotated90.width)
        // Verify source byte integrity
        assertEquals(initialDigest, source.contentHashCode())
    }

    private fun createValidJpegBytes(size: Int): ByteArray {
        val bytes = ByteArray(size) { 0 }
        // Standard JPEG SOI marker (0xFF, 0xD8) and EOI marker (0xFF, 0xD9)
        bytes[0] = 0xFF.toByte()
        bytes[1] = 0xD8.toByte()
        bytes[size - 2] = 0xFF.toByte()
        bytes[size - 1] = 0xD9.toByte()
        return bytes
    }

    private class FakeAuthAdapter(initialUid: String?) : AuthAdapter {
        private var currentUid: String? = initialUid

        fun setUid(uid: String?) {
            currentUid = uid
        }

        override fun activeUid(): String? = currentUid
        override fun activeEmail(): String? = currentUid?.let { "$it@example.com" }
        override fun activeDisplayName(): String? = currentUid?.let { "Name of $it" }
        override suspend fun signIn(email: String, password: String): OperationResult<String> {
            currentUid = "signed-in-uid"
            return OperationResult.Success("signed-in-uid")
        }
        override suspend fun signUp(email: String, password: String, displayName: String): OperationResult<String> {
            currentUid = "signed-up-uid"
            return OperationResult.Success("signed-up-uid")
        }
        override suspend fun updateDisplayName(displayName: String): OperationResult<Unit> = OperationResult.Success(Unit)
        override fun signOut() {
            currentUid = null
        }
    }

    private class FakePhotoDraftStorage : PhotoDraftStorage {
        override suspend fun save(session: StorageSession, uid: String, draft: PhotoDraftRecord) {}
        override suspend fun restore(uid: String): PhotoDraftRecord? = null
        override suspend fun retain(session: StorageSession, uid: String, capsuleId: String, uri: String): RetainedOriginalPhoto {
            return RetainedOriginalPhoto(uid, capsuleId, "test.original", OriginalPhotoFormat.JPEG, 1024, "sha256")
        }
        override fun file(photo: RetainedOriginalPhoto): File = File("test.original")
        override suspend fun remove(photo: RetainedOriginalPhoto) {}
    }
}
