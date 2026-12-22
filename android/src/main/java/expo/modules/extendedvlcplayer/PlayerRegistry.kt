package expo.modules.extendedvlcplayer

import android.app.Activity
import android.content.Context
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.util.Log
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * Process-wide registry of active player sessions, keyed by the integer
 * id allocated by the JS hook.
 */
object PlayerRegistry {
  private val sessions = mutableMapOf<Int, PlayerSession>()
  private val sessionIdsByView = mutableMapOf<android.view.View, Int>()
  @Volatile var currentActivity: Activity? = null
  private val releaseExecutor = Executors.newSingleThreadExecutor()

  fun releaseInBackground(block: () -> Unit) {
    releaseExecutor.execute {
      try {
        block()
      } catch (error: Throwable) {
        Log.w("ExtendedVlcPlayer", "release failed: ${error.message}")
      }
    }
  }

  /**
   * Waits for destroyed players to close their streams. Many IPTV accounts
   * allow one connection, so the next stream must not open before that.
   * Bounded, and must never be called on the main thread.
   */
  fun awaitReleases() {
    try {
      releaseExecutor.submit {}.get(3, TimeUnit.SECONDS)
    } catch (error: TimeoutException) {
      Log.w("ExtendedVlcPlayer", "previous player is still closing")
    }
  }

  @Synchronized
  fun create(context: Context): Pair<Int, PlayerSession> {
    val id = (sessions.keys.maxOrNull() ?: 0) + 1
    val session = PlayerSession(id, context.applicationContext)
    sessions[id] = session
    return id to session
  }

  @Synchronized
  fun get(id: Int): PlayerSession? = sessions[id]

  @Synchronized
  fun destroy(id: Int) {
    val session = sessions.remove(id) ?: return
    val view = sessionIdsByView.entries.firstOrNull { it.value == id }?.key
    if (view != null) sessionIdsByView.remove(view)
    session.release()
  }

  @Synchronized
  fun attachView(view: android.view.View, id: Int) {
    sessionIdsByView[view] = id
  }

  @Synchronized
  fun detachView(view: android.view.View) {
    sessionIdsByView.remove(view)
  }

  /** The mounted, playing session that asked to enter PiP automatically. */
  @Synchronized
  fun autoPiPCandidate(): PlayerSession? =
    sessions.values.firstOrNull { it.shouldAutoEnterPiP() }

  fun session(id: Int): PlayerSession? = get(id)
}
