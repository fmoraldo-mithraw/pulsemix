package com.pulsemix.app.player

import android.app.AlarmManager
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.UserManager
import androidx.core.app.NotificationCompat
import com.pulsemix.app.R

/**
 * Réveil AVANT le premier déverrouillage (redémarrage de nuit : mise à
 * jour, redémarrage automatique programmé). Tant que le téléphone n'a pas
 * été déverrouillé, Android ne livre pas BOOT_COMPLETED et le stockage de
 * l'appli (réveils, bibliothèque, musique) est illisible : le réveil
 * restait muet jusqu'au déverrouillage.
 *
 * La prochaine sonnerie est donc recopiée dans le stockage « appareil »
 * (lisible dès le démarrage) à chaque programmation ; au démarrage
 * verrouillé, [LockedBootReceiver] la ré-arme, et [LockedAlarmReceiver]
 * sonne avec l'alarme du système (pas la musique, inaccessible) — 5 min
 * au plus, bouton « Arrêter » dans la notification. Au déverrouillage,
 * tout repasse par le réveil normal.
 *
 * Rien ici ne touche au stockage chiffré par l'identifiant (prefs
 * habituelles, bibliothèque) : ce code tourne avant le déverrouillage.
 */
object LockedAlarms {
    private const val PREFS = "alarm_device"
    private const val KEY_AT = "nextAt"
    private const val KEY_LABEL = "label"
    private const val KEY_ALARM_ID = "alarmId"
    /** Sonnerie jouée avant déverrouillage : id du réveil (-1 = agenda). */
    private const val KEY_FIRED_ID = "firedId"
    private const val KEY_FIRED_AT = "firedAt"
    private const val REQ_LOCKED = 4250
    private const val NOTIF_ID = 4
    private const val MAX_RING_MS = 5 * 60_000L
    const val ACTION_LOCKED_FIRE = "com.pulsemix.app.LOCKED_ALARM_FIRE"
    const val ACTION_LOCKED_STOP = "com.pulsemix.app.LOCKED_ALARM_STOP"

    private fun prefs(context: Context) =
        context.createDeviceProtectedStorageContext()
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun isUnlocked(context: Context): Boolean = try {
        context.getSystemService(UserManager::class.java)?.isUserUnlocked != false
    } catch (_: Exception) {
        true
    }

    /** Recopie la prochaine sonnerie (appelé par AlarmClock.schedule). */
    fun remember(context: Context, at: Long, label: String, alarmId: Int) {
        try {
            prefs(context).edit().putLong(KEY_AT, at).putString(KEY_LABEL, label)
                .putInt(KEY_ALARM_ID, alarmId).apply()
        } catch (_: Exception) {
        }
    }

    fun forget(context: Context) {
        try {
            prefs(context).edit().remove(KEY_AT).remove(KEY_LABEL).remove(KEY_ALARM_ID).apply()
        } catch (_: Exception) {
        }
    }

    /**
     * Après déverrouillage : la sonnerie jouée verrouillée, s'il y en a eu
     * une — (id du réveil, heure prévue), consommée. Sert à désactiver un
     * réveil unique qui a sonné ainsi (sinon il resonnait le lendemain) et
     * à ne pas le compter comme manqué.
     */
    fun consumeFired(context: Context): Pair<Int, Long>? = try {
        val p = prefs(context)
        val at = p.getLong(KEY_FIRED_AT, 0L)
        if (at <= 0L) null
        else {
            val id = p.getInt(KEY_FIRED_ID, -1)
            p.edit().remove(KEY_FIRED_AT).remove(KEY_FIRED_ID).apply()
            id to at
        }
    } catch (_: Exception) {
        null
    }

