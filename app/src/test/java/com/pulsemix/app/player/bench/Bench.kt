package com.pulsemix.app.player.bench

import android.content.Context
import android.net.Uri
import android.os.Looper
import android.os.SystemClock
import androidx.media3.exoplayer.ExoPlayer
import com.pulsemix.app.data.Track
import com.pulsemix.app.player.DeckEngine
import com.pulsemix.app.player.PlayerCore
import org.robolectric.Shadows.shadowOf
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit
import kotlin.math.PI
import kotlin.math.sin

/**
 * Banc d'essai des transitions : le VRAI [PlayerCore] — ses deux platines
 * ExoPlayer, son moteur, ses déclencheurs — tourne en JVM (Robolectric) sur
 * des fichiers WAV générés et une sortie audio simulée en temps réel
 * ([RealTimeAudioTrack]).
 *
 * Le temps est le temps RÉEL : l'horloge d'Android (figée sous Robolectric)
 * est asservie à l'horloge de la machine, parce que media3 extrapole la
 * position de lecture avec `System.nanoTime()` — deux horloges qui ne
 * marcheraient pas du même pas donneraient des positions fausses.
 */
internal class Bench(private val ctx: Context) {

    private val uptime0 = SystemClock.uptimeMillis()
    private val nano0 = System.nanoTime()
    private val main = shadowOf(Looper.getMainLooper())

    /** Temps écoulé depuis la création du banc (ms). */
    val now: Long get() = (System.nanoTime() - nano0) / 1_000_000L

    /** Les relevés pris pendant [runFor], pour le compte rendu d'échec. */
    val trace = ArrayList<String>()

    /** Réglages lus par PlayerCore.init : à poser AVANT. */
    fun settings(crossfade: Boolean = true, crossfadeSeconds: Int = 3) {
        ctx.getSharedPreferences("settings", Context.MODE_PRIVATE).edit()
            .putBoolean("crossfade", crossfade)
            .putInt("crossfadeSeconds", crossfadeSeconds)
            // Volume = gain de fondu pur : les rampes se lisent telles quelles
            .putBoolean("normalizeVolume", false)
            .putBoolean("skipIntros", false)
            .commit()
    }

    /**
     * Met le lecteur en état de jouer : réglages, initialisation, et [n]
     * morceaux de [seconds] s — plus longs que n'importe quel tampon de
     * sortie, comme de vrais morceaux (une piste de sortie ne démarre
     * qu'une fois son tampon plein : un fichier plus court que lui ne
     * partirait qu'à sa toute fin).
     */
    fun start(n: Int, seconds: Double = 60.0, crossfadeSeconds: Int = 3): List<Track> {
        val list = tracks(n, seconds)
        settings(crossfadeSeconds = crossfadeSeconds)
        PlayerCore.init(ctx)
        if (PlayerCore.shuffle.value) PlayerCore.setShuffle(false)
        while (PlayerCore.repeatMode.value != 0) PlayerCore.cycleRepeat()
        return list
    }

    /**
     * Place la lecture à [remainMs] de la fin du morceau en cours, par un
     * saut direct (celui que ferait la session média) : les scénarios de
     * fin de morceau n'ont pas à jouer une minute entière.
     */
    fun jumpToRemaining(remainMs: Long) {
        check(runUntil(5_000) { players[engine.active].duration > 0 }) { "durée inconnue" }
        val p = players[engine.active]
        PlayerCore.seekFromSession(p.currentMediaItemIndex, p.duration - remainMs)
    }

    /** Laisse tourner [ms] et rend le temps pendant lequel DEUX sorties s'entendaient. */
    fun overlapDuring(ms: Long): Long {
        var overlapMs = 0L
        var last = now
        runFor(ms, everyMs = 50) { t ->
            if (audibleCount >= 2) overlapMs += t - last
            last = t
        }
        return overlapMs
    }

    /** [n] morceaux WAV de [seconds] s (sinusoïdes de hauteurs différentes). */
    fun tracks(n: Int, seconds: Double): List<Track> {
        val dir = File(ctx.cacheDir, "bench").apply { mkdirs() }
        return (1..n).map { i ->
            val f = File(dir, "piste$i.wav")
            writeWav(f, seconds, 220.0 * i)
            Track(
                uri = Uri.fromFile(f).toString(),
                title = "Piste $i",
                artist = "Banc",
                durationMs = (seconds * 1000).toLong()
            )
        }
    }

