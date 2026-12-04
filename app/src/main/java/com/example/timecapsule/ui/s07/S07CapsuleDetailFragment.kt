package com.example.timecapsule.ui.s07

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import com.example.timecapsule.ui.needsPermissionSettings
import com.example.timecapsule.ui.requestOrOpenSettings
import com.example.timecapsule.ui.openAppPermissions
import android.Manifest
import android.content.ActivityNotFoundException
import android.widget.Toast
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.content.pm.PackageManager
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.example.timecapsule.ui.showSpotifyArtwork
import com.example.timecapsule.MainActivity
import com.example.timecapsule.R
import com.example.timecapsule.data.media.ExifOrientationHelper
import com.example.timecapsule.databinding.FragmentS07CapsuleDetailBinding
import com.example.timecapsule.domain.model.LockMode
import com.example.timecapsule.ui.ViewModelFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import com.example.timecapsule.domain.session.SessionSnapshot

/**
 * Fragment for S-07 Capsule Detail screen.
 * Displays locked details, unlocked letter content, photo, and author copy variants.
 */
class S07CapsuleDetailFragment : Fragment() {

    companion object {
        private const val ARG_CAPSULE_ID = "arg_capsule_id"

        fun newInstance(capsuleId: String): S07CapsuleDetailFragment {
            return S07CapsuleDetailFragment().apply {
                arguments = Bundle().apply {
                    putString(ARG_CAPSULE_ID, capsuleId)
                }
            }
        }
    }

    private var _binding: FragmentS07CapsuleDetailBinding? = null
    private val binding get() = _binding!!

    fun refreshScreen() {
        if (_binding != null) {
            val capsuleId = arguments?.getString(ARG_CAPSULE_ID) ?: ""
            if (capsuleId.isNotBlank()) {
                viewModel.loadDetail(capsuleId)
            }
        }
    }

