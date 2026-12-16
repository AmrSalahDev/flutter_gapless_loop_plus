package com.fluttergaplessloop

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.util.Log

/**
 * Manages Android audio focus and audio route change notifications.
 *
 * Audio focus prevents multiple apps from playing audio simultaneously.
 * This manager requests [AudioManager.AUDIOFOCUS_GAIN] before playback and responds
 * to focus changes per Android audio best practices.
 *
 * ## Shared focus
 * Multiple [LoopAudioEngine] instances within the same process (e.g. loop + drone + drum
 * players) must share a single focus request. Each instance calls [requestAudioFocus] /
 * [abandonAudioFocus]; the companion object reference-counts the calls and only interacts
 * with [AudioManager] when the count crosses 0 ↔ 1. All registered instances receive
 * system focus-change events so they can react (duck, pause, resume) together.
 *
 * Route changes (headphone unplug) are detected via [AudioManager.ACTION_AUDIO_BECOMING_NOISY].
 *
 * ## Lifecycle
 * 1. Call [initialize] once after construction to register receivers.
 * 2. Call [requestAudioFocus] before [android.media.AudioTrack.play].
 * 3. Call [abandonAudioFocus] on pause/stop.
 * 4. Call [dispose] when the engine is torn down.
 *
 * All callbacks fire on the Android main thread. Dispatch to coroutines as needed.
 */
class AudioSessionManager(internal val context: Context) {

    companion object {
        private const val TAG = "AudioSessionManager"

        // ── Shared focus state (process-wide) ──────────────────────────────

        private val lock = Any()

        /** All instances that have called requestAudioFocus and not yet abandonAudioFocus. */
        private val activeManagers = mutableListOf<AudioSessionManager>()

        /** API 26+ shared focus request; null when no engine holds focus. */
        private var sharedFocusRequest: AudioFocusRequest? = null

        /** Single listener registered with AudioManager for the whole process. */
        private val sharedFocusListener = AudioManager.OnAudioFocusChangeListener { change ->
            Log.d(TAG, "Shared focus change: $change")
            val snapshot = synchronized(lock) { activeManagers.toList() }
            snapshot.forEach { it.handleFocusChange(change) }
        }

        /**
         * Requests focus from the system if this is the first active engine.
         * Returns true if focus is (or was already) granted.
         */
        internal fun requestShared(manager: AudioSessionManager): Boolean {
            synchronized(lock) {
                val alreadyHeld = activeManagers.isNotEmpty()
                activeManagers.add(manager)
                if (alreadyHeld) {
                    Log.i(TAG, "Shared focus already held — skipping system request")
                    return true
                }
                // First engine: actually request from the system.
                val am = manager.context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
                val granted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                        .setAudioAttributes(manager.audioAttributes)
                        .setAcceptsDelayedFocusGain(false)
                        .setOnAudioFocusChangeListener(sharedFocusListener)
                        .build()
                    sharedFocusRequest = req
                    am.requestAudioFocus(req) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
                } else {
                    @Suppress("DEPRECATION")
                    am.requestAudioFocus(
                        sharedFocusListener,
                        AudioManager.STREAM_MUSIC,
                        AudioManager.AUDIOFOCUS_GAIN
                    ) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
                }
                Log.i(TAG, "Shared focus requested from system: granted=$granted")
                return granted
            }
        }

