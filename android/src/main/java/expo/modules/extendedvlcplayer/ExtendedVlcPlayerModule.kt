package expo.modules.extendedvlcplayer

import android.os.Build
import expo.modules.kotlin.functions.Queues
import expo.modules.kotlin.modules.Module
import expo.modules.kotlin.modules.ModuleDefinition
import expo.modules.kotlin.records.Field
import expo.modules.kotlin.records.Record

/**
 * TurboModule for `extended-vlc-player` on Android.
 *
 * Note: VLC playback itself happens inside the `ExtendedVlcPlayerView`
 * (which hosts libVLC's `SurfaceView`). This module just exposes the
 * TurboModule methods that the JS side calls; picture-in-picture
 * activation goes through the host activity because Android requires
 * the activity to be in resumed state to enter PiP.
 */
class ExtendedVlcPlayerModule : Module() {
  override fun definition() = ModuleDefinition {
    Name("ExtendedVlcPlayer")

    AsyncFunction("createPlayer") {
      val context = appContext.reactContext
        ?: throw IllegalStateException("React context is not available")
      PlayerRegistry.create(context).first
    }.runOnQueue(Queues.MAIN)

    AsyncFunction("destroyPlayer") { instanceId: Int ->
      PlayerRegistry.destroy(instanceId)
    }.runOnQueue(Queues.MAIN)

    View(ExtendedVlcPlayerViewComponentView::class) {
      Name("ExtendedVlcPlayerView")
      Events(
        "onLoad",
        "onTracksChanged",
        "onProgress",
        "onPlaying",
        "onPaused",
        "onEnded",
        "onError",
        "onBuffering",
        "onPictureInPictureStart",
        "onPictureInPictureStop"
      )
      Prop("player") { view: ExtendedVlcPlayerViewComponentView, id: Int ->
        view.setPlayer(id)
      }
      Prop("contentFit") { view: ExtendedVlcPlayerViewComponentView, fit: String ->
        view.setContentFit(fit)
      }
      Prop("startsPictureInPictureAutomatically") { view: ExtendedVlcPlayerViewComponentView, enabled: Boolean ->
        view.setAutoEnterPiP(enabled)
      }
    }

    AsyncFunction("isPictureInPictureSupported") {
      Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
        appContext.currentActivity?.application?.packageManager?.hasSystemFeature(
          android.content.pm.PackageManager.FEATURE_PICTURE_IN_PICTURE
        ) == true
    }

    // Android < 12 has no auto-enter flag, so entering PiP on home / gesture
    // navigation has to happen from onUserLeaveHint. On 12+ the activity's
    // PictureInPictureParams (auto-enter) handle it without a flash.
    OnUserLeavesActivity {
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) return@OnUserLeavesActivity
      PlayerRegistry.autoPiPCandidate()?.enterPiP()
    }

    AsyncFunction("isPictureInPictureActive") { instanceId: Int ->
      PlayerRegistry.session(instanceId)?.isInPiP() ?: false
    }

    AsyncFunction("play") { instanceId: Int ->
      PlayerRegistry.session(instanceId)?.play()
    }

    AsyncFunction("pause") { instanceId: Int ->
      PlayerRegistry.session(instanceId)?.pause()
    }

    AsyncFunction("stop") { instanceId: Int ->
      PlayerRegistry.session(instanceId)?.stop()
    }

    AsyncFunction("seek") { instanceId: Int, seconds: Double ->
      PlayerRegistry.session(instanceId)?.seekTo(seconds)
    }

    AsyncFunction("setRate") { instanceId: Int, rate: Double ->
      PlayerRegistry.session(instanceId)?.setRate(rate.toFloat())
    }

    AsyncFunction("setVolume") { instanceId: Int, volume: Double ->
      PlayerRegistry.session(instanceId)?.setVolume(volume.toFloat().coerceIn(0f, 1f))
    }

    AsyncFunction("setAudioTrack") { instanceId: Int, index: Int ->
      PlayerRegistry.session(instanceId)?.setAudioTrack(index)
    }

    AsyncFunction("setSubtitleTrack") { instanceId: Int, index: Int ->
      PlayerRegistry.session(instanceId)?.setSubtitleTrack(index)
    }

    AsyncFunction("replace") { instanceId: Int, payload: ReplacePayload ->
      // Look the session up after waiting: it may be destroyed meanwhile.
      PlayerRegistry.awaitReleases()
      val session = PlayerRegistry.session(instanceId) ?: return@AsyncFunction
      val uri = payload.uri.trim()
      if (uri.isEmpty()) return@AsyncFunction
      val url = if (uri.startsWith("http://") || uri.startsWith("https://") || uri.startsWith("file://")) {
        uri
      } else {
        "https://$uri"
      }
      session.replace(url)
    }

    AsyncFunction("startPictureInPicture") { instanceId: Int ->
      val session = PlayerRegistry.session(instanceId) ?: return@AsyncFunction false
      session.activityProvider = session.activityProvider ?: { appContext.currentActivity }
      return@AsyncFunction session.enterPiP()
    }.runOnQueue(Queues.MAIN)

    AsyncFunction("stopPictureInPicture") { instanceId: Int ->
      val session = PlayerRegistry.session(instanceId) ?: return@AsyncFunction false
      session.requestExitPiP()
      return@AsyncFunction true
    }.runOnQueue(Queues.MAIN)
  }

}

class ReplacePayload(
  @Field val uri: String = "",
  @Field val headers: Map<String, String>? = null,
  @Field val drm: Any? = null,
  @Field val instanceId: Int = 0
) : Record
