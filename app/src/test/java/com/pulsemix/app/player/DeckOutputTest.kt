package com.pulsemix.app.player

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.exoplayer.audio.DefaultAudioSink
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Taille du tampon de sortie d'une platine. Ce test garde une erreur qui a
 * coûté tous les fondus d'une version : media3 multipliait par 8 la taille
 * demandée (vitesse par la piste système), et une piste de 16 s met une à
 * deux secondes à sortir son premier son.
 */
class DeckOutputTest {

    private val twoSeconds = DeckBufferSize(2_000L)

    private fun pcm(
        sampleRate: Int,
        frameSize: Int,
        minBytes: Int = 14_144,
        maxSpeed: Double = 1.0
    ) = twoSeconds.getBufferSizeInBytes(
        minBytes, C.ENCODING_PCM_16BIT, DefaultAudioSink.OUTPUT_MODE_PCM,
        frameSize, sampleRate, Format.NO_VALUE, maxSpeed
    )

    @Test
    fun `deux secondes de PCM, exactement`() {
        // 44,1 kHz stéréo 16 bits : 2 s = 88 200 trames de 4 octets
        assertEquals(352_800, pcm(44_100, 4))
        assertEquals(384_000, pcm(48_000, 4))
        assertEquals(88_200, pcm(22_050, 2))
        // 96 kHz stéréo
        assertEquals(768_000, pcm(96_000, 4))
    }

    @Test
    fun `la vitesse maximale annoncee par media3 ne grossit pas le tampon`() {
        // LE défaut corrigé : ×8 dès que la vitesse passe par la piste.
        assertEquals(pcm(44_100, 4, maxSpeed = 1.0), pcm(44_100, 4, maxSpeed = 8.0))
        assertEquals(352_800, pcm(44_100, 4, maxSpeed = DefaultAudioSink.MAX_PLAYBACK_SPEED.toDouble()))
    }

    @Test
    fun `jamais moins que le minimum de la sortie, toujours des trames entieres`() {
        // Une sortie qui exige plus de deux secondes : son minimum l'emporte,
        // arrondi à la trame au-dessus.
        assertEquals(400_000, pcm(44_100, 4, minBytes = 399_998))
        for (frame in intArrayOf(1, 2, 4, 6, 8, 12)) {
            for (rate in intArrayOf(8_000, 11_025, 22_050, 44_100, 48_000, 88_200, 96_000, 192_000)) {
                val bytes = pcm(rate, frame, minBytes = 12_345)
                assertEquals("trames entières ($rate Hz, $frame o)", 0, bytes % frame)
                assertTrue(bytes >= 12_345)
                // Deux secondes, à une trame près
                assertEquals(2.0 * rate * frame, bytes.toDouble(), frame.toDouble())
            }
        }
    }

    @Test
    fun `valeurs degenerees - pas de taille negative ni de debordement`() {
        assertEquals(1_024, DeckBufferSize.pcmBytes(2_000L, 1_024, 4, 0))
        assertEquals(1_024, DeckBufferSize.pcmBytes(0L, 1_024, 4, 44_100))
        assertEquals(1_024, DeckBufferSize.pcmBytes(-5L, 1_024, 0, 44_100))
        val huge = DeckBufferSize.pcmBytes(Long.MAX_VALUE / 1_000_000, 0, 4, 192_000)
        assertTrue(huge > 0)
        assertEquals(0, huge % 4)
    }

    @Test
    fun `flux compresse remis tel quel - la regle de media3 s applique`() {
        // Pas de PCM à dimensionner : au moins le minimum demandé.
        val bytes = twoSeconds.getBufferSizeInBytes(
            8_192, C.ENCODING_AC3, DefaultAudioSink.OUTPUT_MODE_PASSTHROUGH,
            1, 48_000, 640_000, 1.0
        )
        assertTrue(bytes >= 8_192)
    }
}
