package sushi.hardcore.droidfs.file_viewers

import android.content.ContentValues
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.Log
import android.view.View
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.SeekBar
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import sushi.hardcore.droidfs.CastingService
import sushi.hardcore.droidfs.R
import sushi.hardcore.droidfs.VolumeManagerApp
import sushi.hardcore.droidfs.databinding.ActivityVideoPlayerBinding
import sushi.hardcore.droidfs.widgets.PlayerControl
import sushi.hardcore.droidfs.widgets.PlayerControlFeedbackListener
import sushi.hardcore.droidfs.vlc.CastDevice
import sushi.hardcore.droidfs.vlc.CastDiscovery
import sushi.hardcore.droidfs.vlc.CastReceiver
import sushi.hardcore.droidfs.vlc.VlcScalingMode
import java.io.File
import kotlin.math.roundToInt

class VideoPlayer : FileViewerActivity() {
    override val blackBackground = true
    private lateinit var binding: ActivityVideoPlayerBinding
    private val handler = Handler(Looper.getMainLooper())
    private var controlsVisible = true
    private var userSeeking = false
    private var playerInitialized = false
    private var orientationLocked = false
    private var playlistNavigationInProgress = false
    private var smoothSloMoStarting = false
    private var smoothSloMoEnabled = false
    private var abStartMs: Long? = null
    private var abEndMs: Long? = null
    private var castDiscovery: CastDiscovery? = null
    private var castDeviceName: String? = null
    // incremented each time casting is started or stopped
    private var castRequest = 0
    private var lastPositionMs = 0L
    private val castStopListener = { stopCasting(pausePlayback = true) }

    private val hideControlFeedback = Runnable {
        binding.gestureFeedback.visibility = View.GONE
    }
    private val hideScrubFeedback = Runnable {
        binding.scrubFeedback.visibility = View.GONE
    }
    private val refreshControls = object : Runnable {
        override fun run() {
            enforceAbRepeat()
            updatePlaybackControls()
            handler.postDelayed(this, 500)
        }
    }

