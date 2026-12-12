package com.pulsemix.app.player

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import androidx.media3.session.MediaStyleNotificationHelper
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import com.pulsemix.app.MainActivity
import com.pulsemix.app.R

/**
 * Service de lecture : expose une MediaSession (notification média, casque,
 * commandes Bluetooth AVRCP). Les commandes next/previous — qu'elles viennent
 * du Bluetooth, du casque ou de la notification — passent par le
 * ForwardingPlayer et sont routées vers [PlayerCore], qui applique la
 * sémantique du mode courant (morceau suivant, ou phase suivante en Mix/DJ).
 */
class PlaybackService : MediaSessionService() {

    companion object {
        // Même ID que la notification auto de Media3 : si elle finit par
        // être postée, elle remplace la nôtre au lieu de se dupliquer.
        private const val NOTIF_ID = 1001
        private const val CHANNEL_ID = "playback"
        private const val ACTION_PREV = "com.pulsemix.app.PREV"
        private const val ACTION_TOGGLE = "com.pulsemix.app.TOGGLE"
        private const val ACTION_NEXT = "com.pulsemix.app.NEXT"
    }

    private var mediaSession: MediaSession? = null
    private var sessionIntent: PendingIntent? = null

    /** Fil d'écriture du journal, à l'écart du thread de lecture. */
    private val logScope = kotlinx.coroutines.CoroutineScope(
        kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO
    )

