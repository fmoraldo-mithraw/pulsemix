package com.pulsemix.app.player.bench

import android.media.AudioTrack
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.RealObject
import org.robolectric.shadows.ShadowAudioTrack
import org.robolectric.util.ReflectionHelpers
import java.nio.ByteBuffer
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * Sortie audio simulée, EN TEMPS RÉEL et FIDÈLE À ANDROID, pour le banc
 * d'essai des transitions.
 *
 * L'AudioTrack de Robolectric avale tout ce qu'on lui écrit et déclare
 * l'avoir déjà joué. Une première version de cette classe y ajoutait le
 * temps réel, mais démarrait à la première trame écrite : elle a laissé
 * passer une panne que tout téléphone montrait (plus aucun fondu). Ce
 * qu'elle ne modélisait pas, et qui compte :
 *
 *  1. **La capacité est celle que le lecteur a DEMANDÉE** à la création de
 *     la piste — pas une valeur supposée. (media3 multiplie par 8 la taille
 *     demandée dès que la vitesse passe par la piste : c'est ici qu'on le
 *     voit.)
 *
 *  2. **Le seuil de démarrage** : une piste en flux ne sort AUCUN son, et
 *     sa tête de lecture ne bouge pas, tant que son tampon n'a pas été
 *     rempli jusqu'à sa capacité (AudioFlinger : « make sure it fills up
 *     all its buffers before playing » ; `getStartThresholdInFrames()` vaut
 *     la capacité par défaut). Vrai à chaque (re)lancement ; seul stop()
 *     — la fin du flux — fait jouer un tampon incomplet.
 *
 *  3. **Le débit du décodeur** : le lecteur n'écrit que ce qu'il a décodé,
 *     quelques trames par tour de sa boucle de travail — toutes les 10 ms
 *     en lecture, mais une fois par SECONDE quand il est prêt et à l'arrêt
 *     (platine pré-armée). Modélisé par un quota d'écriture ([Profile]).
 *
 *  4. **La latence de sortie** : entre l'instant où la piste est prête et
 *     celui où sa tête avance.
 *
 * Le reste est inchangé : une écriture non bloquante n'accepte que ce qui
 * tient ; la tête avance à la cadence d'échantillonnage, jamais au-delà de
 * ce qui a été écrit (sous-alimentation) ; le volume reçu est mémorisé, le
 * banc vérifie que deux pistes s'entendent ENSEMBLE pendant un fondu.
 *
 * Horloge : [System.nanoTime], celle dont media3 se sert pour extrapoler
 * la position entre deux lectures de la tête (AudioTrackPositionTracker).
 */
@Implements(AudioTrack::class)
class RealTimeAudioTrack : ShadowAudioTrack() {

    /**
     * Ce que le téléphone simulé sait faire.
     * @param batchMs son décodé (ms) que le lecteur peut écrire par tour de
     *   sa boucle de travail : 100 ms ≈ 4 trames MP3, soit ×10 le temps
     *   réel en lecture (un tour toutes les 10 ms) et 0,1 s de son par
     *   seconde à l'arrêt (un tour par seconde).
     * @param startDelayMs latence entre « piste prête » et « elle sort du son ».
     */
    class Profile(val name: String, val batchMs: Long, val startDelayMs: Long) {
        override fun toString() = name
    }

    @RealObject
    private lateinit var track: AudioTrack

    private var written = 0L
    private var playedAtAnchor = 0L
    private var anchorNs = System.nanoTime()

    /** play() a été appelé (état de la piste). */
    private var playing = false

    /** Le mélangeur consomme la piste : seuil de démarrage atteint. */
    private var started = false

    /** stop() : le reste du tampon est joué, seuil ou pas. */
    private var draining = false

    private var tokens = 0L
    private var tokensAtNs = System.nanoTime()

    /** Dernier volume posé sur la piste (0..1). */
    @Volatile
    var volume = 1f
        private set

    @Volatile
    var released = false
        private set

    val serial = counter.incrementAndGet()

    /**
     * Capacité demandée par le lecteur, en millisecondes de son (0 tant que
     * la piste est en cours de construction sur le fil de lecture).
     */
    val capacityMs: Long get() = requestedFrames() * 1000L / rate()

    /** Temps passé lancée mais muette, à remplir son tampon (ms) ; -1 si jamais partie. */
    @Volatile
    var lastStartLagMs = -1L
        private set

    private var playCalledNs = 0L

    init {
        live.add(this)
        created.incrementAndGet()
    }

    @get:Synchronized
    val isPlaying: Boolean get() = playing

    /** Vrai si la piste sort du son audible à cet instant. */
    val audible: Boolean
        @Synchronized get() = volume > 0f && advancing(System.nanoTime()) && playedNow() < written

    private fun rate(): Int = track.sampleRate.coerceAtLeast(1)

    private fun frameSize(): Int = track.format.frameSizeInBytes.coerceAtLeast(1)

    /** Taille du tampon que le lecteur a demandée au constructeur d'AudioTrack. */
    private fun requestedFrames(): Long =
        ReflectionHelpers.getField<Int>(track, "mNativeBufferSizeInFrames").toLong()

