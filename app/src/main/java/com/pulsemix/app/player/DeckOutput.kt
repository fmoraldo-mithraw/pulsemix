package com.pulsemix.app.player

import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.DefaultAudioTrackBufferSizeProvider

/**
 * Taille du tampon de sortie (la piste AudioTrack) d'une platine :
 * [pcmBufferMs] de son, EXACTEMENT — quelle que soit la vitesse maximale
 * que media3 annonce.
 *
 * Pourquoi une classe pour si peu : le fournisseur par défaut de media3
 * multiplie sa taille par `maxAudioTrackPlaybackSpeed`, et ce facteur vaut
 * **8** dès que la vitesse passe par la piste système
 * (`setEnableAudioTrackPlaybackParams`). Les « 2 s » demandées devenaient
 * donc SEIZE secondes. Or Android ne fait sortir aucun son d'une piste tant
 * que son tampon n'a pas été rempli une première fois jusqu'en haut (seuil
 * de démarrage = capacité), et un lecteur n'y écrit que ce qu'il décode —
 * une dizaine de fois le temps réel : chaque lancement, chaque saut, chaque
 * platine de réserve attendait une à deux secondes avant son premier son.
 * Le moteur de transitions, qui attend que l'entrant sonne pour échanger
 * les rôles, renonçait alors au fondu — plus aucune transition.
 *
 * Deux secondes restent huit fois la réserve par défaut de media3 (250 ms),
 * se remplissent en deux dixièmes de seconde, et suffisent largement à la
 * plage de vitesse de l'appli (0,76 à 1,24) : pour accepter une vitesse,
 * la piste système exige un tampon d'à peu près la latence de la sortie
 * multipliée par cette vitesse — quelques dixièmes de seconde, Bluetooth
 * compris.
 */
internal class DeckBufferSize(private val pcmBufferMs: Long) :
    DefaultAudioSink.AudioTrackBufferSizeProvider {

    private val fallback = DefaultAudioTrackBufferSizeProvider.Builder().build()

    override fun getBufferSizeInBytes(
        minBufferSizeInBytes: Int,
        encoding: Int,
        outputMode: Int,
        pcmFrameSize: Int,
        sampleRate: Int,
        bitrate: Int,
        maxAudioTrackPlaybackSpeed: Double
    ): Int =
        if (outputMode == DefaultAudioSink.OUTPUT_MODE_PCM) {
            pcmBytes(pcmBufferMs, minBufferSizeInBytes, pcmFrameSize, sampleRate)
        } else {
            // Flux compressé remis tel quel à la sortie (AC-3 sur un
            // ampli…) : pas de PCM à dimensionner, la règle de media3.
            fallback.getBufferSizeInBytes(
                minBufferSizeInBytes, encoding, outputMode, pcmFrameSize,
                sampleRate, bitrate, maxAudioTrackPlaybackSpeed
            )
        }

    companion object {
        /**
         * Octets de [bufferMs] de PCM à [sampleRate] Hz, trames de
         * [pcmFrameSize] octets : jamais moins que le minimum exigé par la
         * sortie ([minBufferSizeInBytes]), et toujours un nombre entier de
         * trames.
         */
        fun pcmBytes(
            bufferMs: Long,
            minBufferSizeInBytes: Int,
            pcmFrameSize: Int,
            sampleRate: Int
        ): Int {
            val frame = pcmFrameSize.coerceAtLeast(1).toLong()
            val wanted = bufferMs.coerceAtLeast(0L) * sampleRate.coerceAtLeast(0) / 1_000L * frame
            val bytes = maxOf(wanted, minBufferSizeInBytes.toLong())
            val whole = (bytes + frame - 1) / frame * frame
            // Borne d'un Int, ramenée à un nombre entier de trames.
            return minOf(whole, Int.MAX_VALUE / frame * frame).toInt()
        }
    }
}
