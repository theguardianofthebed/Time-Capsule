package com.example.timecapsule.ui.draft

import android.content.Context
import android.content.ContextWrapper
import android.graphics.Color
import android.net.Uri
import android.os.Looper
import com.example.timecapsule.data.media.AndroidPhotoInput
import com.example.timecapsule.ui.s07.S07CapsuleDetailFragment
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import java.io.IOException
import java.security.MessageDigest
import org.robolectric.annotation.GraphicsMode
import com.example.timecapsule.data.media.CameraStaging
import androidx.core.content.FileProvider
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import com.example.timecapsule.R
import com.example.timecapsule.data.AccountSessionManager
import com.example.timecapsule.data.adapter.AuthAdapter
import com.example.timecapsule.data.adapter.DefaultFirestoreAdapter
import com.example.timecapsule.data.adapter.DefaultLocalRetentionAdapter
import com.example.timecapsule.data.cleanup.AccountCleanupOrchestrator
import com.example.timecapsule.data.media.PhotoDraftRecord
import com.example.timecapsule.data.media.PhotoDraftStorage
import com.example.timecapsule.data.session.DefaultSessionTracker
import com.example.timecapsule.data.session.StorageSession
import com.example.timecapsule.domain.model.OriginalPhotoFormat
import com.example.timecapsule.domain.model.RetainedOriginalPhoto
import com.example.timecapsule.domain.result.OperationResult
import com.example.timecapsule.ui.ViewModelFactory
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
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
import org.robolectric.Shadows
import org.robolectric.annotation.Config

