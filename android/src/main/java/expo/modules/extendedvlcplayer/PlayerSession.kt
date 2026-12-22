package expo.modules.extendedvlcplayer

import android.app.Activity
import android.app.PictureInPictureParams
import android.content.Context
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.util.Rational
import android.view.SurfaceHolder
import android.view.SurfaceView
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer
import org.videolan.libvlc.interfaces.IVLCVout

/**
 * One session per JS player. Owns the libVLC `MediaPlayer` and a
 * `SurfaceView` that the `ExtendedVlcPlayerView` adopts into its
 * view hierarchy.
 */
class PlayerSession(
  val id: Int,
  private val context: Context
) {
  private companion object {
    const val TAG = "ExtendedVlcPlayer"
  }

  private val surfaceView = SurfaceView(context)
  val drawable: SurfaceView get() = surfaceView

  // LibVLC appends its default audio/video options to this list while it
  // initializes. A Kotlin `listOf` is immutable and causes
  // UnsupportedOperationException inside LibVLC's constructor.
  private val libVlc = LibVLC(context, mutableListOf("--no-osd", "--no-stats"))
  val mediaPlayer = MediaPlayer(libVlc)

  // Event sinks. Wired up by the Fabric view component when the view
  // mounts; the player fires them on the main thread via `mediaPlayer.EventListener`.
  var onLoad: ((Map<String, Any>) -> Unit)? = null
  var onTracksChanged: ((Map<String, Any>) -> Unit)? = null
  var onProgress: ((Map<String, Any>) -> Unit)? = null
  var onPlaying: ((Map<String, Any>) -> Unit)? = null
  var onPaused: ((Map<String, Any>) -> Unit)? = null
  var onEnded: (() -> Unit)? = null
  var onError: ((Map<String, Any>) -> Unit)? = null
  var onBuffering: ((Map<String, Any>) -> Unit)? = null
  var onPictureInPictureStart: (() -> Unit)? = null
  var onPictureInPictureStop: (() -> Unit)? = null

  private var currentMedia: Media? = null
  private var isAttached = false
  private var isInPiP = false
  // Natural video aspect ratio (SAR applied), reported by libVLC's vout.
  private var videoRatio: Rational? = null
  private val videoLayoutListener = IVLCVout.OnNewVideoLayoutListener { _, _, _, visibleWidth, visibleHeight, sarNum, sarDen ->
    if (visibleWidth > 0 && visibleHeight > 0) {
      val w = if (sarNum > 0 && sarDen > 0) visibleWidth.toLong() * sarNum / sarDen else visibleWidth.toLong()
      videoRatio = Rational(w.toInt().coerceAtLeast(1), visibleHeight)
      mainHandler.post { updatePiPParams() }
    }
  }
  // Resolved by the view that currently hosts this session; PlayerRegistry's
  // `currentActivity` is only a fallback.
  var activityProvider: (() -> Activity?)? = null
  // Mirrors the `startsPictureInPictureAutomatically` prop. Auto-entering
  // is only armed while the host view is mounted and the stream is playing.
  var autoEnterPiP = false
    set(value) {
      field = value
      updatePiPParams(force = true)
    }
  private var contentFit = "contain"
  private val mainHandler = Handler(Looper.getMainLooper())
  private var durationSecondsCache = 0.0
  private var durationPollAttempts = 0
  private var pendingSeekSeconds: Double? = null
  private var didEmitDurationLoad = false
  private var lastTracksSignature = ""
  // Set once a seek is applied to `mediaPlayer.time`; cleared once playback
  // confirms it (or after the deadline below). Verified from TimeChanged,
  // since libVLC can silently drop a `time` assignment made too early.
  private var seekVerifyTarget: Double? = null
  private var seekVerifyDeadlineMs: Long = 0
  private var lastSeekReapplyMs: Long = 0
  private val durationPollRunnable = object : Runnable {
    override fun run() {
      val duration = readDurationSeconds()
      if (duration > 0) {
        durationSecondsCache = duration
        applyPendingSeekIfReady()
        emitDurationLoadIfReady()
        emitProgress()
        durationPollAttempts = 0
        return
      }

      durationPollAttempts += 1
      if (durationPollAttempts < 40) {
        mainHandler.postDelayed(this, 250L)
      } else {
        durationPollAttempts = 0
      }
    }
  }

  init {
    surfaceView.holder.addCallback(object : SurfaceHolder.Callback {
      override fun surfaceCreated(holder: SurfaceHolder) {
        Log.i(TAG, "surfaceCreated id=$id")
        attachSurfaceIfReady()
      }

      override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}

      override fun surfaceDestroyed(holder: SurfaceHolder) {
        Log.i(TAG, "surfaceDestroyed id=$id")
        val vout = mediaPlayer.getVLCVout()
        if (vout.areViewsAttached()) {
          vout.detachViews()
        }
        isAttached = false
      }
    })

    mediaPlayer.setEventListener { event ->
      when (event.type) {
        MediaPlayer.Event.Playing -> {
          Log.i(
            TAG,
            "event Playing id=$id length=${mediaPlayer.getLength()} videoTracks=${mediaPlayer.getVideoTracksCount()} audioTracks=${mediaPlayer.getAudioTracksCount()}"
          )
          durationSecondsCache = readDurationSeconds()
          applyPendingSeekIfReady()
          emitDurationLoadIfReady()
          emitTracksIfChanged()
          updatePiPParams()
          onPlaying?.invoke(mapOf("duration" to durationSecondsCache))
          if (durationSecondsCache > 0) emitProgress() else scheduleDurationPolling()
        }
        MediaPlayer.Event.Paused -> {
          updatePiPParams()
          onPaused?.invoke(emptyMap())
        }
        MediaPlayer.Event.Stopped -> onEnded?.invoke()
        MediaPlayer.Event.EndReached -> onEnded?.invoke()
        MediaPlayer.Event.EncounteredError -> {
          Log.e(TAG, "event EncounteredError id=$id")
          onError?.invoke(
            mapOf(
              "message" to "libVLC error",
              "code" to "VLC_ERROR",
              "domain" to "libVLC"
            )
          )
        }
        MediaPlayer.Event.Buffering -> onBuffering?.invoke(mapOf("isBuffering" to (event.getBuffering() < 100.0f)))
        MediaPlayer.Event.Opening -> {
          Log.i(TAG, "event Opening id=$id")
          onLoad?.invoke(mapOf("duration" to readDurationSeconds()) + tracksPayload())
          scheduleDurationPolling()
        }
        MediaPlayer.Event.TimeChanged -> {
          val duration = readDurationSeconds()
          if (duration > 0) {
            durationSecondsCache = duration
            emitDurationLoadIfReady()
          } else {
            scheduleDurationPolling()
          }
          applyPendingSeekIfReady()
          verifySeekIfNeeded(mediaPlayer.time / 1000.0)
          emitProgress()
        }
        MediaPlayer.Event.Vout -> updatePiPParams()
        MediaPlayer.Event.ESAdded,
        MediaPlayer.Event.ESDeleted,
        MediaPlayer.Event.ESSelected -> {
          emitTracksIfChanged()
          updatePiPParams()
        }
      }
    }
  }

  fun replace(uri: String) {
    Log.i(TAG, "replace id=$id scheme=${Uri.parse(uri).scheme} host=${Uri.parse(uri).host}")
    currentMedia?.release()
    val media = Media(libVlc, Uri.parse(uri))
    // IPTV HTTP/TS feeds are sensitive to short network jitter. Keep a
    // bounded live buffer and allow the HTTP access module to reconnect
    // without rebuilding the native player session.
    media.addOption(":network-caching=3000")
    media.addOption(":live-caching=3000")
    media.addOption(":http-reconnect=true")
    currentMedia = media
    videoRatio = null
    mainHandler.removeCallbacks(durationPollRunnable)
    durationSecondsCache = 0.0
    durationPollAttempts = 0
    pendingSeekSeconds = null
    didEmitDurationLoad = false
    lastTracksSignature = ""
    seekVerifyTarget = null
    seekVerifyDeadlineMs = 0
    lastSeekReapplyMs = 0
    mediaPlayer.media = media
    mediaPlayer.play()
  }

  fun setContentFit(value: String) {
    contentFit = value
    applyVideoScale(if (isInPiP) "contain" else value)
  }

  private fun applyVideoScale(value: String) {
    mediaPlayer.setVideoScale(
      when (value) {
        "cover" -> MediaPlayer.ScaleType.SURFACE_FILL
        "fill" -> MediaPlayer.ScaleType.SURFACE_FIT_SCREEN
        else -> MediaPlayer.ScaleType.SURFACE_BEST_FIT
      }
    )
  }

  fun updateVideoLayout(width: Int, height: Int) {
    if (width <= 0 || height <= 0) return
    val vout = mediaPlayer.getVLCVout()
    if (vout.areViewsAttached()) {
      vout.setWindowSize(width, height)
    }
    if (surfaceView.holder.surface.isValid) {
      surfaceView.holder.setFixedSize(width, height)
    }
  }

  /**
   * Attaches the actual Android surface when it is available.
   *
   * SurfaceView callbacks can be delivered before or after the Fabric view
   * is adopted into the hierarchy, so callers also invoke this after adding
   * the child view. Keeping this operation idempotent prevents repeated VLC
   * output recreation during layout passes.
   */
  fun attachSurfaceIfReady() {
    val holder = surfaceView.holder
    if (!holder.surface.isValid || isAttached) {
      updateVideoLayout(surfaceView.width, surfaceView.height)
      return
    }

    val vout = mediaPlayer.getVLCVout()
    // Bind the holder's actual Surface directly. This avoids the LibVLC
    // window bridge path, which can fail under Expo/Fabric with
    // "request 1 not implemented" and leave audio playing over a black
    // video surface.
    vout.setVideoSurface(holder.surface, holder)
    vout.attachViews(videoLayoutListener)
    isAttached = true
    updateVideoLayout(surfaceView.width, surfaceView.height)
  }

  private fun readDurationSeconds(): Double {
    val duration = mediaPlayer.getLength() / 1000.0
    return if (duration > 0) duration else durationSecondsCache
  }

  private fun emitDurationLoadIfReady() {
    if (durationSecondsCache <= 0 || didEmitDurationLoad) return
    didEmitDurationLoad = true
    onLoad?.invoke(mapOf("duration" to durationSecondsCache) + tracksPayload())
  }

  private fun audioDescriptions(): List<MediaPlayer.TrackDescription> =
    (mediaPlayer.audioTracks ?: emptyArray()).filter { it.id >= 0 }

  private fun subtitleDescriptions(): List<MediaPlayer.TrackDescription> =
    (mediaPlayer.spuTracks ?: emptyArray()).filter { it.id >= 0 }

  /** Elementary-stream id → language from the current media's tracks. */
  private fun trackLanguages(): Map<Int, String> {
    val media = currentMedia ?: return emptyMap()
    val result = mutableMapOf<Int, String>()
    for (i in 0 until media.trackCount) {
      val track = media.getTrack(i) ?: continue
      val language = track.language
      if (!language.isNullOrBlank()) result[track.id] = language
    }
    return result
  }

  private fun trackEntry(index: Int, track: MediaPlayer.TrackDescription, language: String?, selected: Boolean): Map<String, Any> {
    val entry = mutableMapOf<String, Any>(
      "index" to index,
      "label" to (track.name ?: "Track ${index + 1}"),
      "selected" to selected
    )
    if (!language.isNullOrBlank()) entry["language"] = language
    return entry
  }

  private fun tracksPayload(): Map<String, Any> {
    val languages = trackLanguages()
    val audioSelected = mediaPlayer.audioTrack
    val spuSelected = mediaPlayer.spuTrack
    return mapOf(
      "audioTracks" to audioDescriptions().mapIndexed { i, t -> trackEntry(i, t, languages[t.id], t.id == audioSelected) },
      "textTracks" to subtitleDescriptions().mapIndexed { i, t -> trackEntry(i, t, languages[t.id], t.id == spuSelected) }
    )
  }

  private fun emitTracksIfChanged() {
    val signature = audioDescriptions().joinToString(",") { "${it.id}:${it.name}" } +
      "|${mediaPlayer.audioTrack}|" +
      subtitleDescriptions().joinToString(",") { "${it.id}:${it.name}" } +
      "|${mediaPlayer.spuTrack}"
    if (signature == lastTracksSignature) return
    lastTracksSignature = signature
    onTracksChanged?.invoke(tracksPayload())
  }

  private fun emitProgress() {
    val current = mediaPlayer.time / 1000.0
    val total = durationSecondsCache
    onProgress?.invoke(
      mapOf(
        "currentTime" to current,
        "duration" to total,
        "position" to (if (total > 0) current / total else 0.0)
      )
    )
  }

  private fun scheduleDurationPolling() {
    if (durationSecondsCache > 0 || durationPollAttempts > 0) return
    durationPollAttempts = 0
    mainHandler.post(durationPollRunnable)
  }

  private fun applyPendingSeekIfReady() {
    val target = pendingSeekSeconds ?: return
    // Only apply once playback has actually started: libVLC can silently
    // drop a `time` assignment made before playback begins, which is why a
    // seek could appear to "take" but then continue from the original
    // position.
    if (!mediaPlayer.isPlaying) return
    pendingSeekSeconds = null
    val now = System.currentTimeMillis()
    seekVerifyTarget = target
    seekVerifyDeadlineMs = now + 5000L
    lastSeekReapplyMs = now
    mediaPlayer.time = (target * 1000).toLong()
  }

  /**
   * Re-asserts `mediaPlayer.time` if the reported time drifts back from a
   * just-applied seek target — libVLC can accept the assignment but then
   * keep delivering pre-seek time updates for a beat on HLS VOD.
   */
  private fun verifySeekIfNeeded(currentSeconds: Double) {
    val target = seekVerifyTarget ?: return
    val now = System.currentTimeMillis()
    if (Math.abs(currentSeconds - target) <= 3.0) {
      seekVerifyTarget = null
      return
    }
    if (now >= seekVerifyDeadlineMs) {
      seekVerifyTarget = null
      return
    }
    if (now - lastSeekReapplyMs < 500L) return
    lastSeekReapplyMs = now
    Log.i(TAG, "seek re-apply target=$target current=$currentSeconds")
    mediaPlayer.time = (target * 1000).toLong()
  }

  fun play() = mediaPlayer.play()
  fun pause() = mediaPlayer.pause()
  fun stop() = mediaPlayer.stop()

  fun seekTo(seconds: Double) {
    val target = seconds.coerceAtLeast(0.0)
    pendingSeekSeconds = target
    applyPendingSeekIfReady()
  }

  fun setRate(rate: Float) {
    mediaPlayer.rate = rate.coerceIn(0.1f, 4.0f)
  }

  fun setVolume(volume: Float) {
    mediaPlayer.volume = (volume * 100).toInt() // libVLC volume is 0..100
  }

  fun setAudioTrack(index: Int) {
    val tracks = audioDescriptions()
    if (index < 0) mediaPlayer.audioTrack = -1
    else if (index in tracks.indices) mediaPlayer.audioTrack = tracks[index].id
    emitTracksIfChanged()
  }

  fun setSubtitleTrack(index: Int) {
    val tracks = subtitleDescriptions()
    if (index < 0) mediaPlayer.spuTrack = -1
    else if (index in tracks.indices) mediaPlayer.spuTrack = tracks[index].id
    emitTracksIfChanged()
  }

  fun isInPiP(): Boolean = isInPiP

  private fun hostActivity(): Activity? = activityProvider?.invoke() ?: PlayerRegistry.currentActivity

  fun isPiPSupported(): Boolean =
    Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
      context.packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_PICTURE_IN_PICTURE)

  /** True when leaving the app (home / gesture navigation) should open PiP. */
  fun shouldAutoEnterPiP(): Boolean =
    autoEnterPiP && !isInPiP && surfaceView.isAttachedToWindow && mediaPlayer.isPlaying

  /** Video aspect ratio, clamped to what the system accepts for PiP. */
  private fun pipAspectRatio(): Rational {
    // Never derive this from the surface: the surface follows the (possibly
    // stretched / zoomed) screen layout, not the picture.
    val ratio = videoRatio ?: return Rational(16, 9)
    val value = ratio.toDouble()
    return when {
      value > 2.39 -> Rational(239, 100)
      value < 1.0 / 2.39 -> Rational(100, 239)
      else -> ratio
    }
  }

  private fun buildPiPParams(autoEnter: Boolean): PictureInPictureParams {
    val builder = PictureInPictureParams.Builder().setAspectRatio(pipAspectRatio())
    // Lets the system animate from the video rectangle instead of the whole
    // activity, so the transition shows the picture and not the controls.
    val rect = Rect()
    if (surfaceView.getGlobalVisibleRect(rect) && !rect.isEmpty) builder.setSourceRectHint(rect)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) builder.setAutoEnterEnabled(autoEnter)
    return builder.build()
  }

  /**
   * Pushes aspect ratio / auto-enter state to the activity. Event-driven
   * callers are ignored unless this session owns PiP, so an unrelated
   * session can't overwrite the params; `force` is for ownership changes.
   */
  fun updatePiPParams(force: Boolean = false) {
    if (!force && !autoEnterPiP && !isInPiP) return
    if (!isPiPSupported()) return
    val activity = hostActivity() ?: return
    try {
      activity.setPictureInPictureParams(buildPiPParams(shouldAutoEnterPiP()))
    } catch (error: Throwable) {
      Log.w(TAG, "setPictureInPictureParams failed: ${error.message}")
    }
  }

  fun enterPiP(): Boolean {
    if (!isPiPSupported()) return false
    val activity = hostActivity() ?: return false
    if (isInPiP || activity.isInPictureInPictureMode) return true
    return try {
      activity.enterPictureInPictureMode(buildPiPParams(false))
    } catch (error: Throwable) {
      Log.w(TAG, "enterPictureInPictureMode failed: ${error.message}")
      false
    }
  }

  fun setInPiP(value: Boolean) {
    Log.i(TAG, "setInPiP id=$id value=$value was=$isInPiP")
    if (isInPiP == value) return
    isInPiP = value
    // The PiP window always shows the whole picture; the screen's zoom /
    // stretch modes would crop it in a window this small.
    applyVideoScale(if (value) "contain" else contentFit)
    if (value) {
      onPictureInPictureStart?.invoke()
      return
    }
    onPictureInPictureStop?.invoke()
    updatePiPParams()
    // Closing the PiP window (X) leaves the activity stopped, whereas
    // expanding it back leaves it started. A dismissed window must not
    // keep streaming invisibly.
    mainHandler.postDelayed({
      val owner = hostActivity() as? androidx.lifecycle.LifecycleOwner ?: return@postDelayed
      if (!isInPiP && !owner.lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)) {
        mediaPlayer.pause()
      }
    }, 300L)
  }

  fun requestExitPiP() {
    val activity = hostActivity() ?: return
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && activity.isInPictureInPictureMode) {
      // Bring the task back to the foreground (expands the PiP window).
      val intent = context.packageManager.getLaunchIntentForPackage(context.packageName) ?: return
      intent.addFlags(android.content.Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP)
      activity.startActivity(intent)
    }
  }

  fun release() {
    // Anything still touching the player on the main thread would block on
    // the native lock that stop() holds below.
    mainHandler.removeCallbacksAndMessages(null)
    mediaPlayer.setEventListener(null)
    val vout = mediaPlayer.getVLCVout()
    if (vout.areViewsAttached()) {
      vout.detachViews()
    }
    // stop() joins libVLC's input thread and can take seconds: ANR on main.
    PlayerRegistry.releaseInBackground {
      mediaPlayer.stop()
      currentMedia?.release()
      libVlc.release()
    }
  }

}
