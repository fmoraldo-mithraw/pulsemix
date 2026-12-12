package com.pulsemix.app.player.bench

import android.content.Context
import com.pulsemix.app.player.PlaybackService
import com.pulsemix.app.player.PlayerCore
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Les transitions, jouées pour de vrai : le VRAI PlayerCore et ses deux
 * platines ExoPlayer, sur une sortie audio simulée en temps réel qui se
 * comporte comme celle d'un téléphone (voir [RealTimeAudioTrack] : tampon
 * réellement demandé, seuil de démarrage, débit du décodeur, latence).
 *
 * Ce que DeckEngineTest ne peut pas voir — ExoPlayer derrière les platines,
 * les déclencheurs, l'hôte, et surtout le TEMPS qu'une platine met à sortir
 * du son — se vérifie ici : un fondu doit AVOIR LIEU, et s'entendre.
 */
@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [33],
    application = android.app.Application::class,
    shadows = [RealTimeAudioTrack::class]
)
class TransitionBenchTest {

    private lateinit var ctx: Context
    private lateinit var bench: Bench

    @Before
    fun setUp() {
        ctx = RuntimeEnvironment.getApplication()
        RealTimeAudioTrack.reset()
        bench = Bench(ctx)
    }

    @After
    fun tearDown() {
        // Le journal des transitions du scénario : ce qu'on lirait sur le
        // téléphone (dont le temps que l'entrant a mis à sortir du son).
        println(bench.journal().joinToString("\n") { "  | " + it.substringAfter("] ") })
        PlayerCore.releaseAll()
        bench.runFor(100)
    }

    /** Échec lisible : le journal des transitions et les relevés du banc. */
    private fun verify(cond: Boolean, message: () -> String) {
        if (!cond) throw AssertionError(message() + bench.report())
    }

    private fun title() = PlayerCore.currentTrack.value?.title

    /**
     * Fin de morceau : la lecture est posée à dix secondes de la fin, le
     * fondu (3 s) doit partir vers cinq secondes de la fin et recouvrir les
     * deux morceaux.
     */
    private fun endOfTrackFades(expected: String) {
        bench.jumpToRemaining(10_000)
        val overlapMs = bench.overlapDuring(11_500)
        verify(title() == expected) { "morceau en cours : ${title()}, attendu $expected" }
        verify(overlapMs >= 2_000) { "les deux morceaux ne se sont pas recouverts : $overlapMs ms" }
    }

    @Test
    fun `fin de morceau - le suivant arrive en fondu, les deux s entendent ensemble`() {
        val tracks = bench.start(3)
        PlayerCore.playNormal(tracks, 0)
        endOfTrackFades("Piste 2")
    }

    @Test
    fun `deux fins de morceau de suite - les platines echangent deux fois`() {
        val tracks = bench.start(3)
        PlayerCore.playNormal(tracks, 0)
        endOfTrackFades("Piste 2")
        endOfTrackFades("Piste 3")
    }

    @Test
    fun `suivant - le morceau demande arrive en fondu`() {
        val tracks = bench.start(3)
        PlayerCore.playNormal(tracks, 0)
        bench.runFor(3_000)
        PlayerCore.next()
        val overlapMs = bench.overlapDuring(4_500)
        verify(title() == "Piste 2") { "morceau en cours : ${title()}" }
        verify(overlapMs >= 1_500) { "pas de fondu sur « suivant » : $overlapMs ms" }
    }

    @Test
    fun `precedent - le debut du morceau revient en fondu`() {
        val tracks = bench.start(3)
        PlayerCore.playNormal(tracks, 0)
        bench.runFor(5_500)
        PlayerCore.previous()
        val overlapMs = bench.overlapDuring(4_500)
        verify(title() == "Piste 1") { "morceau en cours : ${title()}" }
        verify(overlapMs >= 1_500) { "pas de fondu sur « précédent » : $overlapMs ms" }
    }

    @Test
    fun `deplacement dans le morceau - les deux passages se croisent`() {
        val tracks = bench.start(2)
        PlayerCore.playNormal(tracks, 0)
        bench.runFor(3_000)
        PlayerCore.seekToFractionSmooth(0.5f)
        val overlapMs = bench.overlapDuring(3_500)
        verify(title() == "Piste 1") { "morceau en cours : ${title()}" }
        verify(overlapMs >= 800) { "pas de fondu au déplacement : $overlapMs ms" }
    }

    @Test
    fun `avec le service media - la session suit la platine active et le fondu a lieu`() {
        val tracks = bench.start(3)
        PlayerCore.playNormal(tracks, 0)
        val service = Robolectric.buildService(PlaybackService::class.java).create().get()
        try {
            endOfTrackFades("Piste 2")
        } finally {
            service.onDestroy()
        }
    }

    @Test
    fun `pause puis reprise - la fin du morceau fond quand meme`() {
        val tracks = bench.start(3)
        PlayerCore.playNormal(tracks, 0)
        bench.runFor(2_000)
        PlayerCore.togglePlayPause()
        bench.runFor(1_000)
        assertEquals(false, PlayerCore.isPlaying.value)
        PlayerCore.togglePlayPause()
        bench.runFor(1_000)
        endOfTrackFades("Piste 2")
    }

