package com.example.timecapsule.ui.s04

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.result.ActivityResultLauncher
import com.example.timecapsule.data.media.CameraStaging
import android.os.Bundle
import android.os.Build
import androidx.activity.result.PickVisualMediaRequest
import com.example.timecapsule.data.media.AndroidPhotoInput
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.activity.result.contract.ActivityResultContracts
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.example.timecapsule.ui.showSpotifyArtwork
import com.example.timecapsule.MainActivity
import com.example.timecapsule.R
import com.example.timecapsule.databinding.FragmentS04ContentDraftBinding
import com.example.timecapsule.domain.result.OperationResult
import com.example.timecapsule.ui.ViewModelFactory
import com.example.timecapsule.ui.draft.CapsuleDraftViewModel
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.collectLatest

/**
 * S-04 Content Creation ScreenFragment using native Android Views and ViewBinding.
 * Allows drafting message text, optional title, and attaching one photo (max 5 MiB).
 * Enforces text or photo content validation before proceeding to S-05 Recipient & Lock selection.
 */
class S04ContentDraftFragment : Fragment() {

    private var _binding: FragmentS04ContentDraftBinding? = null
    private val binding get() = _binding!!

    private lateinit var viewModel: CapsuleDraftViewModel

    var onNextToRecipientLockListener: (() -> Unit)? = null
    var onNavigateToMomentsListener: (() -> Unit)? = null
    var onNavigateToAccountListener: (() -> Unit)? = null

    private var isSyncingText = false
    private lateinit var photoInput: AndroidPhotoInput

    private val photoPickerLauncher = registerForActivityResult(
        ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        if (uri != null) viewModel.selectPhoto(photoInput, uri.toString())
    }