        /**
         * Releases this engine's hold on shared focus. Only abandons the system focus
         * request when the last active engine unregisters.
         */
        internal fun abandonShared(manager: AudioSessionManager) {
            synchronized(lock) {
                activeManagers.remove(manager)
                if (activeManagers.isNotEmpty()) {
                    Log.i(TAG, "Shared focus retained — other engines still active")
                    return
                }
                // Last engine: actually abandon with the system.
                val am = manager.context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    sharedFocusRequest?.let { am.abandonAudioFocusRequest(it) }
                    sharedFocusRequest = null
                } else {
                    @Suppress("DEPRECATION")
                    am.abandonAudioFocus(sharedFocusListener)
                }
                Log.i(TAG, "Shared focus abandoned (last engine)")
            }
        }
    }

    // ─── Callbacks ─────────────────────────────────────────────────────────

    /** Called on permanent focus loss (another app starts playing). Stop playback. */
    var onFocusLoss: (() -> Unit)? = null

    /** Called on transient focus loss (phone call). Pause; resume on [onFocusGain]. */
    var onFocusLossTransient: (() -> Unit)? = null

    /** Called when focus is regained after a transient loss. Resume if was playing. */
    var onFocusGain: (() -> Unit)? = null

    /**
     * Called when the system requests volume ducking or restoration.
     * Argument: 0.2f = duck to 20%, 1.0f = restore full volume.
     */
    var onDuckVolume: ((Float) -> Unit)? = null

    /**
     * Called when the audio route changes requiring a pause.
     * Argument: "headphonesUnplugged" (matches iOS route change reason string).
     */
    var onRouteChange: ((String) -> Unit)? = null

    // ─── AudioAttributes ──────────────────────────────────────────────────

    /**
     * AudioAttributes for media music playback.
     * Pass to [android.media.AudioTrack.Builder.setAudioAttributes] so the system
     * applies correct routing, volume, and focus policies.
     */
    val audioAttributes: AudioAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
        .build()

    // ─── Private state ─────────────────────────────────────────────────────

    private var noisyReceiver: BroadcastReceiver? = null

    /** Set to true when we paused due to transient focus loss, so we auto-resume on GAIN. */
    private var wasPlayingBeforeTransientLoss = false

    // ─── Public API ────────────────────────────────────────────────────────

    /**
     * Registers the [AudioManager.ACTION_AUDIO_BECOMING_NOISY] broadcast receiver.
     * Must be called once before any playback begins.
     */
    fun initialize() {
        registerNoisyReceiver()
        Log.i(TAG, "Initialized")
    }

    /**
     * Joins the shared audio focus pool. No-op if this instance is already registered.
     *
     * @return true if focus is granted (or already held by another engine in-process).
     */
    fun requestAudioFocus(): Boolean {
        val granted = requestShared(this)
        Log.i(TAG, "requestAudioFocus: granted=$granted")
        return granted
    }

    /**
     * Leaves the shared audio focus pool. The system focus is only truly abandoned
     * when all in-process engines have called this method.
     */
    fun abandonAudioFocus() {
        abandonShared(this)
        Log.i(TAG, "abandonAudioFocus (shared)")
    }

    /**
     * Releases all resources. Must be called when [LoopAudioEngine.dispose] is called.
     * After dispose the instance must not be reused.
     */
    fun dispose() {
        abandonAudioFocus()
        unregisterNoisyReceiver()
        onFocusLoss          = null
        onFocusLossTransient = null
        onFocusGain          = null
        onDuckVolume         = null
        onRouteChange        = null
        Log.i(TAG, "Disposed")
    }

    // ─── Internal ─────────────────────────────────────────────────────────

    /** Called by the companion's shared listener on every system focus change. */
    internal fun handleFocusChange(change: Int) {
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS -> {
                // Permanent loss: another app owns audio. Stop completely.
                onFocusLoss?.invoke()
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                // Temporary loss (phone call). Pause; will resume on GAIN.
                wasPlayingBeforeTransientLoss = true
                onFocusLossTransient?.invoke()
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                // Another app needs brief audio (navigation prompt). Duck to 20%.
                onDuckVolume?.invoke(0.2f)
            }
            AudioManager.AUDIOFOCUS_GAIN -> {
                // Focus restored. Un-duck; resume if we paused due to transient loss.
                onDuckVolume?.invoke(1.0f)
                if (wasPlayingBeforeTransientLoss) {
                    wasPlayingBeforeTransientLoss = false
                    onFocusGain?.invoke()
                }
            }
        }
    }

    // ─── Private ──────────────────────────────────────────────────────────

    private fun registerNoisyReceiver() {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) {
                    Log.i(TAG, "BECOMING_NOISY — headphones unplugged")
                    onRouteChange?.invoke("headphonesUnplugged")
                }
            }
        }
        context.registerReceiver(receiver, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY))
        noisyReceiver = receiver
        Log.d(TAG, "BECOMING_NOISY receiver registered")
    }

    private fun unregisterNoisyReceiver() {
        noisyReceiver?.let { receiver ->
            try {
                context.unregisterReceiver(receiver)
                Log.d(TAG, "BECOMING_NOISY receiver unregistered")
            } catch (e: IllegalArgumentException) {
                // Receiver was never registered (e.g. dispose before initialize)
                Log.w(TAG, "Receiver not registered: ${e.message}")
            }
            noisyReceiver = null
        }
    }
}