    private fun capacityFrames(): Long =
        requestedFrames().also { check(it > 0L) { "taille de tampon de la piste illisible" } }

    /** La tête de lecture avance-t-elle à l'instant [now] ? */
    private fun advancing(now: Long): Boolean =
        started && (playing || draining) && now >= anchorNs

    private fun playedNow(): Long {
        val now = System.nanoTime()
        if (!advancing(now)) return playedAtAnchor
        val ideal = playedAtAnchor + (now - anchorNs) * rate() / 1_000_000_000L
        if (ideal >= written) {
            // Sous-alimentation : la tête s'arrête sur la dernière trame
            playedAtAnchor = written
            anchorNs = now
            return written
        }
        return ideal
    }

    /**
     * Le mélangeur prend la piste dès qu'elle est lancée ET remplie jusqu'à
     * son seuil (sa capacité) — ou en fin de flux (stop) s'il lui reste du son.
     */
    private fun maybeStart() {
        if (started) return
        val level = written - playedAtAnchor
        val ready = (playing && level >= capacityFrames()) || (draining && level > 0L)
        if (!ready) return
        started = true
        val now = System.nanoTime()
        anchorNs = now + profile.startDelayMs * 1_000_000L
        if (playCalledNs != 0L) lastStartLagMs = (now - playCalledNs) / 1_000_000L
        starts.incrementAndGet()
    }

    /** Trames que le « décodeur » a eu le temps de produire. */
    private fun refillTokens() {
        val now = System.nanoTime()
        val batch = profile.batchMs * rate() / 1000L
        // Un tour de boucle (10 ms) redonne un lot entier, jamais plus d'un.
        val gained = (now - tokensAtNs) * batch / 10_000_000L
        tokens = minOf(batch, tokens + gained)
        tokensAtNs = now
    }

    @Implementation
    @Synchronized
    override fun write(audioData: ByteBuffer, sizeInBytes: Int, writeMode: Int): Int {
        val fs = frameSize()
        refillTokens()
        val free = (capacityFrames() - (written - playedNow())).coerceAtLeast(0L)
        val frames = minOf((sizeInBytes / fs).toLong(), free, tokens).toInt()
        val bytes = frames * fs
        audioData.position(audioData.position() + bytes)
        written += frames
        tokens -= frames
        maybeStart()
        return bytes
    }

    @Implementation
    @Synchronized
    override fun getPlaybackHeadPosition(): Int = playedNow().toInt()

    @Implementation
    @Synchronized
    override fun flush() {
        written = 0L
        playedAtAnchor = 0L
        anchorNs = System.nanoTime()
        started = false
        draining = false
    }

    @Implementation
    @Synchronized
    protected fun native_start() {
        playedAtAnchor = playedNow()
        playing = true
        draining = false
        // Chaque (re)lancement repasse par le seuil de démarrage.
        started = false
        playCalledNs = System.nanoTime()
        maybeStart()
    }

    @Implementation
    @Synchronized
    protected fun native_pause() {
        playedAtAnchor = playedNow()
        playing = false
        started = false
    }

    @Implementation
    @Synchronized
    protected fun native_stop() {
        playedAtAnchor = playedNow()
        // Fin du flux : ce qui reste est joué, puis la piste s'arrête.
        draining = playing
        playing = false
        if (draining && !started) maybeStart()
    }

    @Implementation
    protected fun native_setVolume(left: Float, right: Float) {
        volume = left
    }

    /** Pas d'horodatage matériel : media3 se rabat sur la tête de lecture. */
    @Implementation
    protected fun native_get_timestamp(longArray: LongArray): Int =
        AudioTrack.ERROR_INVALID_OPERATION

    @Implementation
    protected fun native_release() {
        released = true
        live.remove(this)
    }

    companion object {
        /**
         * Téléphone ordinaire, haut-parleur. Un décodeur audio d'Android
         * garde quatre tampons en vol : quatre trames MP3 ou AAC par tour
         * de boucle, soit une centaine de millisecondes de son.
         */
        val PHONE = Profile("téléphone", batchMs = 100L, startDelayMs = 60L)

        /** Décodeur deux fois plus lent, sortie Bluetooth : le cas défavorable. */
        val SLOW_BLUETOOTH = Profile("téléphone lent, Bluetooth", batchMs = 50L, startDelayMs = 300L)

        /**
         * Sortie qui met une seconde et demie à sonner (au-delà de tout ce
         * qui a été mesuré) : le moteur doit ATTENDRE l'entrant, pas
         * renoncer au fondu.
         */
        val VERY_LATE_OUTPUT = Profile("sortie très lente", batchMs = 50L, startDelayMs = 1_500L)

        @Volatile
        var profile: Profile = PHONE

        private val counter = AtomicInteger()

        /** Pistes créées / démarrages effectifs depuis [reset]. */
        val created = AtomicInteger()
        val starts = AtomicInteger()

        /** Les pistes de sortie vivantes (une par platine qui a du son). */
        val live = CopyOnWriteArrayList<RealTimeAudioTrack>()

        fun reset(p: Profile = PHONE) {
            profile = p
            live.clear()
            created.set(0)
            starts.set(0)
        }
    }
}