    private val documentLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) viewModel.selectPhoto(photoInput, uri.toString())
    }

    private var cameraLauncher: ActivityResultLauncher<Uri>? = null
    private var viewCameraId: String? = null

    /** The platform returns a Boolean; the unique registry key preserves the launch identity. */
    private fun bindCamera(id: String): ActivityResultLauncher<Uri> {
        unbindCamera()
        viewCameraId = id
        return requireActivity().activityResultRegistry.register("camera:$id", CapturePhoto()) { success ->
            viewModel.onCameraResult(id, success, photoInput)
            // The registry completes dispatch after this callback returns. Unregister on rebind or destruction.
        }.also { cameraLauncher = it }
    }

    /** Explicitly grant the camera app access to only this output URI, including older handlers. */
    private class CapturePhoto : ActivityResultContracts.TakePicture() {
        override fun createIntent(context: Context, input: Uri): Intent =
            super.createIntent(context, input).apply {
                clipData = ClipData.newRawUri("photo", input)
                addFlags(CameraStaging.FLAGS)
            }
    }

    /** Release the callback when the Fragment's view goes away. */
    private fun unbindCamera() {
        cameraLauncher?.unregister()
        cameraLauncher = null
        viewCameraId = null
    }

    /** Inflates the content form and selected-photo preview. */
    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentS04ContentDraftBinding.inflate(inflater, container, false)
        return binding.root
    }

    /** Connects the shared draft to private media storage and lifecycle-bound rendering. */
    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        photoInput = AndroidPhotoInput(requireContext())

        val mainActivity = requireActivity() as MainActivity
        viewModel = ViewModelProvider(
            requireActivity(),
            ViewModelFactory(mainActivity.container.accountSessionManager,
                requireContext().applicationContext, mainActivity.container.repository,
                mainActivity.container.recoveryCoordinator)
        )[CapsuleDraftViewModel::class.java]

        viewModel.syncSessionState(mainActivity.container.repository, mainActivity.container.recoveryCoordinator)

        viewCameraId = viewModel.getPendingCameraRequest()?.requestId
        viewModel.outstandingCameraId()?.let { bindCamera(it) }
        setupTextWatchers()
        binding.btnBack.setOnClickListener { (requireActivity() as MainActivity).navigateBack() }
        setupClickListeners()
        observeViewModelState()
    }

    override fun onResume() {
        super.onResume()
        val mainActivity = activity as? MainActivity
        if (mainActivity != null) {
            viewModel.syncSessionState(mainActivity.container.repository, mainActivity.container.recoveryCoordinator)
        } else {
            viewModel.syncSessionState()
        }
    }

    private fun setupTextWatchers() {
        binding.etCapsuleTitle.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                if (!isSyncingText) {
                    viewModel.updateTitle(s?.toString() ?: "")
                }
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        binding.etCapsuleBody.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                if (!isSyncingText) {
                    viewModel.updateText(s?.toString() ?: "")
                }
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        binding.etSpotifyUrl.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}

            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                if (!isSyncingText) viewModel.updateSpotifyUrl(s?.toString().orEmpty())
            }

            override fun afterTextChanged(s: Editable?) {}
        })
    }

    /** Displays options for attaching a photo via gallery picker or taking a new photo with system camera. */
    private fun showPhotoChoiceDialog() {
        val state = viewModel.uiState.value
        if (!state.editable || state.photoBusy) return

        val builder = MaterialAlertDialogBuilder(requireContext())
        builder.setTitle(R.string.s04_photo_dialog_title)
        val options = arrayOf(
            getString(R.string.s04_photo_option_choose),
            getString(R.string.s04_photo_option_take)
        )
        builder.setItems(options) { dialog, which ->
            when (which) {
                0 -> launchPhotoPicker()
                1 -> launchCamera()
            }
            dialog.dismiss()
        }
        builder.show()
    }

    private fun launchPhotoPicker() {
        if (Build.VERSION.SDK_INT >= 33) {
            photoPickerLauncher.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
        } else {
            documentLauncher.launch(arrayOf("image/jpeg", "image/png"))
        }
    }

    /** Prepare in the view scope so destruction cancels an unfinished save. Launch synchronously once claimed. */
    private fun launchCamera() {
        viewLifecycleOwner.lifecycleScope.launch {
            val request = viewModel.prepareCameraLaunch(requireContext()) ?: return@launch
            if (!viewLifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) ||
                !viewModel.claimCameraLaunch(request)) {
                viewModel.cancelCamera(request.requestId)
                return@launch
            }
            try {
                bindCamera(request.requestId).launch(request.contentUri)
            } catch (_: ActivityNotFoundException) {
                unbindCamera()
                viewModel.cancelCamera(request.requestId, R.string.s04_camera_unavailable)
            } catch (_: RuntimeException) {
                unbindCamera()
                viewModel.cancelCamera(request.requestId, R.string.s04_camera_launch_failure)
            }
        }
    }

    /** Launches choice dialog for photo acquisition and handles editable draft actions. */
    private fun setupClickListeners() {
        binding.btnAttachPhoto.setOnClickListener {
            showPhotoChoiceDialog()
        }

        binding.btnRemovePhoto.setOnClickListener {
            viewModel.removePhoto()
        }

        binding.btnLookupSpotify.setOnClickListener {
            viewModel.lookupSpotifyTrack()
        }

        binding.btnRemoveSpotify.setOnClickListener {
            viewModel.removeSpotifyTrack()
        }

        binding.btnContinue.setOnClickListener {
            if (viewModel.uiState.value.recoveryBlocked) {
                viewModel.recoverPublicationState(restoreEditable = true)
                return@setOnClickListener
            }
            val validation = viewModel.validateS04Content()
            if (validation is OperationResult.Success) {
                binding.tvS04Error.visibility = View.GONE
                onNextToRecipientLockListener?.invoke()
            } else if (validation is OperationResult.Invalid) {
                binding.tvS04Error.text = validation.message
                binding.tvS04Error.visibility = View.VISIBLE
            }
        }

        binding.btnDiscardDraft.setOnClickListener {
            viewModel.discardDraft()
            binding.tvS04Error.visibility = View.GONE
        }

        binding.btnNavMoments.setOnClickListener {
            onNavigateToMomentsListener?.invoke()
        }

        binding.btnNavAccount.setOnClickListener {
            onNavigateToAccountListener?.invoke()
        }
    }

    /** Cancels obsolete previews and observes state only while this view is started. */
    private fun observeViewModelState() {
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                var previewedPhoto: com.example.timecapsule.domain.model.RetainedOriginalPhoto? = null
                var openedRecovery = false
                viewModel.uiState.collectLatest { state ->
                    if (state.publicationPhase != null && !state.publicationBusy &&
                        !state.recoveryBusy && !openedRecovery) {
                        openedRecovery = true
                        (requireActivity() as MainActivity).navigateToConfirmSend()
                        return@collectLatest
                    }
                    binding.btnAttachPhoto.isEnabled = state.editable && !state.photoBusy && !state.spotifyLookupBusy
                    binding.btnRemovePhoto.isEnabled = state.editable && !state.photoBusy
                    binding.btnDiscardDraft.isEnabled = state.editable && !state.photoBusy
                    binding.btnContinue.isEnabled = !state.photoBusy && !state.recoveryBusy && !state.spotifyLookupBusy
                    binding.btnContinue.setText(if (state.recoveryBlocked)
                        R.string.publication_recover else R.string.s04_btn_continue)
                    binding.etCapsuleTitle.isEnabled = state.editable && !state.photoBusy
                    binding.etCapsuleBody.isEnabled = state.editable && !state.photoBusy

                    // Spotify lookup controls
                    binding.etSpotifyUrl.isEnabled = state.editable && !state.photoBusy && !state.spotifyLookupBusy
                    binding.btnLookupSpotify.isEnabled =
                        state.editable && !state.photoBusy && !state.spotifyLookupBusy
                    binding.btnRemoveSpotify.isEnabled = state.editable && !state.photoBusy

                    binding.btnLookupSpotify.text = if (state.spotifyLookupBusy) {
                        getString(R.string.s04_spotify_looking_up)
                    } else {
                        getString(R.string.s04_spotify_lookup)
                    }

                    // Spotify track preview
                    val spotifyTrack = state.spotifyTrack
                    if (spotifyTrack != null) {
                        binding.layoutSpotifyTrack.visibility = View.VISIBLE
                        binding.tvSpotifyTrackName.text = spotifyTrack.name
                        binding.tvSpotifyArtists.text = spotifyTrack.artistNames
                    } else {
                        binding.layoutSpotifyTrack.visibility = View.GONE
                        binding.tvSpotifyTrackName.text = ""
                        binding.tvSpotifyArtists.text = ""
                    }

                    binding.ivSpotifyArtwork.showSpotifyArtwork(spotifyTrack?.artworkUrl)

                    // Spotify error
                    binding.tvSpotifyError.text = state.spotifyError
                    binding.tvSpotifyError.visibility =
                        if (state.spotifyError.isNullOrBlank()) View.GONE else View.VISIBLE

                    val error = state.photoError ?: if (state.recoveryBlocked)
                        R.string.publication_recovery_failure else null
                    binding.tvS04Error.text = error?.let { getString(it) }
                    binding.tvS04Error.visibility = if (error == null) View.GONE else View.VISIBLE
                    val photo = state.originalPhoto
                    if (photo != previewedPhoto) {
                        val preview = if (photo != null) photoInput.preview(photo) else null
                        binding.ivPhotoPreview.setImageBitmap(preview)
                        previewedPhoto = photo
                    }
                    isSyncingText = true
                    if (binding.etCapsuleTitle.text.toString() != state.title) {
                        binding.etCapsuleTitle.setText(state.title)
                    }
                    if (binding.etCapsuleBody.text.toString() != state.text) {
                        binding.etCapsuleBody.setText(state.text)
                    }
                    if (binding.etSpotifyUrl.text.toString() != state.spotifyUrl) {
                        binding.etSpotifyUrl.setText(state.spotifyUrl)
                    }
                    isSyncingText = false

                    if (!state.localPhotoUri.isNullOrBlank()) {
                        binding.layoutPhotoAttached.visibility = View.VISIBLE
                        binding.tvPhotoName.text = state.photoName ?: "Photo attached"
                        val sizeMb = (state.photoSizeBytes ?: 0L) / (1024.0 * 1024.0)
                        binding.tvPhotoSize.text = String.format("%.2f MiB", sizeMb)
                    } else {
                        binding.layoutPhotoAttached.visibility = View.GONE
                    }
                }
            }
        }
    }

    /** Releases view references; draft work remains owned by the activity ViewModel. */
    override fun onDestroyView() {
        if (activity?.isChangingConfigurations != true && ::viewModel.isInitialized) {
            viewCameraId?.let { viewModel.cancelCamera(it) }
        }
        unbindCamera()
        super.onDestroyView()
        _binding = null
    }
}
