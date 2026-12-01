package moe.antimony.hoshi.features.sasayaki

import android.content.Intent
import android.os.Binder
import android.os.IBinder
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import moe.antimony.hoshi.R

/** Keeps the reader's active audiobook audible with the screen off. The reader owns its player. */
@OptIn(UnstableApi::class)
class SasayakiPlaybackService : MediaSessionService() {
    internal inner class SessionBinder : Binder() {
        fun attach(session: MediaSession) = addSession(session)
    }

    override fun onCreate() {
        super.onCreate()
        setMediaNotificationProvider(
            DefaultMediaNotificationProvider.Builder(this)
                .setNotificationId(2407)
                .setChannelId("sasayaki_playback")
                .setChannelName(R.string.sasayaki_playback)
                .build(),
        )
    }

    override fun onBind(intent: Intent?): IBinder? {
        val binder = super.onBind(intent)
        return if (intent?.action == Attach) SessionBinder() else binder
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? =
        if (controllerInfo.packageName == packageName || controllerInfo.isTrusted) sessions.lastOrNull() else null

    internal companion object {
        const val Attach = "moe.antimony.hoshi.sasayaki.ATTACH"
    }
}