    private fun pending(context: Context): PendingIntent =
        PendingIntent.getBroadcast(
            context, REQ_LOCKED,
            Intent(context, LockedAlarmReceiver::class.java).setAction(ACTION_LOCKED_FIRE),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

    /** Déverrouillé : le réveil normal reprend la main, l'alarme de
     *  secours d'avant déverrouillage n'a plus lieu d'être. */
    fun cancelLocked(context: Context) {
        try {
            context.getSystemService(AlarmManager::class.java)?.cancel(pending(context))
        } catch (_: Exception) {
        }
    }

    /** Démarrage verrouillé : ré-arme la sonnerie recopiée. */
    fun armFromDeviceStorage(context: Context) {
        val p = try {
            prefs(context)
        } catch (_: Exception) {
            return
        }
        val at = p.getLong(KEY_AT, 0L)
        val now = System.currentTimeMillis()
        // Échue pendant le redémarrage (moins de 10 min) : sonne tout de suite
        if (at <= 0L || at < now - 10 * 60_000L) return
        val am = context.getSystemService(AlarmManager::class.java) ?: return
        val trigger = maxOf(at, now + 1_000L)
        try {
            am.setAlarmClock(AlarmManager.AlarmClockInfo(trigger, null), pending(context))
        } catch (_: SecurityException) {
            am.setWindow(AlarmManager.RTC_WAKEUP, trigger, 60_000L, pending(context))
        } catch (_: Exception) {
        }
    }

    // ------------------------------------------------------- sonnerie

    private var player: android.media.MediaPlayer? = null
    private val handler by lazy { Handler(Looper.getMainLooper()) }
    private val autoStop = Runnable { stop(null) }

    fun ring(context: Context) {
        if (player != null) return
        try {
            val p = prefs(context)
            p.edit().putLong(KEY_FIRED_AT, p.getLong(KEY_AT, System.currentTimeMillis()))
                .putInt(KEY_FIRED_ID, p.getInt(KEY_ALARM_ID, -1)).apply()
        } catch (_: Exception) {
        }
        val label = try {
            prefs(context).getString(KEY_LABEL, null)
        } catch (_: Exception) {
            null
        } ?: "Réveil PulseMix"
        val uris = listOfNotNull(
            android.media.RingtoneManager.getActualDefaultRingtoneUri(
                context, android.media.RingtoneManager.TYPE_ALARM
            ),
            android.provider.Settings.System.DEFAULT_ALARM_ALERT_URI
        )
        for (uri in uris) {
            val mp = android.media.MediaPlayer()
            try {
                mp.setAudioAttributes(
                    android.media.AudioAttributes.Builder()
                        .setUsage(android.media.AudioAttributes.USAGE_ALARM)
                        .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                )
                mp.setDataSource(context, uri)
                mp.isLooping = true
                mp.prepare()
                mp.start()
                player = mp
                break
            } catch (_: Exception) {
                try {
                    mp.release()
                } catch (_: Exception) {
                }
            }
        }
        handler.removeCallbacks(autoStop)
        handler.postDelayed(autoStop, MAX_RING_MS)
        try {
            AlarmService.ensureChannel(context)
            val stop = PendingIntent.getBroadcast(
                context, REQ_LOCKED + 1,
                Intent(context, LockedAlarmReceiver::class.java).setAction(ACTION_LOCKED_STOP),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val n = NotificationCompat.Builder(context, "alarm")
                .setSmallIcon(R.drawable.ic_app)
                .setContentTitle(label)
                .setContentText("Déverrouille le téléphone pour la musique du réveil.")
                .setCategory(NotificationCompat.CATEGORY_ALARM)
                .setPriority(NotificationCompat.PRIORITY_MAX)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setOngoing(true)
                .setDeleteIntent(stop)
                .addAction(0, "Arrêter", stop)
                .build()
            context.getSystemService(NotificationManager::class.java)?.notify(NOTIF_ID, n)
        } catch (_: Exception) {
        }
    }

    /** Coupe la sonnerie d'avant déverrouillage (bouton, 5 min écoulées,
     *  déverrouillage). [context] null : notification laissée en place. */
    fun stop(context: Context?) {
        handler.removeCallbacks(autoStop)
        val mp = player
        player = null
        if (mp != null) {
            try {
                mp.stop()
            } catch (_: Exception) {
            }
            try {
                mp.release()
            } catch (_: Exception) {
            }
        }
        if (context != null) {
            try {
                context.getSystemService(NotificationManager::class.java)?.cancel(NOTIF_ID)
            } catch (_: Exception) {
            }
        }
    }
}

/** Démarrage du téléphone AVANT déverrouillage : ré-arme la sonnerie
 *  recopiée dans le stockage appareil. */
class LockedBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_LOCKED_BOOT_COMPLETED) return
        if (LockedAlarms.isUnlocked(context)) return // BOOT_COMPLETED suivra
        LockedAlarms.armFromDeviceStorage(context)
    }
}

/** Sonnerie d'avant déverrouillage (voir [LockedAlarms]). */
class LockedAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            LockedAlarms.ACTION_LOCKED_FIRE -> {
                // Déverrouillé entre-temps : le réveil normal, ré-armé au
                // déverrouillage, sonne avec la musique.
                if (LockedAlarms.isUnlocked(context)) return
                LockedAlarms.ring(context)
            }
            LockedAlarms.ACTION_LOCKED_STOP -> LockedAlarms.stop(context)
        }
    }
}