    private var permissionRequested = false
    private val locationPermission = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        refreshScreen()
    }

    /** Android may suppress repeated prompts. Keep a path to the app permission settings. */
    private fun needsAppSettings(): Boolean = (permissionRequested || needsPermissionSettings(Manifest.permission.ACCESS_FINE_LOCATION)) &&
        ContextCompat.checkSelfPermission(requireContext(), Manifest.permission.ACCESS_FINE_LOCATION) !=
            PackageManager.PERMISSION_GRANTED && !shouldShowRequestPermissionRationale(Manifest.permission.ACCESS_FINE_LOCATION)

    /** Remember whether Android has already been asked for precise location. */
    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean("locationPermissionRequested", permissionRequested)
    }

    /** A decoder may finish after the account or authorization changes. Results are validated on return. */
    internal var decodePhoto: suspend (ByteArray) -> Bitmap? = { decodeSampledBitmap(it) }
    private var imageRenderJob: Job? = null
    private var imageRenderToken: Long = 0L
    private var activeRenderCapsuleId: String? = null
    private var activeRenderSession: SessionSnapshot? = null

    private val viewModel: S07CapsuleDetailViewModel by viewModels {
        val activity = requireActivity() as MainActivity
        ViewModelFactory(
            accountSessionManager = activity.container.accountSessionManager,
            repository = activity.container.repository,
            recoveryCoordinator = activity.container.recoveryCoordinator
        )
    }

    var onBackListener: (() -> Unit)? = null
    var onNavigateToMomentsListener: (() -> Unit)? = null
    var onCreateCapsuleListener: (() -> Unit)? = null
    var onAccountSettingsListener: (() -> Unit)? = null

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentS07CapsuleDetailBinding.inflate(inflater, container, false)
        return binding.root
    }

    /** Route retries and system settings actions using the currently rendered verification status. */
    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        permissionRequested = savedInstanceState?.getBoolean("locationPermissionRequested") == true
        binding.btnS07Back.setOnClickListener { onBackListener?.invoke() }
        binding.btnS07NavMoments.setOnClickListener { onNavigateToMomentsListener?.invoke() }
        binding.btnS07NavCreate.setOnClickListener { onCreateCapsuleListener?.invoke() }
        binding.btnS07NavAccount.setOnClickListener { onAccountSettingsListener?.invoke() }

        val capsuleId = arguments?.getString(ARG_CAPSULE_ID) ?: ""
        if (capsuleId.isNotBlank()) {
            viewModel.loadDetail(capsuleId)
        }

        binding.btnS07Retry.setOnClickListener {
            when (viewModel.uiState.value.status) {
                DetailStatus.LOCKED_PERMISSION_REQUIRED -> if (needsAppSettings()) {
                    startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.fromParts("package", requireContext().packageName, null)))
                } else {
                    permissionRequested = true
                    requestOrOpenSettings(Manifest.permission.ACCESS_FINE_LOCATION, ::openAppPermissions) {
                        locationPermission.launch(arrayOf(Manifest.permission.ACCESS_COARSE_LOCATION,
                            Manifest.permission.ACCESS_FINE_LOCATION))
                    }
                }
                DetailStatus.LOCKED_LOCATION_DISABLED -> startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS))
                else -> refreshScreen()
            }
        }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.uiState.collect { state ->
                    renderUiState(state)
                }
            }
        }
    }

    /** Render verified content, persistent explanations and the appropriate recovery action. */
    private fun renderUiState(state: CapsuleDetailUiState) {
        binding.pbS07Loading.visibility = if (state.isLoading) View.VISIBLE else View.GONE

        // Validate old emissions even if the new session opened the same capsule ID.
        imageRenderToken++
        val tracker = (requireActivity() as MainActivity).container.sessionTracker
        val live = tracker.currentSession()
        val stale = state.sessionSnapshot != live || !live.isAuthenticated
        if (stale || state.capsuleId != activeRenderCapsuleId || state.sessionSnapshot != activeRenderSession) {
            imageRenderJob?.cancel()
            binding.ivS07Photo.setImageDrawable(null)
            binding.ivS07Photo.visibility = View.GONE
            clearSpotifyCard()
            binding.tvS07Headline.text = ""
            binding.tvS07Meta.text = ""
            binding.tvS07LockCondition.text = ""
            binding.tvS07BodyText.text = ""
            binding.tvS07SignOff.text = ""
            binding.tvS07Banner.text = ""
            activeRenderCapsuleId = state.capsuleId
            activeRenderSession = state.sessionSnapshot
            binding.llS07ContentCard.visibility = View.GONE
            binding.tvS07StatusBadge.visibility = View.GONE
            binding.btnS07Retry.visibility = View.GONE
            if (stale) return
        }

        if (state.summary != null) {
            val summary = state.summary
            val titleText = if (!summary.title.isNullOrBlank()) summary.title else "A little moment"
            binding.tvS07Headline.text = titleText

            val formatter = DateTimeFormatter.ofPattern("MMM d, yyyy, h:mm a z").withZone(ZoneId.systemDefault())
            val dateStr = summary.createdAt?.let { formatter.format(it) } ?: "at an unknown date"
            val senderName = summary.senderDisplayName?.takeIf { it.isNotBlank() } ?: summary.senderUid
            binding.tvS07Meta.text = "Sent $dateStr by $senderName"

            val unlockAtStr = summary.lock?.unlockAt?.let { formatter.format(it) } ?: "Not specified"
            val lockModeStr = summary.lock?.mode?.name ?: "Unknown"

            val locationText = if (summary.lock?.mode == LockMode.LOCATION || summary.lock?.mode == LockMode.TIME_AND_LOCATION) {
                val loc = summary.lock.location
                if (loc != null) {
                    val radius = loc.radiusMeters.toInt()
                    val latFormatted = "%.4f".format(loc.latitude)
                    val lngFormatted = "%.4f".format(loc.longitude)
                    "\nTarget location: ($latFormatted, $lngFormatted) · $radius m radius"
                } else {
                    "\nTarget location: Unavailable"
                }
            } else {
                ""
            }

            binding.tvS07LockCondition.text = "Unlock time: $unlockAtStr\nLock mode: $lockModeStr$locationText"
        } else {
            binding.tvS07Headline.text = ""
            binding.tvS07Meta.text = ""
            binding.tvS07LockCondition.text = ""
        }

        binding.tvS07StatusBadge.visibility = if (state.role != ParticipantRole.NONE ||
            state.status == DetailStatus.ACCESS_DENIED) View.VISIBLE else View.GONE
        when (state.role) {
            ParticipantRole.AUTHOR_COPY -> {
                binding.tvS07StatusBadge.text = getString(R.string.s07_badge_author)
                binding.tvS07StatusBadge.setBackgroundResource(R.color.capsule_badge_bg)
            }
            ParticipantRole.RECIPIENT -> {
                if (state.isUnlocked) {
                    binding.tvS07StatusBadge.text = getString(R.string.s07_badge_opened)
                    binding.tvS07StatusBadge.setBackgroundResource(R.color.capsule_success_bg)
                } else {
                    binding.tvS07StatusBadge.text = getString(R.string.s07_badge_sealed)
                    binding.tvS07StatusBadge.setBackgroundResource(R.color.capsule_badge_bg)
                }
            }
            ParticipantRole.NONE -> {
                binding.tvS07StatusBadge.text = "Access denied"
            }
        }

        // Content card
        val authorized = state.role == ParticipantRole.AUTHOR_COPY ||
            (state.role == ParticipantRole.RECIPIENT && state.isUnlocked)
        if (authorized && state.content != null && state.status != DetailStatus.ACCESS_DENIED) {
            binding.llS07ContentCard.visibility = View.VISIBLE
            binding.tvS07BodyText.text = state.content.text ?: ""

            val photoBytes = state.content.photoBytes
            if (photoBytes != null) {
                imageRenderJob?.cancel()
                binding.ivS07Photo.setImageDrawable(null)
                binding.ivS07Photo.visibility = View.GONE
                val token = ++imageRenderToken
                val expectedCapsuleId = state.capsuleId
                val expectedSession = state.sessionSnapshot
                val sessionTracker = (requireActivity() as MainActivity).container.sessionTracker

                imageRenderJob = viewLifecycleOwner.lifecycleScope.launch {
                    val bitmap = decodePhoto(photoBytes)
                    val currentSession = sessionTracker.currentSession()
                    val currentState = viewModel.uiState.value

                    // Revalidate live session, render token, capsule ID, and binding before rendering
                    if (_binding != null &&
                        token == imageRenderToken &&
                        currentSession == expectedSession && currentState.content === state.content &&
                        currentState.capsuleId == expectedCapsuleId &&
                        sessionTracker.isSessionValid(expectedSession ?: currentSession)) {
                        if (bitmap != null) {
                            binding.ivS07Photo.setImageBitmap(bitmap)
                            binding.ivS07Photo.visibility = View.VISIBLE
                        } else {
                            binding.ivS07Photo.setImageDrawable(null)
                            binding.ivS07Photo.visibility = View.GONE
                            viewModel.photoDecodeFailed(expectedCapsuleId, currentSession)
                        }
                    } else {
                        bitmap?.recycle()
                    }
                }
            } else {
                imageRenderJob?.cancel()
                binding.ivS07Photo.setImageDrawable(null)
                binding.ivS07Photo.visibility = View.GONE
            }

            val senderName = state.summary?.senderDisplayName?.takeIf { it.isNotBlank() } ?: state.summary?.senderUid ?: ""
            binding.tvS07SignOff.text = "With care,\n$senderName"

            // Display the Spotify track, if the capsule contains one.
            val spotifyTrack = state.content.spotifyTrack

            if (spotifyTrack != null) {
                binding.llS07SpotifyCard.visibility = View.VISIBLE
                binding.tvS07SpotifyTrackName.text = spotifyTrack.name
                binding.tvS07SpotifyArtist.text = spotifyTrack.artistNames
                binding.ivS07SpotifyArtwork.showSpotifyArtwork(spotifyTrack.artworkUrl)
                binding.btnS07OpenSpotify.setOnClickListener {
                    if (tracker.currentSession() == state.sessionSnapshot) openSpotifyTrack(spotifyTrack.id)
                }
            } else {
                clearSpotifyCard()
            }
        } else {
            binding.llS07ContentCard.visibility = View.GONE
            clearSpotifyCard()
            binding.tvS07BodyText.text = ""
            binding.tvS07SignOff.text = ""
            imageRenderJob?.cancel()
            binding.ivS07Photo.setImageDrawable(null)
            binding.ivS07Photo.visibility = View.GONE
        }

        val message = state.errorMessage ?: state.unlockReason
        binding.tvS07Banner.text = message
        binding.tvS07Banner.visibility = if (message.isNullOrBlank()) View.GONE else View.VISIBLE
        val action = when (state.status) {
            DetailStatus.LOCKED_PERMISSION_REQUIRED -> if (needsAppSettings()) R.string.s07_app_settings
                else R.string.s07_precise_permission
            DetailStatus.LOCKED_LOCATION_DISABLED -> R.string.s07_location_settings
            DetailStatus.LOADING, DetailStatus.ACCESS_DENIED, DetailStatus.AUTHOR_COPY_READY,
            DetailStatus.UNLOCKED_CONTENT_READY -> null
            else -> R.string.s07_btn_retry
        }
        binding.btnS07Retry.visibility = if (action == null) View.GONE else View.VISIBLE
        action?.let { binding.btnS07Retry.setText(it) }
    }

    /** Cancels a prior image request and detaches the link on every locked or stale state. */
    private fun clearSpotifyCard() {
        binding.llS07SpotifyCard.visibility = View.GONE
        binding.ivS07SpotifyArtwork.showSpotifyArtwork(null)
        binding.tvS07SpotifyTrackName.text = ""
        binding.tvS07SpotifyArtist.text = ""
        binding.btnS07OpenSpotify.setOnClickListener(null)
    }

    /** Android routes the HTTPS app link to Spotify or a browser; a missing handler is recoverable. */
    private fun openSpotifyTrack(id: String) {
        val uri = Uri.Builder().scheme("https").authority("open.spotify.com")
            .appendPath("track").appendPath(id).build()
        try {
            startActivity(Intent(Intent.ACTION_VIEW, uri))
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(requireContext(), R.string.s07_spotify_no_handler, Toast.LENGTH_SHORT).show()
        }
    }

    private suspend fun decodeSampledBitmap(photoBytes: ByteArray, maxDim: Int = 1024): Bitmap? = withContext(Dispatchers.IO) {
        try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(photoBytes, 0, photoBytes.size, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@withContext null

            var inSampleSize = 1
            while (bounds.outWidth / inSampleSize > maxDim || bounds.outHeight / inSampleSize > maxDim) {
                inSampleSize *= 2
            }

            val options = BitmapFactory.Options().apply {
                this.inSampleSize = inSampleSize
            }
            val sampled = BitmapFactory.decodeByteArray(photoBytes, 0, photoBytes.size, options)
                ?: return@withContext null
            val orientation = ExifOrientationHelper.getOrientation(photoBytes)
            ExifOrientationHelper.applyOrientation(sampled, orientation)
        } catch (_: Exception) {
            null
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        imageRenderJob?.cancel()
        _binding?.ivS07Photo?.setImageDrawable(null)
        _binding = null
    }
}