    // Notification média maison : sur certains appareils Media3 ne poste
    // jamais la sienne (onUpdateNotification jamais appelé, cf. service_log).
    // On construit donc nous-mêmes la notification à partir de l'état du
    // lecteur — titre + précédent / play-pause / suivant, style média
    // rattaché à la session (affichage écran verrouillé).
    private val notifListener = object : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) = updateNotification()
        override fun onMediaMetadataChanged(mediaMetadata: MediaMetadata) =
            updateNotification()

        override fun onMediaItemTransition(item: MediaItem?, reason: Int) {
            // La piste silencieuse du mode DJ boucle (REPEAT_MODE_ONE) :
            // chaque tour déclenchait cette transition et repostait la
            // notification DEUX FOIS PAR SECONDE, des heures durant
            // (constaté au journal) — gaspillage permanent et source
            // possible de micro-accrocs.
            if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT) return
            updateNotification()
        }
    }

    private fun actionIntent(action: String): PendingIntent =
        PendingIntent.getService(
            this, action.hashCode(),
            Intent(this, PlaybackService::class.java).setAction(action),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

    private fun updateNotification() {
        val session = mediaSession ?: return
        val player = session.player
        // Même sans morceau chargé, on poste : un démarrage par
        // startForegroundService (bouton du casque via MediaButtonReceiver,
        // appli à l'arrêt) EXIGE un startForeground sous ~5 s, sinon le
        // système tue l'appli (ForegroundServiceDidNotStartInTimeException,
        // vu en crash_log). L'ancien retour anticipé laissait ce contrat
        // sans réponse.
        val playing = player.isPlaying
        val meta = player.mediaMetadata
        val notif = NotificationCompat.Builder(this, CHANNEL_ID)
            // Icône monochrome dédiée : l'icône de l'appli (disque plein)
            // rendait une silhouette illisible/invisible dans la barre.
            .setSmallIcon(R.drawable.ic_stat_note)
            .setContentTitle(meta.title?.toString()?.ifBlank { null } ?: "PulseMix")
            .setContentText(meta.artist?.toString() ?: "")
            .setContentIntent(sessionIntent)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOnlyAlertOnce(true)
            .setOngoing(playing)
            .addAction(
                NotificationCompat.Action(
                    android.R.drawable.ic_media_previous, "Précédent",
                    actionIntent(ACTION_PREV)
                )
            )
            .addAction(
                if (playing) NotificationCompat.Action(
                    android.R.drawable.ic_media_pause, "Pause",
                    actionIntent(ACTION_TOGGLE)
                ) else NotificationCompat.Action(
                    android.R.drawable.ic_media_play, "Lecture",
                    actionIntent(ACTION_TOGGLE)
                )
            )
            .addAction(
                NotificationCompat.Action(
                    android.R.drawable.ic_media_next, "Suivant",
                    actionIntent(ACTION_NEXT)
                )
            )
            .setStyle(
                MediaStyleNotificationHelper.MediaStyle(session)
                    .setShowActionsInCompactView(0, 1, 2)
            )
            .build()
        try {
            if (playing) {
                startForeground(NOTIF_ID, notif)
            } else {
                // Passage premier plan puis détachement immédiat : le
                // contrat de startForegroundService est honoré (pas de
                // crash), la notification reste, et le service redevient
                // arrêtable par le système.
                startForeground(NOTIF_ID, notif)
                stopForeground(STOP_FOREGROUND_DETACH)
                getSystemService(NotificationManager::class.java)
                    ?.notify(NOTIF_ID, notif)
            }
            svcLog("notification postée (playing=$playing)")
        } catch (e: Exception) {
            svcLog("notification ÉCHEC : ${e::class.java.simpleName} ${e.message}")
        }
    }

    /**
     * Journal du service média : service_log.txt (interne + externe, comme
     * crash_log.txt — visible dans Android/data/.../files).
     *
     * Écrit hors du thread principal : cette trace part à chaque play/pause
     * et à chaque changement de morceau, et deux écritures disque au beau
     * milieu du service de lecture faisaient saccader l'interface.
     */
    private fun svcLog(message: String) {
        val line = "${java.util.Date()}: $message\n"
        logScope.launch {
            try {
                for (dir in listOfNotNull(filesDir, getExternalFilesDir(null))) {
                    val f = java.io.File(dir, "service_log.txt")
                    // Rotation partagée avec PlayerCore : on garde la fin du
                    // journal au lieu de tout effacer (cf. trimDiagFile).
                    PlayerCore.trimDiagFile(f)
                    f.appendText(line)
                }
            } catch (_: Exception) {
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        svcLog("onStartCommand (intent=${intent?.action})")
        when (intent?.action) {
            ACTION_PREV -> PlayerCore.previous()
            ACTION_TOGGLE -> PlayerCore.togglePlayPause()
            ACTION_NEXT -> PlayerCore.next()
        }
        updateNotification()
        return super.onStartCommand(intent, flags, startId)
    }

    override fun onUpdateNotification(
        session: MediaSession,
        startInForegroundRequired: Boolean
    ) {
        svcLog(
            "onUpdateNotification fg=$startInForegroundRequired " +
                "playing=${session.player.isPlaying} " +
                "items=${session.player.mediaItemCount}"
        )
        try {
            super.onUpdateNotification(session, startInForegroundRequired)
        } catch (e: Exception) {
            svcLog("onUpdateNotification ÉCHEC: ${e::class.java.simpleName} ${e.message}")
        }
    }

    /**
     * Le lecteur vu par la session média : la platine ACTIVE de
     * [PlayerCore], habillée — next/previous/seek routés vers PlayerCore,
     * progression réelle en mode DJ. Une instance par platine : la session
     * en change à chaque échange des rôles (voir [followActiveDeck]).
     */
    private class SessionPlayer(player: Player) : ForwardingPlayer(player) {
        // En DJ, ExoPlayer boucle sur une piste silencieuse minuscule :
        // la barre de progression de la notification affichait 0:00-0:00
        // en frétillant. On rapporte à la place la progression réelle du
        // passage DJ en cours (position dans le meilleur passage).
        // Durée et position d'ÉCOUTE réelles, extrapolées en temps réel
        // (PlayerCore.djPositionMs) : l'ancienne position, recalculée à
        // partir d'une progression rafraîchie toutes les ~0,7 s et d'une
        // durée qui n'était pas celle du passage joué, faisait reculer
        // puis bondir la barre de la notification — elle tremblotait.
        private fun djDurationMs(): Long? =
            if (PlayerCore.mode.value == PlayerMode.DJ)
                PlayerCore.djDurationMs().takeIf { it > 0L }
                    ?: PlayerCore.currentTrack.value?.segmentMs?.coerceAtLeast(1L)
            else null

        private fun djPos(d: Long): Long =
            if (PlayerCore.djDurationMs() > 0L) PlayerCore.djPositionMs()
            else (PlayerCore.progress.value * d).toLong().coerceIn(0L, d)

        override fun getDuration(): Long =
            djDurationMs() ?: super.getDuration()

        override fun getContentDuration(): Long =
            djDurationMs() ?: super.getContentDuration()

        override fun getCurrentPosition(): Long =
            djDurationMs()?.let { djPos(it) } ?: super.getCurrentPosition()

        override fun getContentPosition(): Long =
            djDurationMs()?.let { djPos(it) } ?: super.getContentPosition()

        override fun getBufferedPosition(): Long =
            djDurationMs() ?: super.getBufferedPosition()

        override fun isCurrentMediaItemSeekable(): Boolean =
            if (PlayerCore.mode.value == PlayerMode.DJ) true
            else super.isCurrentMediaItemSeekable()

        // Barre de la notification / de l'écran verrouillé / Bluetooth :
        // le MÊME déplacement en fondu que la barre de l'appli. Avant,
        // le seek allait droit à ExoPlayer — saut sec, sans transition
        // (et en DJ, il visait la piste silencieuse).
        private fun seekInCurrent(positionMs: Long) {
            val d = getDuration()
            if (d <= 0L || d == androidx.media3.common.C.TIME_UNSET) return
            PlayerCore.seekToFractionSmooth(
                (positionMs.toDouble() / d).toFloat().coerceIn(0f, 1f)
            )
        }

        override fun seekTo(positionMs: Long) = seekInCurrent(positionMs)

        override fun seekTo(mediaItemIndex: Int, positionMs: Long) {
            if (PlayerCore.mode.value == PlayerMode.DJ ||
                mediaItemIndex == currentMediaItemIndex
            ) seekInCurrent(positionMs)
            // Autre morceau de la file (liste de la voiture, du système) :
            // par PlayerCore, qui purge d'abord toute transition en vol
            else PlayerCore.seekFromSession(mediaItemIndex, positionMs)
        }

        override fun play() {
            if (!PlayerCore.resumeFromSession()) super.play()
        }

        override fun seekToNext() {
            PlayerCore.next()
        }

        override fun seekToNextMediaItem() {
            PlayerCore.next()
        }

        override fun seekToPrevious() {
            PlayerCore.previous()
        }

        override fun seekToPreviousMediaItem() {
            PlayerCore.previous()
        }

        override fun getAvailableCommands(): Player.Commands =
            super.getAvailableCommands().buildUpon()
                .addAll(
                    Player.COMMAND_SEEK_TO_NEXT,
                    Player.COMMAND_SEEK_TO_PREVIOUS,
                    Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
                    Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
                    Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM
                )
                .build()

        override fun isCommandAvailable(command: Int): Boolean =
            getAvailableCommands().contains(command)
    }

    /**
     * La platine active de [PlayerCore] vient de changer (fondu croisé :
     * les deux platines ont échangé leurs rôles). La session média et la
     * notification suivent : commandes Bluetooth, écran verrouillé et
     * voiture pilotent désormais la nouvelle platine — celle qui porte la
     * file et le morceau qui arrive.
     */
    private fun followActiveDeck(
        old: androidx.media3.exoplayer.ExoPlayer,
        new: androidx.media3.exoplayer.ExoPlayer
    ) {
        try {
            old.removeListener(notifListener)
        } catch (_: Exception) {
        }
        new.addListener(notifListener)
        try {
            mediaSession?.setPlayer(SessionPlayer(new))
        } catch (e: Exception) {
            svcLog("session : changement de platine ÉCHEC — ${e::class.java.simpleName} ${e.message}")
        }
        updateNotification()
    }

    override fun onCreate() {
        super.onCreate()
        PlayerCore.init(applicationContext)

        // Fournisseur de notification média explicite (titre + play/pause +
        // suivant/précédent) : ne pas dépendre du comportement par défaut.
        setMediaNotificationProvider(
            androidx.media3.session.DefaultMediaNotificationProvider.Builder(this)
                .build()
        )

        val forwarding = SessionPlayer(PlayerCore.exo)

        val si = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        sessionIntent = si

        mediaSession = try {
            buildSession(forwarding, si)
                .also { svcLog("onCreate : session média créée") }
        } catch (e: Exception) {
            svcLog("onCreate : ÉCHEC création session — ${e::class.java.simpleName} ${e.message}")
            null
        }

        // Canal + notification maison (voir notifListener)
        try {
            getSystemService(NotificationManager::class.java)
                ?.createNotificationChannel(
                    NotificationChannel(
                        CHANNEL_ID, "Lecture en cours",
                        NotificationManager.IMPORTANCE_LOW
                    )
                )
        } catch (_: Exception) {
        }
        PlayerCore.exo.addListener(notifListener)
        PlayerCore.onActiveDeckChanged = ::followActiveDeck
        updateNotification()
    }

    private fun buildSession(
        forwarding: Player,
        sessionIntent: PendingIntent
    ): MediaSession =
        MediaSession.Builder(this, forwarding)
            .setSessionActivity(sessionIntent)
            .setCallback(object : MediaSession.Callback {
                // « Play » depuis la voiture / le casque alors que rien n'est
                // chargé : reprendre la file restaurée (reprise de session).
                override fun onPlaybackResumption(
                    mediaSession: MediaSession,
                    controller: MediaSession.ControllerInfo
                ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
                    val exo = PlayerCore.exo
                    val items = (0 until exo.mediaItemCount).map { exo.getMediaItemAt(it) }
                    return Futures.immediateFuture(
                        MediaSession.MediaItemsWithStartPosition(
                            items,
                            exo.currentMediaItemIndex.coerceAtLeast(0),
                            exo.currentPosition.coerceAtLeast(0L)
                        )
                    )
                }
            })
            .build()

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? =
        mediaSession

    override fun onTaskRemoved(rootIntent: Intent?) {
        val player = mediaSession?.player
        if (player == null || !player.playWhenReady || player.mediaItemCount == 0) {
            stopSelf()
        }
    }

    override fun onDestroy() {
        PlayerCore.onActiveDeckChanged = null
        try {
            PlayerCore.exo.removeListener(notifListener)
        } catch (_: Exception) {
        }
        try {
            getSystemService(NotificationManager::class.java)?.cancel(NOTIF_ID)
        } catch (_: Exception) {
        }
        mediaSession?.release()
        mediaSession = null
        logScope.cancel()
        super.onDestroy()
    }
}