    override fun viewFile() {
        binding = ActivityVideoPlayerBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.topBar.fitsSystemWindows = true
        binding.videoPlayer.doubleTapOverlay = binding.doubleTapOverlay
        binding.videoPlayer.controlFeedbackListener = object : PlayerControlFeedbackListener {
            override fun onPlayerControlChanged(control: PlayerControl, value: Float) {
                showControlFeedback(control, value)
            }

            override fun onPlayerControlFinished() {
                binding.gestureFeedback.removeCallbacks(hideControlFeedback)
                binding.gestureFeedback.postDelayed(hideControlFeedback, 700)
            }

            override fun onSeekPreview(positionMs: Long, durationMs: Long) {
                showScrubFeedback(positionMs, durationMs)
            }

            override fun onSeekPreviewFinished() {
                binding.scrubFeedback.removeCallbacks(hideScrubFeedback)
                binding.scrubFeedback.postDelayed(hideScrubFeedback, 700)
            }
        }
        binding.videoPlayer.onSingleTap = { toggleControls() }
        binding.videoPlayer.onHideControls = { setControlsVisible(false) }
        binding.videoPlayer.onPlaybackEnded = { onPlaybackEnded() }
        binding.videoPlayer.onPlaybackError = {
            if (castDeviceName == null) {
                showPlaybackError(getString(R.string.video_load_failed))
            } else {
                Toast.makeText(this, R.string.cast_failed, Toast.LENGTH_LONG).show()
                stopCasting(pausePlayback = false, resumePositionMs = lastPositionMs)
            }
        }

        ViewCompat.setOnApplyWindowInsetsListener(binding.videoControls) { view, windowInsets ->
            val insets = windowInsets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.updatePadding(left = insets.left + 12, right = insets.right + 12, bottom = insets.bottom)
            windowInsets
        }

        binding.castButton.visibility =
            if (sharedPrefs.getBoolean(PREF_UNSAFE_CAST, false)) View.VISIBLE else View.GONE
        binding.castButton.setOnClickListener {
            showCastDialog()
        }
        binding.castButton.setOnLongClickListener {
            saveCastLog()
            true
        }
        binding.rotateButton.setOnClickListener {
            orientationLocked = true
            requestedOrientation =
                if (resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE) {
                    ActivityInfo.SCREEN_ORIENTATION_USER_PORTRAIT
                } else {
                    ActivityInfo.SCREEN_ORIENTATION_USER_LANDSCAPE
                }
            updateOrientationLockButton()
        }
        binding.buttonPlayPause.setOnClickListener {
            binding.videoPlayer.playPause()
            updatePlaybackControls()
        }
        binding.buttonPrevious.setOnClickListener {
            navigatePlaylist(forward = false)
        }
        binding.buttonNext.setOnClickListener {
            navigatePlaylist(forward = true)
        }
        binding.buttonPlaybackSpeed.setOnClickListener {
            showPlaybackSpeedDialog()
        }
        binding.buttonSmoothSloMo.setOnClickListener {
            toggleSmoothSloMo()
        }
        binding.buttonRepeatMode.setOnClickListener {
            cycleRepeatMode()
        }
        binding.buttonScalingMode.setOnClickListener {
            cycleScalingMode()
        }
        binding.buttonOrientationLock.setOnClickListener {
            toggleOrientationLock()
        }
        binding.buttonAbStart.setOnClickListener {
            setAbRepeatStart()
        }
        binding.buttonAbEnd.setOnClickListener {
            setAbRepeatEnd()
        }
        binding.buttonAbClear.setOnClickListener {
            clearAbRepeat(showToast = true)
        }
        binding.seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    val duration = binding.videoPlayer.durationMs()
                    binding.textPosition.text = formatDuration(duration * progress / seekBar.max)
                }
            }

            override fun onStartTrackingTouch(seekBar: SeekBar) {
                userSeeking = true
            }

            override fun onStopTrackingTouch(seekBar: SeekBar) {
                val duration = binding.videoPlayer.durationMs()
                binding.videoPlayer.seekTo(duration * seekBar.progress / seekBar.max)
                userSeeking = false
            }
        })

        try {
            binding.videoPlayer.initialize(
                applicationContext,
                verboseLogging = sharedPrefs.getBoolean(PREF_UNSAFE_CAST, false)
            )
            playerInitialized = true
            binding.videoPlayer.setScalingMode(currentScalingMode())
            binding.videoPlayer.setPlaybackRate(currentPlaybackRate())
        } catch (e: Throwable) {
            showPlaybackError(getString(R.string.video_playback_init_failed))
            return
        }

        updateRepeatModeButton()
        updateScalingModeButton()
        updatePlaybackSpeedButton()
        updateSmoothSloMoButton()
        updateOrientationLockButton()
        updateAbRepeatUi()
        updateCastUi()
        CastingService.onStopRequested = castStopListener
        // cast devices can take a while to answer: search now so that the list is
        // already filled when the cast button is pressed
        startCastDiscovery()
        loadCurrentFile()
        lifecycleScope.launch {
            createPlaylist()
        }
        handler.post(refreshControls)
    }

    override fun getFileType() = "video"

    override fun onStart() {
        super.onStart()
        if (castDeviceName == null) {
            startCastDiscovery()
        }
    }

    override fun onStop() {
        // don't keep searching in background
        stopCastDiscovery()
        super.onStop()
    }

    override fun onDestroy() {
        handler.removeCallbacks(refreshControls)
        stopCastDiscovery()
        if (CastingService.onStopRequested === castStopListener) {
            CastingService.onStopRequested = null
        }
        if (playerInitialized) {
            binding.videoPlayer.destroy()
        }
        if (castDeviceName != null) {
            castDeviceName = null
            CastingService.stop(this)
            (application as VolumeManagerApp).setCastingActive(false)
        }
        super.onDestroy()
    }

    private fun loadCurrentFile(startPositionMs: Long? = null, startPaused: Boolean = false) {
        clearAbRepeat(showToast = false)
        lastPositionMs = startPositionMs ?: 0L
        val filePath = fileViewerViewModel.filePath!!
        binding.textFileName.text = File(filePath).name
        val requiresUnsafeExport = Build.VERSION.SDK_INT < Build.VERSION_CODES.O
        val allowUnsafeExport = sharedPrefs.getBoolean(PREF_UNSAFE_EXTERNAL_OPEN, false)
        if (requiresUnsafeExport && !allowUnsafeExport) {
            showPlaybackError(getString(R.string.video_legacy_unsafe_export_required))
            return
        }
        val mediaSource = try {
            VlcMediaSource.open(
                this,
                encryptedVolume,
                filePath,
                allowUnsafeExport = allowUnsafeExport
            )
        } catch (e: Throwable) {
            showPlaybackError(getString(R.string.video_source_open_failed))
            return
        }
        if (mediaSource == null) {
            showPlaybackError(getString(R.string.video_source_open_failed))
            return
        }
        try {
            binding.videoPlayer.load(mediaSource, startPositionMs, startPaused)
            binding.videoPlayer.setScalingMode(currentScalingMode())
            smoothSloMoEnabled = false
            updateSmoothSloMoButton()
        } catch (e: Throwable) {
            mediaSource.close()
            showPlaybackError(getString(R.string.video_load_failed))
        }
    }

    private fun showControlFeedback(control: PlayerControl, value: Float) {
        val progress = (value * 100).roundToInt().coerceIn(0, 100)
        binding.gestureFeedback.removeCallbacks(hideControlFeedback)
        binding.imageGestureFeedback.setImageResource(
            if (control == PlayerControl.BRIGHTNESS) {
                R.drawable.icon_brightness
            } else {
                R.drawable.icon_speaker_volume
            }
        )
        binding.progressGestureFeedback.progress = progress
        binding.textGestureFeedback.text = "$progress%"
        binding.gestureFeedback.visibility = View.VISIBLE
    }

    private fun showScrubFeedback(positionMs: Long, durationMs: Long) {
        binding.scrubFeedback.removeCallbacks(hideScrubFeedback)
        binding.textScrubPosition.text = formatDuration(positionMs)
        binding.textScrubDuration.text = formatDuration(durationMs)
        binding.progressScrubFeedback.progress = if (durationMs > 0) {
            (positionMs.coerceIn(0, durationMs) *
                binding.progressScrubFeedback.max / durationMs).toInt()
        } else {
            0
        }
        binding.scrubFeedback.visibility = View.VISIBLE
    }

    private fun toggleControls() {
        setControlsVisible(!controlsVisible)
    }

    private fun setControlsVisible(visible: Boolean) {
        controlsVisible = visible
        binding.topBar.visibility = if (controlsVisible) View.VISIBLE else View.GONE
        binding.videoControls.visibility = if (controlsVisible) View.VISIBLE else View.GONE
        if (controlsVisible) {
            showPartialSystemUi()
        } else {
            hideSystemUi()
        }
    }

    private fun updatePlaybackControls() {
        val duration = binding.videoPlayer.durationMs().coerceAtLeast(0)
        val position = binding.videoPlayer.currentPositionMs().coerceIn(0, duration.coerceAtLeast(0))
        if (position > 0) {
            lastPositionMs = position
        }
        if (binding.videoPlayer.isPaused() || castDeviceName != null) {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        binding.buttonPlayPause.setImageResource(
            if (binding.videoPlayer.isPaused()) {
                R.drawable.icon_triangle
            } else {
                R.drawable.icon_pause
            }
        )
        binding.textDuration.text = formatDuration(duration)
        if (!userSeeking) {
            binding.textPosition.text = formatDuration(position)
            binding.seekBar.progress = if (duration > 0) {
                (position * binding.seekBar.max / duration).toInt()
            } else {
                0
            }
        }
    }

    private fun cycleRepeatMode() {
        val nextMode = when (sharedPrefs.getInt(PREF_REPEAT_MODE, REPEAT_MODE_ALL)) {
            REPEAT_MODE_OFF -> REPEAT_MODE_ONE
            REPEAT_MODE_ONE -> REPEAT_MODE_ALL
            else -> REPEAT_MODE_OFF
        }
        sharedPrefs.edit()
            .putInt(PREF_REPEAT_MODE, nextMode)
            .apply()
        updateRepeatModeButton()
        Toast.makeText(this, repeatModeLabel(nextMode), Toast.LENGTH_SHORT).show()
    }

    private fun navigatePlaylist(forward: Boolean) {
        if (playlistNavigationInProgress) {
            return
        }
        playlistNavigationInProgress = true
        updatePlaylistNavigationButtons()
        lifecycleScope.launch {
            try {
                createPlaylist()
                if (fileViewerViewModel.playlist.isEmpty()) {
                    return@launch
                }
                playlistNext(forward)
                loadCurrentFile()
            } finally {
                playlistNavigationInProgress = false
                updatePlaylistNavigationButtons()
            }
        }
    }

    private fun updatePlaylistNavigationButtons() {
        val enabled = !playlistNavigationInProgress
        binding.buttonPrevious.isEnabled = enabled
        binding.buttonNext.isEnabled = enabled
        binding.buttonPrevious.alpha = if (enabled) 1f else 0.45f
        binding.buttonNext.alpha = if (enabled) 1f else 0.45f
    }

    private fun showPlaybackSpeedDialog() {
        val currentRate = currentPlaybackRate()
        val labels = PLAYBACK_RATES.map(::formatPlaybackRate).toTypedArray()
        val selectedIndex = PLAYBACK_RATES.indices.minByOrNull {
            kotlin.math.abs(PLAYBACK_RATES[it] - currentRate)
        } ?: NORMAL_PLAYBACK_RATE_INDEX

        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.playback_speed)
            .setSingleChoiceItems(labels, selectedIndex) { dialog, which ->
                val rate = PLAYBACK_RATES[which]
                sharedPrefs.edit()
                    .putFloat(PREF_PLAYBACK_RATE, rate)
                    .apply()
                if (rate >= 1f && (smoothSloMoEnabled || smoothSloMoStarting)) {
                    disableSmoothSloMo()
                }
                binding.videoPlayer.setPlaybackRate(rate)
                updatePlaybackSpeedButton()
                dialog.dismiss()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun currentPlaybackRate(): Float {
        val savedRate = sharedPrefs.getFloat(
            PREF_PLAYBACK_RATE,
            PLAYBACK_RATES[NORMAL_PLAYBACK_RATE_INDEX]
        )
        return PLAYBACK_RATES.minByOrNull { kotlin.math.abs(it - savedRate) }
            ?: PLAYBACK_RATES[NORMAL_PLAYBACK_RATE_INDEX]
    }

    private fun updatePlaybackSpeedButton() {
        val label = formatPlaybackRate(currentPlaybackRate())
        binding.buttonPlaybackSpeed.text = label
        binding.buttonPlaybackSpeed.contentDescription =
            getString(R.string.playback_speed_value, label)
    }

    private fun formatPlaybackRate(rate: Float): String {
        val number = if (rate % 1f == 0f) {
            rate.toInt().toString()
        } else {
            rate.toString().trimEnd('0').trimEnd('.')
        }
        return getString(R.string.playback_rate_format, number)
    }

    private fun toggleSmoothSloMo() {
        if (smoothSloMoStarting) {
            return
        }
        if (smoothSloMoEnabled) {
            disableSmoothSloMo()
            return
        }
        if (castDeviceName != null) {
            Toast.makeText(this, R.string.smooth_slo_mo_unavailable_casting, Toast.LENGTH_SHORT).show()
            return
        }
        if (currentPlaybackRate() >= 1f) {
            Toast.makeText(
                this,
                R.string.smooth_slo_mo_select_slow_speed,
                Toast.LENGTH_SHORT
            ).show()
            return
        }
        smoothSloMoStarting = true
        updateSmoothSloMoButton()
        Toast.makeText(this, R.string.smooth_slo_mo_warming_up, Toast.LENGTH_SHORT).show()
        lifecycleScope.launch {
            val modelDirectory = try {
                withContext(Dispatchers.IO) {
                    // Legacy generated frames can be expensive to remove. Only do this when the
                    // feature is requested so ordinary video startup never competes for storage.
                    File(cacheDir, LEGACY_SMOOTH_SLO_MO_CACHE_DIRECTORY).deleteRecursively()
                    LiveSloMoEngine.prepareModel(applicationContext)
                }
            } catch (_: Throwable) {
                smoothSloMoStarting = false
                updateSmoothSloMoButton()
                Toast.makeText(
                    this@VideoPlayer,
                    R.string.smooth_slo_mo_unavailable,
                    Toast.LENGTH_LONG
                ).show()
                return@launch
            }
            binding.videoPlayer.enableLiveSmoothSloMo(
                binding.smoothVideoSurface,
                binding.smoothVideoBackdrop,
                modelDirectory
            ) { enabled ->
                smoothSloMoStarting = false
                smoothSloMoEnabled = enabled
                updateSmoothSloMoButton()
                Toast.makeText(
                    this@VideoPlayer,
                    if (enabled) R.string.smooth_slo_mo_ready else R.string.smooth_slo_mo_unavailable,
                    if (enabled) Toast.LENGTH_SHORT else Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun disableSmoothSloMo() {
        binding.videoPlayer.disableLiveSmoothSloMo()
        smoothSloMoStarting = false
        smoothSloMoEnabled = false
        updateSmoothSloMoButton()
    }

    private fun updateSmoothSloMoButton() {
        binding.buttonSmoothSloMo.isEnabled = !smoothSloMoStarting
        binding.buttonSmoothSloMo.alpha = if (smoothSloMoStarting) 0.45f else 1f
        binding.buttonSmoothSloMo.setText(
            when {
                smoothSloMoStarting -> R.string.smooth_slo_mo_starting_short
                smoothSloMoEnabled -> R.string.smooth_slo_mo_on
                else -> R.string.smooth_slo_mo_short
            }
        )
        binding.buttonSmoothSloMo.contentDescription = getString(
            if (smoothSloMoEnabled) R.string.smooth_slo_mo_on else R.string.smooth_slo_mo_off
        )
    }

    /**
     * @return the running discovery, or null if cast devices can't be searched for
     */
    private fun startCastDiscovery(): CastDiscovery? {
        if (!playerInitialized || !sharedPrefs.getBoolean(PREF_UNSAFE_CAST, false)) {
            return null
        }
        val discovery = castDiscovery ?: CastDiscovery(this)
        castDiscovery = discovery
        return if (discovery.start()) discovery else null
    }

    private fun stopCastDiscovery() {
        castDiscovery?.let {
            it.onDevicesChanged = null
            it.stop()
        }
        castDiscovery = null
    }

    /**
     * The devices that were cast to before, most recent first. They are offered right
     * away, as finding devices on the network can take a while.
     */
    private fun knownCastDevices(): List<CastDevice> {
        val saved = sharedPrefs.getString(PREF_KNOWN_CAST_DEVICES, null) ?: return emptyList()
        return saved.lines().mapNotNull { line ->
            val fields = line.split('\t')
            val port = fields.getOrNull(3)?.toIntOrNull()
            if (fields.size == 4 && port != null) CastDevice(fields[0], fields[1], fields[2], port) else null
        }
    }

    private fun rememberCastDevice(device: CastDevice) {
        val devices = (listOf(device) + knownCastDevices().filter { it.id != device.id }).take(MAX_KNOWN_CAST_DEVICES)
        sharedPrefs.edit()
            .putString(PREF_KNOWN_CAST_DEVICES, devices.joinToString("\n") {
                listOf(it.id, it.name, it.host, it.port.toString())
                    .joinToString("\t") { field -> field.replace('\t', ' ').replace('\n', ' ') }
            })
            .apply()
    }

    /**
     * Cast diagnostics: saves the app's own log, with LibVLC's messages, to the
     * Downloads folder. To be removed once casting is reliable.
     */
    private fun saveCastLog() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            Toast.makeText(this, "Saving the cast log needs Android 10 or newer", Toast.LENGTH_LONG).show()
            return
        }
        lifecycleScope.launch {
            val fileName = "droidfs-cast-log-${System.currentTimeMillis()}.txt"
            val saved = withContext(Dispatchers.IO) {
                try {
                    val process = Runtime.getRuntime().exec(arrayOf("logcat", "-d", "-v", "threadtime", "-t", "20000"))
                    val log = process.inputStream.use { it.readBytes() }
                    val values = ContentValues().apply {
                        put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                        put(MediaStore.Downloads.MIME_TYPE, "text/plain")
                    }
                    val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    val output = uri?.let { contentResolver.openOutputStream(it) }
                    if (output == null) {
                        false
                    } else {
                        output.use { it.write(log) }
                        true
                    }
                } catch (e: Exception) {
                    Log.e(CAST_LOG_TAG, "saving the cast log failed", e)
                    false
                }
            }
            Toast.makeText(
                this@VideoPlayer,
                if (saved) "Cast log saved to Downloads: $fileName" else "The cast log could not be saved",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun showCastDialog() {
        if (!playerInitialized) {
            return
        }
        val discovery = startCastDiscovery()
        val knownDevices = knownCastDevices()
        val devices = ArrayList<CastDevice>()
        val adapter = ArrayAdapter<String>(this, android.R.layout.simple_list_item_1)
        var dialog: AlertDialog? = null
        val showDevices: (List<CastDevice>) -> Unit = { found ->
            devices.clear()
            devices.addAll(found)
            // not found (yet): their last known address may still be right
            devices.addAll(knownDevices.filter { known -> found.none { it.id == known.id } })
            adapter.clear()
            adapter.addAll(devices.map { it.name })
            dialog?.setTitle(
                when {
                    devices.isNotEmpty() -> R.string.cast_to
                    discovery == null -> R.string.cast_unavailable
                    else -> R.string.cast_searching
                }
            )
        }
        val builder = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.cast_searching)
            .setAdapter(adapter) { _, which ->
                devices.getOrNull(which)?.let { startCasting(it) }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .setOnDismissListener {
                discovery?.onDevicesChanged = null
                if (castDeviceName != null) {
                    // nothing left to search for until the picker is opened again
                    stopCastDiscovery()
                }
            }
        if (castDeviceName != null) {
            builder.setNeutralButton(R.string.cast_stop) { _, _ ->
                stopCasting(pausePlayback = false)
            }
        }
        dialog = builder.show()
        showDevices(discovery?.currentDevices() ?: emptyList())
        discovery?.onDevicesChanged = showDevices
    }

    private fun startCasting(device: CastDevice) {
        if (castDeviceName == device.name) {
            return
        }
        if (smoothSloMoEnabled || smoothSloMoStarting) {
            disableSmoothSloMo()
        }
        val positionMs = binding.videoPlayer.currentPositionMs()
        Log.i(CAST_LOG_TAG, "start casting to ${device.name} at ${device.host}:${device.port}, position=$positionMs")
        binding.videoPlayer.pause()
        val request = ++castRequest
        castDeviceName = device.name
        rememberCastDevice(device)
        (application as VolumeManagerApp).setCastingActive(true)
        CastingService.start(this, device.name)
        updateCastUi()
        updatePlaybackControls()
        lifecycleScope.launch {
            // LibVLC would join a cast app left running on the device by an earlier
            // session, which may not answer anymore: always start from a new one
            withContext(Dispatchers.IO) {
                CastReceiver.closeMediaReceiver(device.host, device.port)
            }
            if (isFinishing || isDestroyed || request != castRequest) {
                // casting was stopped or restarted in the meantime
                return@launch
            }
            binding.videoPlayer.setCastDevice(device)
            // the cast output is set up when a file is loaded
            loadCurrentFile(positionMs.takeIf { it > 0 })
            updatePlaybackControls()
        }
    }

    /**
     * @param resumePositionMs where to resume on this device, the current position by default
     */
    private fun stopCasting(pausePlayback: Boolean, resumePositionMs: Long? = null) {
        if (castDeviceName == null) {
            return
        }
        val positionMs = resumePositionMs ?: binding.videoPlayer.currentPositionMs()
        Log.i(CAST_LOG_TAG, "stop casting, pause=$pausePlayback, position=$positionMs, afterError=${resumePositionMs != null}")
        if (pausePlayback) {
            binding.videoPlayer.pause()
        }
        binding.videoPlayer.setCastDevice(null)
        castDeviceName = null
        castRequest++
        CastingService.stop(this)
        updateCastUi()
        if (!isFinishing) {
            // the cast output is removed when a file is loaded
            loadCurrentFile(positionMs.takeIf { it > 0 }, startPaused = pausePlayback)
        }
        updatePlaybackControls()
        // may close the volume (and finish this activity) if the app is in background
        (application as VolumeManagerApp).setCastingActive(false)
    }

    private fun updateCastUi() {
        val deviceName = castDeviceName
        binding.castButton.setImageResource(
            if (deviceName == null) R.drawable.icon_cast else R.drawable.icon_cast_connected
        )
        binding.castButton.contentDescription =
            if (deviceName == null) getString(R.string.cast) else getString(R.string.casting_to, deviceName)
        binding.castOverlay.visibility = if (deviceName == null) View.GONE else View.VISIBLE
        binding.textCastDevice.text = deviceName?.let { getString(R.string.casting_to, it) }
    }

    private fun updateRepeatModeButton() {
        when (sharedPrefs.getInt(PREF_REPEAT_MODE, REPEAT_MODE_ALL)) {
            REPEAT_MODE_OFF -> {
                binding.buttonRepeatMode.setImageResource(R.drawable.icon_repeat_off)
                binding.buttonRepeatMode.contentDescription = getString(R.string.repeat_off)
            }
            REPEAT_MODE_ONE -> {
                binding.buttonRepeatMode.setImageResource(R.drawable.icon_repeat_one)
                binding.buttonRepeatMode.contentDescription = getString(R.string.repeat_one)
            }
            else -> {
                binding.buttonRepeatMode.setImageResource(R.drawable.icon_repeat)
                binding.buttonRepeatMode.contentDescription = getString(R.string.repeat_all)
            }
        }
    }

    private fun repeatModeLabel(repeatMode: Int): String {
        return getString(
            when (repeatMode) {
                REPEAT_MODE_OFF -> R.string.repeat_off
                REPEAT_MODE_ONE -> R.string.repeat_one
                else -> R.string.repeat_all
            }
        )
    }

    private fun cycleScalingMode() {
        val modes = arrayOf(
            VlcScalingMode.BEST_FIT,
            VlcScalingMode.FILL,
            VlcScalingMode.VERTICAL,
            VlcScalingMode.HORIZONTAL
        )
        val currentIndex = modes.indexOf(currentScalingMode()).coerceAtLeast(0)
        val nextMode = modes[(currentIndex + 1) % modes.size]
        sharedPrefs.edit()
            .putString(PREF_SCALING_MODE, nextMode.name)
            .apply()
        binding.videoPlayer.setScalingMode(nextMode)
        updateScalingModeButton()
        Toast.makeText(this, scalingModeLabel(nextMode), Toast.LENGTH_SHORT).show()
    }

    private fun currentScalingMode(): VlcScalingMode {
        val modeName = sharedPrefs.getString(PREF_SCALING_MODE, VlcScalingMode.BEST_FIT.name)
        return VlcScalingMode.values().firstOrNull { it.name == modeName }
            ?: VlcScalingMode.BEST_FIT
    }

    private fun updateScalingModeButton() {
        binding.buttonScalingMode.contentDescription = scalingModeLabel(currentScalingMode())
    }

    private fun scalingModeLabel(mode: VlcScalingMode): String {
        return getString(
            when (mode) {
                VlcScalingMode.BEST_FIT -> R.string.scale_best_fit
                VlcScalingMode.FILL -> R.string.scale_fill
                VlcScalingMode.VERTICAL -> R.string.scale_vertical
                VlcScalingMode.HORIZONTAL -> R.string.scale_horizontal
            }
        )
    }

    private fun toggleOrientationLock() {
        orientationLocked = !orientationLocked
        requestedOrientation = if (orientationLocked) {
            ActivityInfo.SCREEN_ORIENTATION_LOCKED
        } else {
            ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
        updateOrientationLockButton()
        Toast.makeText(
            this,
            if (orientationLocked) R.string.orientation_locked else R.string.orientation_unlocked,
            Toast.LENGTH_SHORT
        ).show()
    }

    private fun updateOrientationLockButton() {
        binding.buttonOrientationLock.setImageResource(
            if (orientationLocked) {
                R.drawable.icon_lock
            } else {
                R.drawable.icon_lock_open
            }
        )
        binding.buttonOrientationLock.contentDescription = getString(
            if (orientationLocked) {
                R.string.orientation_locked
            } else {
                R.string.orientation_unlocked
            }
        )
    }

    private fun setAbRepeatStart() {
        val position = binding.videoPlayer.currentPositionMs()
        abStartMs = position
        if ((abEndMs ?: Long.MAX_VALUE) <= position) {
            abEndMs = null
        }
        updateAbRepeatUi()
        Toast.makeText(
            this,
            getString(R.string.ab_repeat_start_set, formatDuration(position)),
            Toast.LENGTH_SHORT
        ).show()
    }

    private fun setAbRepeatEnd() {
        val start = abStartMs
        if (start == null) {
            Toast.makeText(this, R.string.ab_repeat_need_start, Toast.LENGTH_SHORT).show()
            return
        }

        val position = binding.videoPlayer.currentPositionMs()
        if (position <= start + MIN_AB_REPEAT_DURATION_MS) {
            Toast.makeText(this, R.string.ab_repeat_need_later_end, Toast.LENGTH_SHORT).show()
            return
        }

        abEndMs = position
        updateAbRepeatUi()
        Toast.makeText(
            this,
            getString(R.string.ab_repeat_end_set, formatDuration(position)),
            Toast.LENGTH_SHORT
        ).show()
    }

    private fun clearAbRepeat(showToast: Boolean) {
        abStartMs = null
        abEndMs = null
        if (::binding.isInitialized) {
            updateAbRepeatUi()
        }
        if (showToast) {
            Toast.makeText(this, R.string.ab_repeat_cleared, Toast.LENGTH_SHORT).show()
        }
    }

    private fun updateAbRepeatUi() {
        val start = abStartMs
        val end = abEndMs
        binding.textAbRange.text = when {
            start == null -> getString(R.string.ab_repeat_not_set)
            end == null -> getString(R.string.ab_repeat_waiting_end, formatDuration(start))
            else -> getString(R.string.ab_repeat_range, formatDuration(start), formatDuration(end))
        }
        binding.buttonAbEnd.isEnabled = start != null
        binding.buttonAbClear.isEnabled = start != null || end != null
        binding.buttonAbEnd.alpha = if (binding.buttonAbEnd.isEnabled) 1f else 0.45f
        binding.buttonAbClear.alpha = if (binding.buttonAbClear.isEnabled) 1f else 0.45f
    }

    private fun enforceAbRepeat() {
        val start = abStartMs ?: return
        val end = abEndMs ?: return
        if (end <= start) {
            return
        }

        val position = binding.videoPlayer.currentPositionMs()
        if (position >= end) {
            binding.videoPlayer.seekTo(start)
        }
    }

    private fun onPlaybackEnded() {
        val repeatMode = sharedPrefs.getInt(PREF_REPEAT_MODE, REPEAT_MODE_ALL)
        when (repeatMode) {
            REPEAT_MODE_ONE -> {
                if (smoothSloMoEnabled) {
                    binding.videoPlayer.seekTo(0)
                    binding.videoPlayer.play()
                } else {
                    loadCurrentFile()
                }
            }
            else -> lifecycleScope.launch {
                createPlaylist()
                if (repeatMode == REPEAT_MODE_OFF &&
                    fileViewerViewModel.currentPlaylistIndex == fileViewerViewModel.playlist.lastIndex) {
                    return@launch
                }
                playlistNext(true)
                loadCurrentFile()
            }
        }
    }

    private fun formatDuration(durationMs: Long): String {
        val totalSeconds = durationMs.coerceAtLeast(0) / 1000
        val seconds = totalSeconds % 60
        val minutes = totalSeconds / 60 % 60
        val hours = totalSeconds / 3600
        return if (hours > 0) {
            "%d:%02d:%02d".format(hours, minutes, seconds)
        } else {
            "%d:%02d".format(minutes, seconds)
        }
    }

    private fun showPlaybackError(message: String) {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.error)
            .setMessage(message)
            .setCancelable(false)
            .setPositiveButton(R.string.ok) { _, _ -> goBackToExplorer() }
            .show()
    }

    companion object {
        private const val PREF_REPEAT_MODE = "playerRepeatMode"
        private const val PREF_SCALING_MODE = "videoScalingMode"
        private const val PREF_PLAYBACK_RATE = "videoPlaybackRate"
        private const val PREF_UNSAFE_EXTERNAL_OPEN = "usf_open"
        private const val PREF_UNSAFE_CAST = "usf_cast"
        private const val PREF_KNOWN_CAST_DEVICES = "castKnownDevices"
        private const val CAST_LOG_TAG = "DroidFSCast"
        private const val MAX_KNOWN_CAST_DEVICES = 8
        private const val REPEAT_MODE_OFF = 0
        private const val REPEAT_MODE_ONE = 1
        private const val REPEAT_MODE_ALL = 2
        private const val MIN_AB_REPEAT_DURATION_MS = 500L
        private const val LEGACY_SMOOTH_SLO_MO_CACHE_DIRECTORY = "smooth-slo-mo"
        private val PLAYBACK_RATES = floatArrayOf(
            0.1f,
            0.125f,
            0.25f,
            0.5f,
            0.75f,
            1f,
            1.25f,
            1.5f,
            2f,
            3f,
            4f
        )
        private const val NORMAL_PLAYBACK_RATE_INDEX = 5
    }
}