    @Test
    fun `lecture aleatoire - la fin du morceau fond vers le suivant de l ordre aleatoire`() {
        val tracks = bench.start(4)
        PlayerCore.setShuffle(true)
        // Répétition de la liste : il y a toujours un suivant, même quand le
        // tirage place le premier morceau en fin d'ordre aléatoire (une fois
        // sur quatre — la lecture s'arrêterait là, sans rien à enchaîner).
        PlayerCore.cycleRepeat()
        PlayerCore.playNormal(tracks, 0)
        bench.jumpToRemaining(10_000)
        val overlapMs = bench.overlapDuring(11_500)
        verify(overlapMs >= 2_000) { "pas de fondu en aléatoire : $overlapMs ms" }
        verify(title() != "Piste 1") { "le morceau n'a pas changé" }
    }

    @Test
    fun `repetition du morceau - sa fin fond dans son propre debut`() {
        val tracks = bench.start(2)
        PlayerCore.cycleRepeat()
        PlayerCore.cycleRepeat()
        PlayerCore.playNormal(tracks, 0)
        endOfTrackFades("Piste 1")
    }

    @Test
    fun `fondu de dix secondes - reglage par defaut`() {
        val tracks = bench.start(2, crossfadeSeconds = 10)
        PlayerCore.playNormal(tracks, 0)
        // Fenêtre du fondu : douze secondes avant la fin.
        bench.jumpToRemaining(17_000)
        val overlapMs = bench.overlapDuring(18_500)
        verify(title() == "Piste 2") { "morceau en cours : ${title()}" }
        verify(overlapMs >= 8_000) { "fondu de 10 s trop court : $overlapMs ms" }
    }

    // ------------------------------------------- ce qui a manqué une fois

    /**
     * Le tampon de sortie des platines fait bien deux secondes. media3 le
     * multiplie par 8 dès que la vitesse passe par la piste système : seize
     * secondes à remplir avant le premier son, à chaque lancement — la
     * platine de réserve n'arrivait plus à temps et aucun fondu n'avait lieu.
     */
    @Test
    fun `le tampon de sortie d une platine fait deux secondes, pas seize`() {
        val tracks = bench.start(2)
        PlayerCore.playNormal(tracks, 0)
        verify(bench.runUntil(5_000) { RealTimeAudioTrack.live.isNotEmpty() }) { "aucune piste de sortie" }
        val capacity = RealTimeAudioTrack.live.first().capacityMs
        verify(capacity in 1_900..2_100) { "tampon de sortie : $capacity ms" }
    }

    @Test
    fun `un morceau lance sort du son en moins d une seconde`() {
        val tracks = bench.start(2)
        val t0 = bench.now
        PlayerCore.playNormal(tracks, 0)
        verify(bench.runUntil(5_000) { bench.audibleCount >= 1 }) { "aucun son" }
        val lag = bench.now - t0
        // Deux dixièmes de seconde de remplissage sur un téléphone ordinaire
        // (le reste : ouverture du fichier, démarrage à froid de la JVM) ;
        // avec un tampon de seize secondes, il en fallait près de deux.
        verify(lag < 1_000) { "premier son après $lag ms" }
    }

    // ----------------------------------- téléphone lent, sortie Bluetooth

    @Test
    fun `telephone lent en Bluetooth - la fin de morceau fond quand meme`() {
        RealTimeAudioTrack.reset(RealTimeAudioTrack.SLOW_BLUETOOTH)
        val tracks = bench.start(3)
        PlayerCore.playNormal(tracks, 0)
        endOfTrackFades("Piste 2")
    }

    /**
     * L'autre moitié de la panne : même avec un entrant qui met deux
     * secondes à sortir du son, le moteur attend et le fondu a lieu (il
     * abandonnait au bout d'une seconde et demie).
     */
    @Test
    fun `sortie tres lente - le moteur attend l entrant, le fondu a lieu`() {
        RealTimeAudioTrack.reset(RealTimeAudioTrack.VERY_LATE_OUTPUT)
        val tracks = bench.start(3)
        PlayerCore.playNormal(tracks, 0)
        bench.jumpToRemaining(10_000)
        val overlapMs = bench.overlapDuring(13_500)
        verify(title() == "Piste 2") { "morceau en cours : ${title()}" }
        // Parti deux secondes plus tard, le fondu est borné par la fin du
        // sortant : plus court que les 3 s du réglage, mais il existe.
        verify(overlapMs >= 1_500) { "pas de fondu : $overlapMs ms" }
    }

    @Test
    fun `telephone lent en Bluetooth - suivant arrive en fondu`() {
        RealTimeAudioTrack.reset(RealTimeAudioTrack.SLOW_BLUETOOTH)
        val tracks = bench.start(3)
        PlayerCore.playNormal(tracks, 0)
        bench.runFor(3_000)
        PlayerCore.next()
        val overlapMs = bench.overlapDuring(5_000)
        verify(title() == "Piste 2") { "morceau en cours : ${title()}" }
        verify(overlapMs >= 1_500) { "pas de fondu sur « suivant » : $overlapMs ms" }
    }

    @Test
    fun `telephone lent en Bluetooth - le deplacement se fait en fondu`() {
        RealTimeAudioTrack.reset(RealTimeAudioTrack.SLOW_BLUETOOTH)
        val tracks = bench.start(2)
        PlayerCore.playNormal(tracks, 0)
        bench.runFor(3_000)
        PlayerCore.seekToFractionSmooth(0.5f)
        val overlapMs = bench.overlapDuring(4_000)
        verify(title() == "Piste 1") { "morceau en cours : ${title()}" }
        verify(overlapMs >= 800) { "pas de fondu au déplacement : $overlapMs ms" }
    }
}