    /**
     * Laisse tourner le lecteur [ms] millisecondes de temps réel. Le fil de
     * test EST le fil principal d'Android : il en exécute les tâches à
     * l'heure, pendant que les fils de lecture d'ExoPlayer tournent seuls.
     */
    fun runFor(ms: Long, everyMs: Long = 100L, sample: (Long) -> Unit = {}) {
        val end = now + ms
        var nextSample = now
        while (now < end) {
            val behind = uptime0 + now - SystemClock.uptimeMillis()
            if (behind > 0) main.idleFor(behind, TimeUnit.MILLISECONDS) else main.idle()
            if (now >= nextSample) {
                nextSample = now + everyMs
                trace += snapshot()
                sample(now)
            }
            Thread.sleep(2)
        }
    }

    /** Attend que [cond] soit vraie, [timeoutMs] au plus. */
    fun runUntil(timeoutMs: Long, cond: () -> Boolean): Boolean {
        val end = now + timeoutMs
        while (now < end) {
            if (cond()) return true
            runFor(20L, everyMs = 100L)
        }
        return cond()
    }

    val engine: DeckEngine
        get() = PlayerCore::class.java.getDeclaredField("engine")
            .apply { isAccessible = true }.get(PlayerCore) as DeckEngine

    /** Les lecteurs des deux platines, dans l'ordre A, B. */
    val players: List<ExoPlayer>
        get() {
            val decks = PlayerCore::class.java.getDeclaredField("decks")
                .apply { isAccessible = true }.get(PlayerCore) as List<*>
            return decks.map { d ->
                d!!.javaClass.getDeclaredMethod("getPlayer")
                    .apply { isAccessible = true }.invoke(d) as ExoPlayer
            }
        }

    /** Nombre de pistes de sortie qui s'entendent à cet instant. */
    val audibleCount: Int get() = RealTimeAudioTrack.live.count { it.audible }

    fun snapshot(): String {
        val e = engine
        val ps = players
        val decks = ps.mapIndexed { i, p ->
            "${"AB"[i]}[st=${p.playbackState} pwr=${p.playWhenReady} play=${p.isPlaying} " +
                "idx=${p.currentMediaItemIndex}/${p.mediaItemCount} pos=${p.currentPosition} " +
                "vol=${"%.2f".format(p.volume)}]"
        }.joinToString(" ")
        val outs = RealTimeAudioTrack.live.joinToString(" ") {
            "#${it.serial}(${if (it.isPlaying) "joue" else "arrêt"} v=${"%.2f".format(it.volume)} " +
                "tampon=${it.capacityMs}ms" +
                (if (it.lastStartLagMs >= 0) " départ+${it.lastStartLagMs}ms" else "") +
                "${if (it.audible) " AUDIBLE" else ""})"
        }
        return "t=${"%6d".format(now)} « ${PlayerCore.currentTrack.value?.title} » " +
            "lecture=${PlayerCore.isPlaying.value} active=${"AB"[e.active]} gain=${"%.2f".format(e.mainGain)} " +
            "fondu=${e.fading} attente=${e.pendingRequest != null} armée=${e.armedTarget?.index} | " +
            "$decks | sorties: $outs"
    }

    /** Le journal des transitions écrit par PlayerCore (service_log.txt). */
    fun journal(): List<String> {
        // Écrit par un fil d'arrière-plan : lui laisser le temps de finir
        Thread.sleep(150)
        val f = File(ctx.filesDir, "service_log.txt")
        return if (f.exists()) f.readLines() else emptyList()
    }

    /** Compte rendu complet, pour les messages d'échec. */
    fun report(): String =
        "\n--- journal\n" + journal().joinToString("\n") +
            "\n--- relevés\n" + trace.joinToString("\n") + "\n"

    companion object {
        fun writeWav(f: File, seconds: Double, freq: Double, rate: Int = 22_050) {
            val n = (seconds * rate).toInt()
            val data = ByteBuffer.allocate(n * 2).order(ByteOrder.LITTLE_ENDIAN)
            for (i in 0 until n) {
                data.putShort((sin(2 * PI * freq * i / rate) * 8000).toInt().toShort())
            }
            val h = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
            h.put("RIFF".toByteArray()).putInt(36 + n * 2).put("WAVE".toByteArray())
            h.put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(1)
            h.putInt(rate).putInt(rate * 2).putShort(2).putShort(16)
            h.put("data".toByteArray()).putInt(n * 2)
            f.outputStream().use {
                it.write(h.array())
                it.write(data.array())
            }
        }
    }
}
