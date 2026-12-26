package bob.lumia.play.player

import android.app.PendingIntent
import android.content.Intent
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/** Media session for notification, lock screen, Bluetooth buttons and background audio. */
@UnstableApi
class PlaybackService : MediaSessionService() {
    private var session: MediaSession? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    override fun onCreate() {
        super.onCreate()
        val player = PlayerHolder.obtain(this)
        val open = PendingIntent.getActivity(this, 0, Intent(this, PlayerActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        session = MediaSession.Builder(this, player).setSessionActivity(open).setCallback(ConnectFilter(packageName)).build()
        // the player is rebuilt on decoder fallback / engine toggle: keep the session on the current instance
        scope.launch { PlayerHolder.playerFlow.collect { p -> if (p != null && session?.player !== p) session?.player = p } }
    }

    /**
     * The service is exported (the system and Bluetooth/lock-screen controllers must reach it), so filter who may
     * connect: this app (notification, PlayerActivity), trusted controllers (System UI, apps holding
     * MEDIA_CONTENT_CONTROL or an enabled notification listener, e.g. a watch app) and the platform's legacy session
     * bridge (whose callers Android already restricts to those same apps). Anything else is refused.
     */
    private class ConnectFilter(private val own: String) : MediaSession.Callback {
        override fun onConnect(session: MediaSession, controller: MediaSession.ControllerInfo): MediaSession.ConnectionResult {
            val ok = controller.packageName == own || controller.isTrusted ||
                controller.packageName == MediaSession.ControllerInfo.LEGACY_CONTROLLER_PACKAGE_NAME
            return if (ok) super.onConnect(session, controller) else MediaSession.ConnectionResult.reject()
        }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = session

    override fun onTaskRemoved(rootIntent: Intent?) {
        val p = session?.player
        if (p == null || !p.playWhenReady || p.mediaItemCount == 0) { PlayerHolder.saveResume(); stopSelf() }
    }

    override fun onDestroy() {
        scope.cancel()
        session?.release(); session = null
        // The service can be destroyed (task removed, system reclaim) while PlayerActivity is still
        // alive on screen: releasing the shared player then would kill playback under the UI and
        // leave the activity bound to a dead instance. Only release when no activity holds it;
        // a later controller bind recreates this service around the same player.
        if (!PlayerHolder.hasLiveActivity) PlayerHolder.releaseAll()
        super.onDestroy()
    }
}