/**
 * Exercises the production camera preparation barrier, attachment importer, journal, display decoders
 * and staging cleanup. Gates suspend individual storage boundaries to reproduce ownership races.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35])
class SystemCameraPhotoTest {

    @get:Rule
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

    private val storage = FakePhotoDraftStorage()

    @After fun releaseMain() {
        if (::viewModel.isInitialized) {
            viewModel.getPendingCameraRequest()?.let { viewModel.cancelCamera(it.requestId) }
        }
        Dispatchers.resetMain()
    }

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        cacheDir = tempFolder.newFolder("cache")
        noBackupDir = tempFolder.newFolder("no_backup")
        cameraStagingDir = File(cacheDir, "camera_staging")

        val authority = "${context.packageName}.camera.fileprovider"
        val provider = requireNotNull(context.packageManager.resolveContentProvider(authority,
            android.content.pm.PackageManager.GET_META_DATA))
        Robolectric.buildContentProvider(FileProvider::class.java).create(provider)
        CameraStaging.uriResolver = { _, auth, file -> Uri.parse("content://$auth/${file.name}") }
        sessionTracker = DefaultSessionTracker()
        sessionTracker.startSession("user-j-uid")

        authAdapter = FakeAuthAdapter("user-j-uid")
        firestoreAdapter = DefaultFirestoreAdapter()
        accountSessionManager = AccountSessionManager(authAdapter, firestoreAdapter, sessionTracker, storageDispatcher = testDispatcher)

        viewModel = CapsuleDraftViewModel(accountSessionManager)
        viewModel.configurePhotos(storage)
        viewModel.syncSessionState()
        testDispatcher.scheduler.advanceUntilIdle()
    }

    @Test
    fun prepareCameraLaunch_and_cancellation_cleansStagingFile() = runTest(testDispatcher) {
        val context: Context = RuntimeEnvironment.getApplication()
        val uri = viewModel.prepareCameraLaunch(context)?.also { assertTrue(viewModel.claimCameraLaunch(it)) }

        assertNotNull("URI was null! photoError=${viewModel.uiState.value.photoError}", uri)
        assertTrue(viewModel.uiState.value.photoBusy)
        val request = viewModel.getPendingCameraRequest()
        assertNotNull(request)

        // User cancels camera capture
        viewModel.onCameraResult(request!!.requestId, isSuccess = false, input = FakePhotoDraftStorage())

        assertNull(viewModel.getPendingCameraRequest())
        assertFalse(request!!.stagingFile.exists())
        assertFalse(viewModel.uiState.value.photoBusy)
        assertNull(viewModel.uiState.value.photoError)
    }

    @Test
    fun staleSessionCameraResult_discardsStagingFileWithoutAttachingPhoto() = runTest(testDispatcher) {
        val context: Context = RuntimeEnvironment.getApplication()
        val uri = viewModel.prepareCameraLaunch(context)?.also { assertTrue(viewModel.claimCameraLaunch(it)) }
        assertNotNull(uri)
        val request = viewModel.getPendingCameraRequest()!!
        request.stagingFile.writeBytes(jpeg())
        assertTrue(request.stagingFile.exists())

        // Switch account to session B before camera returns
        authAdapter.setUid("user-g-uid")
        sessionTracker.startSession("user-g-uid")
        viewModel.syncSessionState()
        runCurrent()

        // Camera result arrives late for old request
        viewModel.onCameraResult(request.requestId, isSuccess = true, input = FakePhotoDraftStorage())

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

    private val context: Context get() = RuntimeEnvironment.getApplication()

    /** A decodable two-color 48 x 24 JPEG with orientation 6 in its EXIF directory. */
    private fun jpeg() = requireNotNull(javaClass.getResourceAsStream("/camera/red-blue-rotated.jpg")).use { it.readBytes() }

    @Test fun suspendedSaveClaimsExactlyOneLaunch() = runTest(testDispatcher) {
        val gate = CompletableDeferred<Unit>()
        storage.saveGate = gate
        val first = async { viewModel.prepareCameraLaunch(context) }
        runCurrent()
        val second = async { viewModel.prepareCameraLaunch(context) }
        runCurrent()
        val claimed = viewModel.uiState.value.photoBusy
        val rejected = second.isCompleted
        gate.complete(Unit)
        assertNotNull(first.await())
        assertNull(second.await())
        assertTrue(claimed && rejected)
        assertTrue(viewModel.getPendingCameraRequest()!!.stagingFile.isFile)
    }

    @Test fun discardedDraftCannotLaunchAfterSaveReturns() = runTest(testDispatcher) {
        val gate = CompletableDeferred<Unit>()
        storage.saveGate = gate
        val preparing = async { viewModel.prepareCameraLaunch(context) }
        runCurrent()
        viewModel.discardDraft()
        gate.complete(Unit)
        assertNull(preparing.await())
        assertNull(viewModel.getPendingCameraRequest())
    }

    @Test fun sameUidNewGenerationCannotLaunchAfterSaveReturns() = runTest(testDispatcher) {
        val gate = CompletableDeferred<Unit>()
        storage.saveGate = gate
        val preparing = async { viewModel.prepareCameraLaunch(context) }
        runCurrent()
        sessionTracker.clearSession()
        sessionTracker.startSession("user-j-uid")
        gate.complete(Unit)
        assertNull(preparing.await())
    }

    @Test fun journalFailureAllowsRetryAndPreservesDraft() = runTest(testDispatcher) {
        viewModel.updateText("keep")
        runCurrent()
        storage.failSave = true
        assertNull(viewModel.prepareCameraLaunch(context))
        assertFalse(viewModel.uiState.value.photoBusy)
        assertEquals(R.string.photo_save_failure, viewModel.uiState.value.photoError)
        storage.failSave = false
        assertNotNull(viewModel.prepareCameraLaunch(context))
        assertEquals("keep", viewModel.uiState.value.text)
    }

    @Test fun ordinarySavesCaptureBothInvocationSnapshots() = runTest(testDispatcher) {
        viewModel.updateText("first")
        viewModel.updateText("second")
        runCurrent()
        assertEquals(listOf("first", "second"), storage.saved.map { it.text })
    }

    @Test fun cleanupEnumerationFailureKeepsAccountObligation() = runTest(testDispatcher) {
        cameraStagingDir.writeText("unlistable")
        val cleaner = AccountCleanupOrchestrator(
            DefaultLocalRetentionAdapter(File(noBackupDir, "retained")) { sessionTracker.currentSession() },
            noBackupDir = noBackupDir, cameraStagingDir = cameraStagingDir
        )
        assertTrue(cleaner.cleanupAccount("user-j-uid") is OperationResult.Unavailable)
        assertTrue(cleaner.hasPendingCleanup())
    }

    @Test fun cameraCreatesWritablePrivateOutputBeforeLaunch() = runTest(testDispatcher) {
        assertNotNull(viewModel.prepareCameraLaunch(context))
        assertTrue(viewModel.getPendingCameraRequest()!!.stagingFile.isFile)
    }

    @Test fun rotatedPreviewAndDetailKeepActualRetainedOriginal() = runBlocking {
        val input = AndroidPhotoInput(context)
        val request = captureForTest()
        val bytes = jpeg()
        request.stagingFile.writeBytes(bytes)
        val uid = request.uid
        val original = input.retain(StorageSession(request.session, accountSessionManager::currentSession),
            uid, request.capsuleId, request.contentUri.toString())
        val digest = MessageDigest.getInstance("SHA-256")
        val expected = digest.digest(bytes).joinToString("") { "%02x".format(it) }
        val file = input.file(original)
        for (display in listOf(input.preview(original), S07CapsuleDetailFragment().decodePhoto(file.readBytes()))) {
            val bitmap = requireNotNull(display)
            assertEquals(24, bitmap.width)
            assertEquals(48, bitmap.height)
            assertTrue(Color.red(bitmap.getPixel(12, 6)) > 200)
            assertTrue(Color.blue(bitmap.getPixel(12, 42)) > 200)
        }
        assertEquals(expected, original.sha256)
        assertEquals(expected, digest.digest(file.readBytes()).joinToString("") { "%02x".format(it) })
    }

    /** Obtains the production FileProvider URI through normal preparation. */
    private suspend fun captureForTest(): PendingCameraRequest {
        val request = requireNotNull(viewModel.prepareCameraLaunch(context))
        assertTrue(viewModel.claimCameraLaunch(request))
        return request
    }

    /** Real, complete JPEG padded to the exact limit using legal JPEG comment segments. */
    private fun jpegAtLimit(): ByteArray {
        val source = jpeg()
        return java.io.ByteArrayOutputStream().apply {
            write(source, 0, 2)
            var remaining = 5 * 1024 * 1024 - source.size
            while (remaining > 0) {
                val segment = minOf(remaining, 65000)
                write(0xff)
                write(0xfe)
                write((segment - 2) shr 8)
                write((segment - 2) and 255)
                write(ByteArray(segment - 4))
                remaining -= segment
            }
            write(source, 2, source.size - 2)
        }.toByteArray()
    }

    /** Camera output goes through the manifest provider, Android decoder, real store and journal. */
    @Test fun actualCameraBytesReplaceOnlyAfterValidationAndDurableSave() = runTest(testDispatcher) {
        val input = AndroidPhotoInput(context)
        viewModel = CapsuleDraftViewModel(accountSessionManager)
        viewModel.configurePhotos(input, restore = false)
        suspend fun import(bytes: ByteArray?) {
            val request = captureForTest()
            if (bytes == null) request.stagingFile.delete() else request.stagingFile.writeBytes(bytes)
            viewModel.onCameraResult(request.requestId, true, input)
            viewModel.uiState.first { !it.photoBusy }
            runCurrent()
            assertFalse(request.stagingFile.exists())
        }
        import(jpegAtLimit())
        val first = requireNotNull(viewModel.uiState.value.originalPhoto)
        assertEquals(5242880L, first.sizeBytes)
        assertEquals(first, input.restore(first.ownerUid)?.photo)
        assertTrue(viewModel.validateS04Content() is OperationResult.Success)
        val png = requireNotNull(javaClass.getResourceAsStream("/camera/one.png")).use { it.readBytes() }
        for (invalid in listOf(null, byteArrayOf(), png, jpegAtLimit() + 0.toByte(), byteArrayOf(1, 2, 3))) {
            import(invalid)
            assertNotNull(viewModel.uiState.value.photoError)
            assertEquals(first, viewModel.uiState.value.originalPhoto)
            assertEquals(first, input.restore(first.ownerUid)?.photo)
            assertTrue(input.file(first).exists())
        }
        import(jpeg())
        val replacement = requireNotNull(viewModel.uiState.value.originalPhoto)
        assertFalse(first == replacement)
        assertEquals(replacement, input.restore(first.ownerUid)?.photo)
        assertFalse(input.file(first).exists())
        assertTrue(input.file(replacement).isFile)
    }

    /** An import owns its source until retain returns, even after its draft is discarded. */
    @Test fun duplicateAndDiscardWhileImporterIsReading() = runTest(testDispatcher) {
        val gate = CompletableDeferred<Unit>()
        val request = captureForTest()
        request.stagingFile.writeBytes(jpeg())
        val input = object : PhotoDraftStorage by storage {
            var reads = 0
            override suspend fun retain(session: StorageSession, uid: String, capsuleId: String, uri: String): RetainedOriginalPhoto {
                reads++
                gate.await()
                throw IOException("interrupted import")
            }
        }
        viewModel.onCameraResult(request.requestId, true, input)
        viewModel.onCameraResult(request.requestId, true, input)
        runCurrent()
        viewModel.discardDraft()
        val stillReadable = request.stagingFile.isFile
        gate.complete(Unit)
        runCurrent()
        assertEquals(1, input.reads)
        assertTrue(stillReadable)
        assertFalse(request.stagingFile.exists())
        assertNull(viewModel.uiState.value.photoError)
    }

    /** Foreground cleanup keeps live leases. Retirement waits until the reader releases its source. */
    @Test fun accountCleanupWaitsForImporterAfterSameUidSessionEnds() = runTest(testDispatcher) {
        val gate = CompletableDeferred<Unit>()
        val request = captureForTest()
        val dir = request.stagingFile.parentFile!!
        val orphan = File(dir, "abandoned.jpg").apply { writeBytes(jpeg()) }
        request.stagingFile.writeBytes(jpeg())
        val input = object : PhotoDraftStorage by storage {
            override suspend fun retain(session: StorageSession, uid: String, capsuleId: String, uri: String): RetainedOriginalPhoto {
                gate.await()
                assertTrue(request.stagingFile.readBytes().contentEquals(jpeg()))
                throw IOException("old session")
            }
        }
        viewModel.onCameraResult(request.requestId, true, input)
        CameraStaging.sweep(dir, context)
        assertTrue(request.stagingFile.isFile)
        assertFalse(orphan.exists())
        sessionTracker.clearSession()
        sessionTracker.startSession(request.uid)
        runCurrent()
        val cleanup = AccountCleanupOrchestrator(
            DefaultLocalRetentionAdapter(File(noBackupDir, "retained")) { sessionTracker.currentSession() },
            noBackupDir = noBackupDir, cameraStagingDir = dir, cameraContext = context
        )
        val purge = async { cleanup.cleanupAccount(request.uid) }
        runCurrent()
        withContext(Dispatchers.IO) {
            val end = System.nanoTime() + 3_000_000_000L
            while (!cleanup.hasPendingCleanup() && System.nanoTime() < end) Thread.sleep(2)
        }
        assertTrue(cleanup.hasPendingCleanup())
        assertFalse(purge.isCompleted)
        assertTrue(request.stagingFile.isFile)
        gate.complete(Unit)
        runCurrent()
        assertTrue(purge.await() is OperationResult.Success)
        assertFalse(request.stagingFile.exists())
        assertNull(viewModel.uiState.value.photoError)
        assertNull(viewModel.uiState.value.originalPhoto)
        assertNotNull(viewModel.prepareCameraLaunch(context))
    }

    /** An unsolicited callback cannot clear a gallery operation or an error belonging to this draft. */
    @Test fun unknownResultLeavesGalleryBusyAndErrorUntouched() = runTest(testDispatcher) {
        val gate = CompletableDeferred<Unit>()
        val input = object : PhotoDraftStorage by storage {
            override suspend fun retain(session: StorageSession, uid: String, capsuleId: String, uri: String): RetainedOriginalPhoto {
                gate.await()
                throw IOException("unreadable gallery source")
            }
        }
        viewModel.selectPhoto(input, "content://gallery/unreadable")
        runCurrent()
        viewModel.onCameraResult("unknown-camera", false, storage)
        assertTrue(viewModel.uiState.value.photoBusy)
        gate.complete(Unit)
        runCurrent()
        val state = viewModel.uiState.value
        assertEquals(R.string.photo_io_failure, state.photoError)
        viewModel.onCameraResult("unknown-camera", true, storage)
        assertEquals(state, viewModel.uiState.value)
    }

    /** Losing the collecting view during save or failing to create the staging directory permits retry. */
    @Test fun interruptedPreparationAndStagingCreationFailureReleaseOwnership() = runTest(testDispatcher) {
        val gate = CompletableDeferred<Unit>()
        storage.saveGate = gate
        val preparing = async { viewModel.prepareCameraLaunch(context) }
        runCurrent()
        val file = viewModel.getPendingCameraRequest()!!.stagingFile
        preparing.cancel()
        preparing.join()
        assertFalse(file.exists())
        assertFalse(viewModel.uiState.value.photoBusy)
        val dir = file.parentFile!!
        assertTrue(dir.delete())
        dir.writeBytes(byteArrayOf(1))
        assertNull(viewModel.prepareCameraLaunch(context))
        assertEquals(R.string.photo_io_failure, viewModel.uiState.value.photoError)
        assertTrue(dir.delete())
        gate.complete(Unit)
        assertNotNull(viewModel.prepareCameraLaunch(context))
    }

    /** An undeletable child leaves the cleanup obligation durable for the next attempt. */
    @Test fun requiredStagingDeletionFailureKeepsMarker() = runTest(testDispatcher) {
        val child = File(cameraStagingDir, "nested").apply { mkdirs() }
        File(child, "blocked").writeText("fixture")
        val cleaner = AccountCleanupOrchestrator(
            DefaultLocalRetentionAdapter(File(noBackupDir, "retained")) { sessionTracker.currentSession() },
            noBackupDir = noBackupDir, cameraStagingDir = cameraStagingDir
        )
        assertTrue(cleaner.cleanupAccount("user-j-uid") is OperationResult.Unavailable)
        assertTrue(cleaner.hasPendingCleanup())
    }

    /** A recovery target freezes the draft and retires its camera before any stale callback can write. */
    @Test fun targetedRecoveryRejectsCaptureAndLateSuccess() = runTest(testDispatcher) {
        val request = captureForTest()
        request.stagingFile.writeBytes(jpeg())
        viewModel.recoverPublicationState(targetCapsuleId = "frozen-operation")
        val frozen = viewModel.uiState.value
        assertFalse(frozen.editable)
        assertNull(viewModel.prepareCameraLaunch(context))
        viewModel.onCameraResult(request.requestId, true, storage)
        assertEquals(frozen, viewModel.uiState.value)
        assertFalse(request.stagingFile.exists())
    }

    /** Neither a gallery callback nor removal can supersede an external camera's attachment slot. */
    @Test fun cameraReservesAttachmentAcrossSaveAndExternalLaunch() = runTest(testDispatcher) {
        val gate = CompletableDeferred<Unit>()
        storage.saveGate = gate
        val preparing = async { viewModel.prepareCameraLaunch(context) }
        runCurrent()
        fun tryConflicts() {
            val before = viewModel.uiState.value
            viewModel.selectPhoto(storage, "content://gallery/late")
            viewModel.removePhoto()
            assertEquals(before, viewModel.uiState.value)
            assertTrue(before.photoBusy)
        }
        tryConflicts()
        gate.complete(Unit)
        val request = requireNotNull(preparing.await())
        assertTrue(viewModel.claimCameraLaunch(request))
        tryConflicts()
        assertFalse(viewModel.claimCameraLaunch(request))
        viewModel.onCameraResult(request.requestId, false, storage)
        assertFalse(viewModel.uiState.value.photoBusy)
    }

    /** If Activity disposal occurs at the I/O return boundary, release the unadopted private candidate. */
    @Test fun disposalBetweenRetainAndAdoptionReleasesOriginalAndStaging() = runTest(testDispatcher) {
        val models = androidx.lifecycle.ViewModelStore()
        val owner = object : androidx.lifecycle.ViewModelStoreOwner {
            override val viewModelStore = models
        }
        val factory = com.example.timecapsule.ui.ViewModelFactory(accountSessionManager, context,
            restorePhotoDraft = false)
        viewModel = androidx.lifecycle.ViewModelProvider(owner, factory)[CapsuleDraftViewModel::class.java]
        val production = AndroidPhotoInput(context)
        val retained = CompletableDeferred<RetainedOriginalPhoto>()
        val resumeRead = CompletableDeferred<Unit>()
        val input = object : PhotoDraftStorage by production {
            override suspend fun retain(session: StorageSession, uid: String, capsuleId: String, uri: String): RetainedOriginalPhoto {
                val photo = production.retain(session, uid, capsuleId, uri)
                retained.complete(photo)
                resumeRead.await()
                return photo
            }
        }
        val request = captureForTest()
        request.stagingFile.writeBytes(jpeg())
        viewModel.onCameraResult(request.requestId, true, input)
        val candidate = production.file(retained.await())
        assertTrue(candidate.isFile)
        models.clear()
        resumeRead.complete(Unit)
        withContext(Dispatchers.IO) {
            val end = System.nanoTime() + 3_000_000_000L
            while (candidate.exists() && System.nanoTime() < end) Thread.sleep(2)
        }
        assertFalse(request.stagingFile.exists())
        assertFalse(candidate.exists())
        assertNull(production.restore(request.uid)?.photo)
    }

    /** Disposing ViewModel after durable draft journal save preserves adopted photo for fresh ViewModel. */
    @Test fun disposalAfterDurableJournalSavePreservesAdoptedPhotoForFreshViewModel() = runTest(testDispatcher) {
        val models = ViewModelStore()
        val owner = object : ViewModelStoreOwner {
            override val viewModelStore = models
        }
        val factory = ViewModelFactory(accountSessionManager, context, restorePhotoDraft = false)
        viewModel = ViewModelProvider(owner, factory)[CapsuleDraftViewModel::class.java]
        val production = AndroidPhotoInput(context)

        val saveGate = CompletableDeferred<Unit>()
        val saveReached = CompletableDeferred<Unit>()

        val input = object : PhotoDraftStorage by production {
            override suspend fun save(session: StorageSession, uid: String, draft: PhotoDraftRecord) {
                production.save(session, uid, draft)
                saveReached.complete(Unit)
                saveGate.await()
            }
        }

        viewModel.configurePhotos(input, restore = false)
        val request = captureForTest()
        request.stagingFile.writeBytes(jpeg())

        viewModel.onCameraResult(request.requestId, true, input)
        runCurrent()

        saveReached.await() // Candidate has been retained and saved to the real draft journal

        // Dispose originating ViewModel 1 without changing account session
        models.clear()
        runCurrent()

        // Resume the original import operation in ViewModel 1
        saveGate.complete(Unit)
        runCurrent()

        // Create fresh ViewModel 2 for the same account session and restore from disk
        val freshViewModel = CapsuleDraftViewModel(accountSessionManager)
        freshViewModel.configurePhotos(production, restore = true)
        testDispatcher.scheduler.advanceUntilIdle()
        Shadows.shadowOf(Looper.getMainLooper()).idle()

        println("Journal loaded = " + production.restore("user-j-uid"))
        println("Fresh state = " + freshViewModel.uiState.value)

        // Verify fresh ViewModel 2 restored the durably saved photo draft from disk
        val restoredPhoto = freshViewModel.uiState.value.originalPhoto
        assertNotNull(restoredPhoto)
        assertTrue(production.file(restoredPhoto!!).exists())
    }

    /** URI revocation failure during account cleanup fails closed and keeps pending obligation marker. */
    @Test fun uriRevocationFailureDuringAccountCleanup_failsClosedAndKeepsPendingObligation() = runTest(testDispatcher) {
        cameraStagingDir.mkdirs()
        val file = File(cameraStagingDir, "camera_test.jpg").apply { writeBytes(jpeg()) }

        var failRevocation = true
        val failingContext = object : ContextWrapper(context) {
            override fun revokeUriPermission(uri: Uri?, modeFlags: Int) {
                if (failRevocation) {
                    throw SecurityException("Injected URI revocation failure")
                }
                super.revokeUriPermission(uri, modeFlags)
            }
        }

        val retentionAdapter = DefaultLocalRetentionAdapter(File(noBackupDir, "retained-content")) { sessionTracker.currentSession() }
        val orchestrator = AccountCleanupOrchestrator(
            retentionAdapter = retentionAdapter,
            noBackupDir = noBackupDir,
            cameraStagingDir = cameraStagingDir,
            cameraContext = failingContext
        )

        // Attempt account cleanup while URI revocation fails
        val result1 = orchestrator.cleanupAccount("user-j-uid")

        assertTrue(result1 is OperationResult.Unavailable)
        assertTrue(orchestrator.hasPendingCleanup())
        assertTrue(file.exists()) // Staging file remains on disk

        // Resolve revocation failure and retry cleanup
        failRevocation = false
        val result2 = orchestrator.cleanupAccount("user-j-uid")

        assertTrue(result2 is OperationResult.Success)
        assertFalse(orchestrator.hasPendingCleanup())
        assertFalse(file.exists()) // Staging file deleted on successful retry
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
        val saved = mutableListOf<PhotoDraftRecord>()
        var saveGate: CompletableDeferred<Unit>? = null
        var failSave = false
        override suspend fun save(session: StorageSession, uid: String, draft: PhotoDraftRecord) {
            saveGate?.await()
            if (failSave) throw IOException("injected journal failure")
            saved += draft
        }
        override suspend fun restore(uid: String): PhotoDraftRecord? = null
        override suspend fun retain(session: StorageSession, uid: String, capsuleId: String, uri: String): RetainedOriginalPhoto {
            return RetainedOriginalPhoto(uid, capsuleId, "test.original", OriginalPhotoFormat.JPEG, 1024, "sha256")
        }
        override fun file(photo: RetainedOriginalPhoto): File = File("test.original")
        override suspend fun remove(photo: RetainedOriginalPhoto) {}
    }
}
