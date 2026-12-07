package com.pulsemix.app.player

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.UserManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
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
 * verrouillé, [LockedBootReceiver] la ré-arme. À l'heure dite :
 *  - toujours verrouillé : [LockedRingService] (service au premier plan,
 *    pour ne pas être tué ou gelé en pleine sonnerie) sonne avec l'alarme
 *    du système — la musique est inaccessible — 5 min au plus, bouton
 *    « Arrêter » ;
 *  - déjà déverrouillé (le réveil normal n'a pas forcément été ré-armé à
 *    temps) : c'est le réveil normal, avec sa musique, qui sonne.
 *
 * Rien ici ne touche au stockage chiffré par l'identifiant (prefs
 * habituelles, bibliothèque) tant que le téléphone est verrouillé.
 */
object LockedAlarms {
    private const val PREFS = "alarm_device"
    private const val KEY_AT = "nextAt"
    private const val KEY_LABEL = "label"
    private const val KEY_ALARM_ID = "alarmId"
    private const val KEY_SOURCE = "source"
    /** Sonnerie jouée avant déverrouillage : id du réveil (-1 = agenda). */
    private const val KEY_FIRED_ID = "firedId"
    private const val KEY_FIRED_AT = "firedAt"
    private const val REQ_LOCKED = 4250
    const val NOTIF_ID = 4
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
    fun remember(context: Context, at: Long, label: String, alarmId: Int, source: String) {
        try {
            prefs(context).edit().putLong(KEY_AT, at).putString(KEY_LABEL, label)
                .putInt(KEY_ALARM_ID, alarmId).putString(KEY_SOURCE, source).apply()
        } catch (_: Exception) {
        }
    }

    fun forget(context: Context) {
        try {
            prefs(context).edit().remove(KEY_AT).remove(KEY_LABEL)
                .remove(KEY_ALARM_ID).remove(KEY_SOURCE).apply()
        } catch (_: Exception) {
        }
    }

    /** Sonnerie recopiée, si elle est échue à l'instant (de 10 min avant
     *  à 2 min après maintenant) : (id du réveil, source, titre). */
    fun dueNow(context: Context): Triple<Int, String, String>? = try {
        val p = prefs(context)
        val at = p.getLong(KEY_AT, 0L)
        val now = System.currentTimeMillis()
        if (at <= 0L || at < now - 10 * 60_000L || at > now + 2 * 60_000L) null
        else Triple(
            p.getInt(KEY_ALARM_ID, -1),
            p.getString(KEY_SOURCE, null) ?: "mix:douce",
            p.getString(KEY_LABEL, null) ?: "Réveil PulseMix"
        )
    } catch (_: Exception) {
        null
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

    /** Déverrouillé et ré-armé : l'alarme de secours d'avant
     *  déverrouillage n'a plus lieu d'être. */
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
    private var appCtx: Context? = null
    private val handler by lazy { Handler(Looper.getMainLooper()) }
    private val autoStop = Runnable { appCtx?.let { stop(it) } }

    fun stopIntent(context: Context): PendingIntent =
        PendingIntent.getService(
            context, REQ_LOCKED + 1,
            Intent(context, LockedRingService::class.java).setAction(ACTION_LOCKED_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

    fun buildNotification(context: Context): Notification {
        AlarmService.ensureChannel(context)
        val label = try {
            prefs(context).getString(KEY_LABEL, null)
        } catch (_: Exception) {
            null
        } ?: "Réveil PulseMix"
        val stop = stopIntent(context)
        return NotificationCompat.Builder(context, "alarm")
            .setSmallIcon(R.drawable.ic_app)
            .setContentTitle(label)
            .setContentText("Le téléphone a redémarré : sonnerie de secours (sans la musique).")
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOngoing(true)
            .setDeleteIntent(stop)
            .addAction(0, "Arrêter", stop)
            .build()
    }

    /** Lance la sonnerie système (depuis [LockedRingService]). */
    fun ring(context: Context) {
        if (player != null) return
        appCtx = context.applicationContext
        try {
            val p = prefs(context)
            p.edit().putLong(KEY_FIRED_AT, p.getLong(KEY_AT, System.currentTimeMillis()))
                .putInt(KEY_FIRED_ID, p.getInt(KEY_ALARM_ID, -1)).apply()
        } catch (_: Exception) {
        }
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
    }

    /** Coupe la sonnerie (bouton, notification balayée, 5 min écoulées) et
     *  arrête le service qui la protège. */
    fun stop(context: Context) {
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
        try {
            context.getSystemService(NotificationManager::class.java)?.cancel(NOTIF_ID)
        } catch (_: Exception) {
        }
        try {
            context.stopService(Intent(context, LockedRingService::class.java))
        } catch (_: Exception) {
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

/** Heure de la sonnerie recopiée (voir [LockedAlarms]). */
class LockedAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != LockedAlarms.ACTION_LOCKED_FIRE) return
        if (!LockedAlarms.isUnlocked(context)) {
            // Toujours verrouillé : sonnerie système, protégée par un
            // service au premier plan (permis depuis une alarme-réveil)
            try {
                ContextCompat.startForegroundService(
                    context, Intent(context, LockedRingService::class.java)
                )
            } catch (_: Exception) {
                // Service refusé : sonner quand même, sans protection
                LockedAlarms.ring(context)
                try {
                    context.getSystemService(NotificationManager::class.java)
                        ?.notify(LockedAlarms.NOTIF_ID, LockedAlarms.buildNotification(context))
                } catch (_: Exception) {
                }
            }
            return
        }
        // Déverrouillé entre-temps, mais cette alarme de secours n'a pas été
        // annulée : le réveil normal n'a pas (encore) été ré-armé — c'est
        // lui qui sonne, avec sa musique, plutôt que rien.
        val due = LockedAlarms.dueNow(context) ?: return
        com.pulsemix.app.Graph.init(context)
        val result = goAsync()
        val done = java.util.concurrent.atomic.AtomicBoolean(false)
        fun finish() {
            if (done.compareAndSet(false, true)) {
                try {
                    result.finish()
                } catch (_: Exception) {
                }
            }
        }
        Handler(Looper.getMainLooper()).postDelayed({ finish() }, 25_000L)
        try {
            AlarmClock.fireAfterLockedBoot(context, due.first, due.second, due.third) { finish() }
        } catch (_: Exception) {
            finish()
        }
    }
}

/**
 * Sonnerie d'avant déverrouillage, au premier plan : un simple receveur
 * laissait le processus « en cache » — tué (sonnerie coupée net) ou gelé
 * (arrêt automatique jamais exécuté) en pleine sonnerie.
 */
class LockedRingService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == LockedAlarms.ACTION_LOCKED_STOP) {
            LockedAlarms.stop(this)
            stopSelf()
            return START_NOT_STICKY
        }
        val n = LockedAlarms.buildNotification(this)
        try {
            startForeground(LockedAlarms.NOTIF_ID, n)
        } catch (_: Exception) {
            try {
                getSystemService(NotificationManager::class.java)?.notify(LockedAlarms.NOTIF_ID, n)
            } catch (_: Exception) {
            }
        }
        LockedAlarms.ring(this)
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        // Le service s'arrête (bouton, 5 min) : la sonnerie avec lui
        LockedAlarms.stop(this)
        super.onDestroy()
    }
}
