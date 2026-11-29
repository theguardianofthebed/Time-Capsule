package com.example.timecapsule.ui.draft

import android.content.Context
import android.content.ContextWrapper
import android.graphics.Color
import android.net.Uri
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

        val request = captureForTest()
        val bytes = jpeg()
        request.stagingFile.writeBytes(bytes)
        viewModel.onCameraResult(request.requestId, true, input)
        saveReached.await()
        val committed = requireNotNull(production.restore(request.uid))
        val photo = requireNotNull(committed.photo)
        models.clear()
        val retiredState = viewModel.uiState.value
        val fresh = CapsuleDraftViewModel(accountSessionManager)
        fresh.configurePhotos(AndroidPhotoInput(context))
        fresh.uiState.first { !it.photoBusy && it.originalPhoto == photo }
        assertFalse(saveGate.isCompleted)
        saveGate.complete(Unit)
        awaitRelease(request.stagingFile)
        val digest = MessageDigest.getInstance("SHA-256").digest(production.file(photo).readBytes())
        assertEquals(photo.sha256, digest.joinToString("") { "%02x".format(it) })
        assertTrue(bytes.contentEquals(production.file(photo).readBytes()))
        assertEquals(committed, production.restore(request.uid))
        assertEquals(photo, fresh.uiState.value.originalPhoto)
        assertEquals(committed.capsuleId, fresh.uiState.value.capsuleId)
        assertEquals(retiredState, viewModel.uiState.value)
    }

    /** URI revocation failure during account cleanup fails closed and keeps pending obligation marker. */
    @Test fun uriRevocationFailureDuringAccountCleanup_failsClosedAndKeepsPendingObligation() = runTest(testDispatcher) {
        val cameraStagingDir = File(context.cacheDir, "camera_staging")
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

    /** A failed provider lookup ends preparation before an output URI is returned. */
    @Test fun missingManifestProviderCannotLaunch() = runTest(testDispatcher) {
        val unconfigured = object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this
            override fun getPackageName() = "test.no.registered.provider"
        }
        assertNull(viewModel.prepareCameraLaunch(unconfigured))
        assertNull(viewModel.getPendingCameraRequest())
        assertEquals(R.string.photo_io_failure, viewModel.uiState.value.photoError)
    }

    /** Only the provider controls declared MIME and permission to read a real staged JPEG. */
    @Test fun importerRequiresProviderDeclaredMime() = runTest(testDispatcher) { verifyInputFailure(false) }

    /** A denied provider read must retain its original error category. */
    @Test fun importerPropagatesProviderReadDenial() = runTest(testDispatcher) { verifyInputFailure(true) }

    /** Change one response of a controlled provider after verifying the actual manifest-backed read. */
    private suspend fun verifyInputFailure(denyRead: Boolean) {
        val request = captureForTest()
        val original = jpeg()
        request.stagingFile.writeBytes(original)
        val uri = request.contentUri
        assertEquals(FileProvider.getUriForFile(context, "${context.packageName}.camera.fileprovider", request.stagingFile), uri)
        assertTrue(context.contentResolver.openInputStream(uri)!!.use { it.readBytes() }.contentEquals(original))
        val disk = AndroidPhotoInput(context)
        val owner = StorageSession(request.session, accountSessionManager::currentSession)
        val valid = disk.retain(owner, request.uid, request.capsuleId, uri.toString())
        assertTrue(disk.file(valid).readBytes().contentEquals(original))

        val fixture = object : android.content.ContentProvider() {
            override fun onCreate() = true
            override fun getType(uri: Uri) = if (denyRead) "image/jpeg" else null
            override fun openFile(uri: Uri, mode: String): android.os.ParcelFileDescriptor {
                if (denyRead) throw SecurityException("fixture read denied")
                return android.os.ParcelFileDescriptor.open(request.stagingFile, android.os.ParcelFileDescriptor.MODE_READ_ONLY)
            }
            override fun query(uri: Uri, p: Array<out String>?, s: String?, a: Array<out String>?, o: String?) = null
            override fun insert(uri: Uri, values: android.content.ContentValues?) = null
            override fun update(uri: Uri, values: android.content.ContentValues?, s: String?, a: Array<out String>?) = 0
            override fun delete(uri: Uri, s: String?, a: Array<out String>?) = 0
        }
        fixture.attachInfo(context, requireNotNull(context.packageManager.resolveContentProvider(uri.authority!!,
            android.content.pm.PackageManager.GET_META_DATA)))
        org.robolectric.shadows.ShadowContentResolver.registerProviderInternal(uri.authority!!, fixture)
        val failure = runCatching { disk.retain(owner, request.uid, request.capsuleId, uri.toString()) }.exceptionOrNull()
        if (denyRead) assertTrue("Provider read denial: ${failure?.javaClass?.simpleName}",
            failure is SecurityException && failure.message == "fixture read denied")
        else assertTrue("Missing provider MIME: ${failure?.javaClass?.simpleName}",
            failure is com.example.timecapsule.data.media.InvalidOriginalPhotoException)
    }

    /** An application-context wrapper alters only the OS revocation outcome on this lease. */
    private class RevocationContext(base: Context) : ContextWrapper(base) {
        @Volatile var failing = false
        val attempts = java.util.concurrent.atomic.AtomicInteger()
        override fun getApplicationContext(): Context = this
        override fun revokeUriPermission(uri: Uri?, modeFlags: Int) {
            attempts.incrementAndGet()
            if (failing) throw SecurityException("fixture revoke denied")
            super.revokeUriPermission(uri, modeFlags)
        }
    }

    /** Uses the same staged directory and durable account-cleanup marker as the application. */
    private fun cleaner(app: Context) = AccountCleanupOrchestrator(
        DefaultLocalRetentionAdapter(File(noBackupDir, "retained")) { sessionTracker.currentSession() },
        noBackupDir = noBackupDir, cameraStagingDir = File(app.cacheDir, "camera_staging"), cameraContext = app
    )

    /** The foreground can retry a retired grant; a still-active capture remains untouched. */
    @Test fun retiredGrantRetainsFileAndForegroundRetriesWithoutDisturbingCapture() = runTest(testDispatcher) {
        val app = RevocationContext(context)
        val request = requireNotNull(viewModel.prepareCameraLaunch(app))
        app.failing = true
        viewModel.cancelCamera(request.requestId)
        assertTrue("Keep the file for process-restart cleanup", request.stagingFile.exists())
        val live = captureForTest()
        val dir = live.stagingFile.parentFile!!
        assertTrue(runCatching { CameraStaging.sweep(dir, app) }.isFailure)
        app.failing = false
        CameraStaging.sweep(dir, app)
        assertFalse(request.stagingFile.exists())
        assertTrue(live.stagingFile.isFile)
    }

    /** A missing file cannot hide an active lease's unrevoked grant from account cleanup. */
    @Test fun accountRetirementRetriesRevocationEvenWithMissingOutput() = runTest(testDispatcher) {
        val app = RevocationContext(context)
        val request = requireNotNull(viewModel.prepareCameraLaunch(app))
        assertTrue(request.stagingFile.delete())
        assertTrue(request.stagingFile.parentFile!!.delete())
        app.failing = true
        val cleanup = cleaner(app)
        repeat(2) {
            val calls = app.attempts.get()
            assertTrue(cleanup.cleanupAccount(request.uid) is OperationResult.Unavailable)
            assertTrue(cleanup.hasPendingCleanup())
            assertTrue(app.attempts.get() > calls)
        }
        app.failing = false
        assertTrue(cleanup.cleanupAccount(request.uid) is OperationResult.Success)
        assertFalse(cleanup.hasPendingCleanup())
    }

    /** A completed real import wakes retirement even if releasing its URI and path fails. */
    @Test fun completedReaderDoesNotBlockRetirementOnFailedCleanup() = runTest(testDispatcher) {
        val app = RevocationContext(context)
        val disk = AndroidPhotoInput(app)
        val request = requireNotNull(viewModel.prepareCameraLaunch(app))
        assertTrue(viewModel.claimCameraLaunch(request))
        request.stagingFile.writeBytes(jpeg())
        val cleanup = cleaner(app)
        val committed = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val input = object : PhotoDraftStorage by disk {
            override suspend fun save(session: StorageSession, uid: String, draft: PhotoDraftRecord) {
                disk.save(session, uid, draft)
                // Keep a visible, undeletable path until the retry, independently of revocation.
                assertTrue(request.stagingFile.delete())
                assertTrue(request.stagingFile.mkdir())
                File(request.stagingFile, "block").createNewFile()
                app.failing = true
                committed.complete(Unit)
                finish.await()
            }
        }
        viewModel.onCameraResult(request.requestId, true, input)
        committed.await()
        val retiring = async(Dispatchers.IO) {
            kotlinx.coroutines.withTimeoutOrNull(4000L) { cleanup.cleanupAccount(request.uid) }
        }
        withContext(Dispatchers.IO) {
            val deadline = System.nanoTime() + 2_000_000_000L
            while (!cleanup.hasPendingCleanup() && System.nanoTime() < deadline) Thread.sleep(2)
        }
        assertFalse(retiring.isCompleted)
        finish.complete(Unit)
        val result = retiring.await()
        assertTrue("Retirement must return its failure", result is OperationResult.Unavailable)
        assertTrue(cleanup.hasPendingCleanup())
        app.failing = false
        File(request.stagingFile, "block").delete()
        assertTrue(cleanup.cleanupAccount(request.uid) is OperationResult.Success)
        assertFalse(cleanup.hasPendingCleanup())
    }

    /** Cancel during a real retain; the old operation cannot paint or journal over a newer capture. */
    @Test fun canceledImportInSameDraftCannotChangePhotoJournalOrUi() = runTest(testDispatcher) {
        val disk = AndroidPhotoInput(context)
        viewModel = CapsuleDraftViewModel(accountSessionManager)
        viewModel.configurePhotos(disk, restore = false)
        val first = captureForTest()
        val originalRecord = disk.restore(first.uid)
        first.stagingFile.writeBytes(jpeg())
        val copied = CompletableDeferred<RetainedOriginalPhoto>()
        val resume = CompletableDeferred<Unit>()
        val input = object : PhotoDraftStorage by disk {
            override suspend fun retain(session: StorageSession, uid: String, capsuleId: String, uri: String): RetainedOriginalPhoto {
                val photo = disk.retain(session, uid, capsuleId, uri)
                copied.complete(photo)
                resume.await()
                return photo
            }
        }
        viewModel.onCameraResult(first.requestId, true, input)
        val candidate = copied.await()
        viewModel.cancelCamera(first.requestId)
        val afterCancel = viewModel.uiState.value
        resume.complete(Unit)
        awaitRelease(first.stagingFile)
        assertEquals(afterCancel, viewModel.uiState.value)
        assertEquals(originalRecord, disk.restore(first.uid))
        assertFalse(disk.file(candidate).exists())
        val next = captureForTest()
        assertEquals(first.capsuleId, next.capsuleId)
    }

    /** A late I/O error cannot reset a newer capture's busy state or replace its error message. */
    @Test fun canceledReaderFailureCannotDisturbNewCapture() = runTest(testDispatcher) {
        val old = captureForTest()
        old.stagingFile.writeBytes(jpeg())
        val resume = CompletableDeferred<Unit>()
        val input = object : PhotoDraftStorage by AndroidPhotoInput(context) {
            override suspend fun retain(session: StorageSession, uid: String, capsuleId: String, uri: String): RetainedOriginalPhoto {
                resume.await()
                throw IOException("fixture interrupted read")
            }
        }
        viewModel.onCameraResult(old.requestId, true, input)
        viewModel.cancelCamera(old.requestId)
        val next = captureForTest()
        assertEquals(old.capsuleId, next.capsuleId)
        val state = viewModel.uiState.value
        resume.complete(Unit)
        awaitRelease(old.stagingFile)
        assertTrue(state.photoBusy)
        assertEquals(state, viewModel.uiState.value)
        assertEquals(next, viewModel.getPendingCameraRequest())
        assertTrue(next.stagingFile.isFile)
    }

    /** A real journal write failure after successful decoding leaves the previous record and bytes usable. */
    @Test fun failedJournalReplacementKeepsPreviouslyAdoptedOriginal() = runTest(testDispatcher) {
        val disk = AndroidPhotoInput(context)
        viewModel = CapsuleDraftViewModel(accountSessionManager)
        viewModel.configurePhotos(disk, restore = false)
        val first = captureForTest()
        first.stagingFile.writeBytes(jpeg())
        viewModel.onCameraResult(first.requestId, true, disk)
        viewModel.uiState.first { !it.photoBusy }
        val previous = requireNotNull(disk.restore(first.uid))
        val original = requireNotNull(previous.photo)
        val next = captureForTest()
        next.stagingFile.writeBytes(jpeg())
        val journalDir = File(context.noBackupFilesDir, "photo-drafts")
        val backup = File(context.noBackupFilesDir, "held-test-journal")
        lateinit var candidate: File
        val unavailable = object : PhotoDraftStorage by disk {
            override suspend fun save(session: StorageSession, uid: String, draft: PhotoDraftRecord) {
                candidate = disk.file(requireNotNull(draft.photo))
                assertTrue(journalDir.renameTo(backup))
                try {
                    journalDir.createNewFile()
                    disk.save(session, uid, draft)
                } finally {
                    assertTrue(journalDir.delete())
                    assertTrue(backup.renameTo(journalDir))
                }
            }
        }
        viewModel.onCameraResult(next.requestId, true, unavailable)
        viewModel.uiState.first { !it.photoBusy }
        assertEquals(R.string.photo_io_failure, viewModel.uiState.value.photoError)
        assertEquals(previous, disk.restore(first.uid))
        assertEquals(original, viewModel.uiState.value.originalPhoto)
        assertTrue(disk.file(original).readBytes().contentEquals(jpeg()))
        assertFalse(candidate.exists())
    }

    /** A closed model cannot cross the atomic journal commit after suspension inside save(). */
    @Test fun disposalBeforeDiskCommitCannotPublishCandidate() = runTest(testDispatcher) {
        verifyInvalidationBeforeDiskCommit(dispose = true)
    }

    /** Canceling an operation in the same draft also invalidates a write queued at the disk boundary. */
    @Test fun explicitCancellationBeforeDiskCommitCannotPublishCandidate() = runTest(testDispatcher) {
        verifyInvalidationBeforeDiskCommit(dispose = false)
    }

    /** Delay only the real journal write. Count every actual candidate commit, including later rollbacks. */
    private suspend fun verifyInvalidationBeforeDiskCommit(dispose: Boolean) {
        val models = ViewModelStore()
        val owner = object : ViewModelStoreOwner { override val viewModelStore = models }
        viewModel = ViewModelProvider(owner, ViewModelFactory(accountSessionManager, context,
            restorePhotoDraft = false))[CapsuleDraftViewModel::class.java]
        val disk = AndroidPhotoInput(context)
        val request = captureForTest()
        val previous = disk.restore(request.uid)
        request.stagingFile.writeBytes(jpeg())
        val saving = CompletableDeferred<RetainedOriginalPhoto>()
        val resume = CompletableDeferred<Unit>()
        var commits = 0
        val delayed = object : PhotoDraftStorage by disk {
            override suspend fun save(session: StorageSession, uid: String, draft: PhotoDraftRecord) {
                if (draft.photo != null) {
                    saving.complete(draft.photo)
                    resume.await()
                }
                disk.save(session, uid, draft)
                if (draft.photo != null) commits++
            }
        }
        viewModel.onCameraResult(request.requestId, true, delayed)
        val candidate = saving.await()
        if (dispose) models.clear() else viewModel.cancelCamera(request.requestId)
        resume.complete(Unit)
        awaitRelease(request.stagingFile)
        assertEquals(0, commits)
        assertEquals(previous, disk.restore(request.uid))
        assertFalse(disk.file(candidate).exists())
    }

    /** Drain dispatched continuations until the importer's real I/O cleanup completes. */
    private suspend fun awaitRelease(file: File) {
        withContext(Dispatchers.IO) {
            val deadline = System.nanoTime() + 4_000_000_000L
            while (file.exists() && System.nanoTime() < deadline) Thread.sleep(2)
        }
        assertFalse("Importer did not release staging", file.exists())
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
