package com.pulsemix.app.player

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.PlayerMessage
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import com.pulsemix.app.R
import com.pulsemix.app.data.PlaybackState
import com.pulsemix.app.data.PlaybackStateStore
import com.pulsemix.app.data.Track
import com.pulsemix.app.data.TrackStore
import com.pulsemix.app.mix.MixEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

enum class PlayerMode { NORMAL, DOUCE, MIX, DJ }

/**
 * Contrôleur central de la lecture.
 *
 * - NORMAL / DOUCE / MIX : ExoPlayer (playlist), contrôle Bluetooth via la
 *   MediaSession du service.
 * - DJ : moteur [DjMixer] (AudioTrack). ExoPlayer boucle alors sur une piste
 *   silencieuse à volume nul : il conserve le focus audio et maintient la
 *   session active, si bien que play/pause/next/prev Bluetooth continuent de
 *   fonctionner et sont routés vers le moteur DJ.
 *
 * « Suivant » et « précédent » naviguent de MORCEAU en morceau, quel que
 * soit le mode.
 */
object PlayerCore {

    /**
     * Le lecteur de la platine ACTIVE : celui qui porte la file, la session
     * média et le focus audio. Hors DJ, il CHANGE à chaque fondu croisé —
     * les deux platines échangent leurs rôles (voir [DeckEngine]) : ne
     * jamais en garder une référence, toujours relire `PlayerCore.exo`.
     */
    val exo: ExoPlayer get() = decks[engine.active].player
    private lateinit var decks: List<ExoDeck>
    private lateinit var engine: DeckEngine
    private lateinit var mixer: DjMixer
    private lateinit var appContext: Context
    private var initialized = false
    private val handler = Handler(Looper.getMainLooper())

    /** Option opt-in : sauter les intros parlées (sketchs) au lancement. */
    val skipIntros = MutableStateFlow(false)

    /** Normalisation du volume entre morceaux (activée par défaut). */
    val normalizeVolume = MutableStateFlow(true)

    /**
     * Fondu croisé entre morceaux en lecture classique et en mix : les
     * deux morceaux se chevauchent réellement, plus de blanc. Le mode DJ a
     * son propre moteur de transitions et n'est pas concerné.
     */
    val crossfade = MutableStateFlow(true)

    /** Morceau dont le fondu de sortie a déjà été lancé (une seule fois). */
    private var crossfadedFrom: String? = null

    fun setCrossfade(enabled: Boolean) {
        crossfade.value = enabled
        if (initialized) {
            // Plus de fondu de fin : la platine pré-armée n'a plus d'objet
            if (!enabled) engine.disarm()
            // Les égaliseurs restent en service tant que le fondu est
            // activé (voir applyDecksEq) : leur état suit le réglage.
            applyDecksEq()
        }
        // Les déclencheurs de timeline suivent le réglage : posés pour le
        // morceau en cours à l'activation, retirés à la désactivation.
        if (enabled) scheduleCrossfadeMessages() else cancelCrossfadeMessages()
        appContext.getSharedPreferences("settings", Context.MODE_PRIVATE)
            .edit().putBoolean("crossfade", enabled).apply()
    }

    /** Durée du fondu croisé, en secondes (3 à 15). */
    val crossfadeSeconds = MutableStateFlow(10)

    fun setCrossfadeSeconds(seconds: Int) {
        val s = seconds.coerceIn(3, 15)
        // Le curseur rappelle à chaque image : sans ce garde-fou, on
        // écrivait dans les préférences soixante fois par seconde.
        if (s == crossfadeSeconds.value) return
        crossfadeSeconds.value = s
        // La fenêtre du fondu vient de changer : les déclencheurs de
        // timeline du morceau en cours doivent suivre.
        scheduleCrossfadeMessages()
        appContext.getSharedPreferences("settings", Context.MODE_PRIVATE)
            .edit().putInt("crossfadeSeconds", s).apply()
    }

    /**
     * Transitions « pro » du mode DJ (sélection fadeSpecPro du moteur) :
     * loop roll, reverb wash, brake, spinback ou normale à durée doublée.
     * Persisté, et
     * applicable À CHAUD : la prochaine transition programmée le lit,
     * pas besoin de redémarrer le set.
     */
    val proTransitions = MutableStateFlow(false)

    fun setProTransitions(on: Boolean) {
        proTransitions.value = on
        mixer.setProMode(on)
        // Les durées de plan comptent l'allongement des passages (~26 s)
        // seulement en mode pro
        com.pulsemix.app.mix.MixEngine.djPassageExtraMs =
            if (on) com.pulsemix.app.mix.MixEngine.DJ_LONG_BLEND_MS else 0L
        appContext.getSharedPreferences("settings", Context.MODE_PRIVATE)
            .edit().putBoolean("proTransitions", on).apply()
    }

    /** Égaliseur simple : graves / médiums / aigus en dB (-6..+6). */
    val eqBands = MutableStateFlow(Triple(0f, 0f, 0f))

    /** Minuterie de sommeil : ms restantes, null si inactive. */
    val sleepRemainingMs = MutableStateFlow<Long?>(null)

    /** File en cours (édition type playlist). */
    val queue = MutableStateFlow<List<Track>>(emptyList())

    /**
     * Ordre de LECTURE de la file en aléatoire : les rangs de [queue] dans
     * l'ordre où ils seront joués. Vide hors aléatoire (l'ordre de la file
     * est alors celui de lecture). L'écran de la file s'en sert pour
     * montrer ce qui va vraiment jouer, pas l'ordre d'origine.
     */
    val playOrder = MutableStateFlow<List<Int>>(emptyList())

    /** Enregistrement du set DJ en cours. */
    val djRecording = MutableStateFlow(false)

    /**
     * Mémoire de set DJ : message « set sauvegardé » (playlist + tracklist)
     * à afficher après la fin d'un set, null sinon.
     */
    val lastSetSavedMessage = MutableStateFlow<String?>(null)

    /** Un morceau joué pendant le set DJ en cours (horodatage relatif). */
    private class SetEntry(
        val uri: String,
        val title: String,
        val artist: String,
        val tOffsetMs: Long
    )

    /** Journal du set DJ en cours (vidé par [flushDjSetLog]). */
    private val djSetLog = ArrayList<SetEntry>()
    private var djSetStartMs = 0L
    private var djSetRehearsal = false

    /**
     * Boosts progressifs (boutons) : basses et vitesse, par crans -3..+3.
     * Tap = +1 cran (retour à 0 après le max) ; appui long + glisser =
     * réglage fin, y compris en négatif (ralentir, couper les basses).
     * Un cran vitesse = ±8 %, un cran basses = ±5 dB.
     */
    val bassLevel = MutableStateFlow(0)
    val speedLevel = MutableStateFlow(0)
    private var bassBoostExtraDb = 0f
    private var exoSpeed = 1f

    fun toggleBassBoost() {
        bassLevel.value = if (bassLevel.value == 0) 2 else 0
        ensureTicker()
    }

    fun toggleSpeedBoost() {
        speedLevel.value = if (speedLevel.value == 0) 2 else 0
        ensureTicker()
    }

    fun setBassLevel(level: Int) {
        bassLevel.value = level.coerceIn(-3, 3)
        ensureTicker()
    }

    fun setSpeedLevel(level: Int) {
        speedLevel.value = level.coerceIn(-3, 3)
        ensureTicker()
    }

    /**
     * Effets live du panneau « Effets ». Aigus et filtre s'appliquent dans
     * tous les modes (via l'égaliseur système) ; écho, auto-pan, gate et
     * boucle live sont rendus par le moteur DJ uniquement.
     */
    val trebleLevel = MutableStateFlow(0)   // aigus : ±2,5 dB par cran
    val filterLevel = MutableStateFlow(0)   // >0 passe-haut, <0 passe-bas
    val echoLevel = MutableStateFlow(0)     // écho calé tempo (DJ), 0..3
    val panLevel = MutableStateFlow(0)      // auto-pan (DJ), ±3 = vitesse/sens
    val gateLevel = MutableStateFlow(0)     // gate rythmique (DJ), 0..3
    val liveLoop = MutableStateFlow(false)  // boucle live (DJ, maintenu)
    val liveLoopBeats = MutableStateFlow(4) // taille : 4 temps, ou 8 (un tap)
    private var trebleExtraDb = 0f

    /** Tap sur le bouton boucle : bascule la taille 4 ↔ 8 temps. */
    fun toggleLiveLoopSize() {
        liveLoopBeats.value = if (liveLoopBeats.value == 4) 8 else 4
    }

    fun setTrebleLevel(level: Int) {
        trebleLevel.value = level.coerceIn(-3, 3)
        ensureTicker()
    }

    fun setFilterLevel(level: Int) {
        filterLevel.value = level.coerceIn(-3, 3)
        applyDecksEq()
    }

    fun setEchoLevel(level: Int) {
        echoLevel.value = level.coerceIn(0, 3)
    }

    fun setPanLevel(level: Int) {
        panLevel.value = level.coerceIn(-3, 3)
    }

    fun setGateLevel(level: Int) {
        gateLevel.value = level.coerceIn(0, 3)
    }

    fun setLiveLoop(active: Boolean) {
        liveLoop.value = active
    }

    /**
     * Mode « performance » (contrôles DJ manuels, feuille dédiée) : état
     * miroir pour l'UI. Le moteur reste en pilotage automatique par
     * défaut, ces commandes sont une surcouche — no-op hors mode DJ.
     * [djTransition] suit les transitions du moteur (deux decks en vol) :
     * le crossfader manuel n'a d'effet complet que pendant une transition.
     */
    val djTransition = MutableStateFlow(false)
    val manualFadeOn = MutableStateFlow(false) // fader saisi (« Auto » = rendre la main)
    val bassKillA = MutableStateFlow(false)
    val bassKillB = MutableStateFlow(false)
    val exitLoopBeats = MutableStateFlow(0)    // 0 = off ; 4 ou 8 temps

    /** Crossfader manuel A↔B (null = « Auto », reprise en douceur). */
    fun setManualFade(pos: Float?) {
        if (mode.value != PlayerMode.DJ || !mixer.isRunning) return
        manualFadeOn.value = pos != null
        mixer.setManualFade(pos)
    }

    /** Kill des basses d'un deck (A = actif/sortant, B = entrant). */
    fun setBassKill(deckA: Boolean, on: Boolean) {
        if (mode.value != PlayerMode.DJ || djEngineStoppedAndSay()) return
        if (deckA) bassKillA.value = on else bassKillB.value = on
        mixer.setBassKill(deckA, on)
    }

    /** Boucle de sortie manuelle du deck actif (0 = off, 4 ou 8 temps). */
    fun setExitLoop(beats: Int) {
        if (mode.value != PlayerMode.DJ || djEngineStoppedAndSay()) return
        val b = if (beats == 4 || beats == 8) beats else 0
        exitLoopBeats.value = b
        mixer.setManualLoop(b)
    }

    /** Nudge tempo ± : petite retouche momentanée pour recaler à l'oreille. */
    fun nudgeTempo(delta: Float) {
        if (mode.value != PlayerMode.DJ || djEngineStoppedAndSay()) return
        mixer.nudgeTempo(delta)
    }

    /** « Mixer maintenant » : transition immédiate vers le morceau
     *  suivant — le même chemin que le bouton « suivant » en mode DJ. */
    fun mixNow() {
        if (mode.value != PlayerMode.DJ || djEngineStoppedAndSay()) return
        crossfadedFrom = null
        dropTransition()
        mixer.nextTrack()
    }

    /** Remise à zéro du mode performance (nouveau set, arrêt du moteur) :
     *  le moteur fait la sienne de son côté (start/stop), ici on remet le
     *  miroir UI d'équerre pour que la feuille ne mente pas. */
    private fun resetPerformance() {
        djTransition.value = false
        manualFadeOn.value = false
        bassKillA.value = false
        bassKillB.value = false
        exitLoopBeats.value = 0
    }

    /** Remet tous les effets live à zéro. */
    fun resetEffects() {
        bassLevel.value = 0
        speedLevel.value = 0
        trebleLevel.value = 0
        echoLevel.value = 0
        panLevel.value = 0
        gateLevel.value = 0
        liveLoop.value = false
        setFilterLevel(0)
    }

    val mode = MutableStateFlow(PlayerMode.NORMAL)
    val currentTrack = MutableStateFlow<Track?>(null)

    /** Message d'échec de lancement (plan vide...) affiché par le lecteur. */
    val launchMessage = MutableStateFlow<String?>(null)

    /** Morceau qui suivra (file ou plan DJ) — pour la vue waveform. */
    val nextTrack = MutableStateFlow<Track?>(null)

    /**
     * Rang du morceau en cours dans la file affichée, -1 si inconnu. Le
     * chercher par URI se trompe quand la même chanson y figure deux fois.
     */
    val currentIndex = MutableStateFlow(-1)
    val isPlaying = MutableStateFlow(false)
    val progress = MutableStateFlow(0f)

    // Position réelle du passage DJ (notification) : dernière mesure du
    // moteur + temps écoulé depuis, pour une barre qui avance sans à-coups
    @Volatile private var djPosMs = 0L
    @Volatile private var djDurMs = 0L
    @Volatile private var djPosAt = 0L

    /** Durée d'écoute du passage DJ en cours (ms), 0 si inconnue. */
    fun djDurationMs(): Long = djDurMs

    /** Position d'écoute du passage DJ en cours (ms), extrapolée. */
    fun djPositionMs(): Long {
        val d = djDurMs
        if (d <= 0L) return 0L
        val extra = if (isPlaying.value)
            android.os.SystemClock.elapsedRealtime() - djPosAt else 0L
        // Extrapolation bornée : jamais plus d'un relevé d'avance
        return (djPosMs + extra.coerceIn(0L, 1_500L)).coerceIn(0L, d)
    }
    val shuffle = MutableStateFlow(false)
    val planName = MutableStateFlow<String?>(null)
    val phaseNames = MutableStateFlow<List<String>>(emptyList())
    val currentPhase = MutableStateFlow(-1)

    private var plan: MixEngine.MixPlan? = null
    private var phaseStartIndices: List<Int> = emptyList()
    private var queueTracks: List<Track> = emptyList()
        set(value) {
            field = value
            queue.value = value
            notifyWidgets()
        }
    private var sleepDeadline = 0L
    private var eqDj: android.media.audiofx.Equalizer? = null
    private var lastRecordedUri: String? = null
    private var prevDjUri: String? = null

    // Persistance de l'état de lecture (reprise après fermeture/veille/plantage)
    private lateinit var stateStore: PlaybackStateStore
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * Un SEUL fil pour écrire l'état : deux sauvegardes simultanées (tick
     * de position + travaux ménagers différés) écrivaient le même fichier
     * temporaire — état de reprise corrompu ou instantané ancien qui
     * écrase le récent.
     */
    private val stateWriter = java.util.concurrent.Executors
        .newSingleThreadExecutor { r -> Thread(r, "state-writer") }
        .asCoroutineDispatcher()
    private var lastSaveMs = 0L
    private var lastWidgetTickMs = 0L

    /** Clés de préférences de l'ancien moteur de fondu (nettoyées à l'init). */
    private val OBSOLETE_PREFS = listOf(
        "tailStartupLag", "tailStartupLagWarm", "tailStartupLagBt",
        "tailStartupLagWarmBt", "tailReadBiasBt", "tailReadBiasOther"
    )

    /**
     * Écouteur du lecteur — toujours celui de la platine ACTIVE : il la
     * suit à chaque échange des rôles (voir engineHost.onSwapped).
     */
    private val mainListener = object : Player.Listener {
        override fun onPlaybackSuppressionReasonChanged(reason: Int) {
            // Appel, assistant, guidage : la platine active se tait (focus
            // audio), mais une platine sortante — sans focus à elle —
            // continuerait par-dessus l'appel. Tout ce qui est en vol
            // s'efface.
            if (reason != Player.PLAYBACK_SUPPRESSION_REASON_NONE) {
                dropTransition(gentle = true)
            }
        }

        override fun onIsPlayingChanged(playing: Boolean) {
            isPlaying.value = playing
            // La boucle d'entretien s'endort à l'arrêt : tout retour de
            // la lecture doit la réveiller.
            if (playing) ensureTicker()
            // La pause a annulé les déclencheurs de timeline
            // (dropTransition) : toute reprise doit les réarmer pour le
            // morceau en cours.
            if (playing && mode.value != PlayerMode.DJ) {
                scheduleCrossfadeMessages()
            }
            // Un fondu ne se poursuit pas sous une pause — mais SEULEMENT
            // si la lecture est vraiment arrêtée. Une mise en tampon fait
            // retomber `playing` à faux alors que l'intention de jouer
            // demeure : couper là tuerait un fondu en plein vol.
            if (!playing && !exo.playWhenReady) dropTransition()
            if (mode.value == PlayerMode.DJ) mixer.setPaused(!playing)
            scheduleHousekeeping()
        }

        override fun onMediaItemTransition(item: MediaItem?, reason: Int) {
            // DJ : la piste silencieuse boucle toutes les 0,5 s
            // (REPEAT) — rien à faire ; sans ce filtre, chaque tour
            // écrivait l'état sur le disque et redessinait les widgets,
            // des heures durant.
            if (mode.value == PlayerMode.DJ &&
                reason == Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT
            ) return
            // Nouveau passage d'un morceau (même titre rejoué, morceau
            // en boucle) : une nouvelle lecture à compter
            if (mode.value != PlayerMode.DJ) listenUri = null
            // La platine active a enchaîné TOUTE SEULE (fin de morceau
            // atteinte) alors qu'une transition attendait encore que la
            // réserve soit prête. Son sort dépend de son origine :
            // automatique, l'enchaînement qui vient d'avoir lieu EST son
            // intention — on la jette. De geste, ses cibles sont absolues,
            // arrêtées à l'appui : l'enchaînement ne la périme pas, on
            // l'applique tout de suite — sans quoi un « précédent » pressé
            // juste avant la fin était silencieusement avalé. (Un fondu
            // croisé abouti ne passe jamais ici : la platine active n'y
            // change pas de morceau, c'est l'autre platine qui le devient.)
            // REPEAT : la fin naturelle qui REBOUCLE sur le même morceau
            // est le même événement qu'un enchaînement.
            if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO ||
                reason == Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT
            ) {
                val pending = engine.cancelPending() as? Switch
                if (pending != null && pending.fromGesture) quickSwitch(pending.direct)
            }
            // La platine pré-armée visait la suite de l'ancien morceau :
            // celle du nouveau se ré-armera au prochain passage du tick.
            engine.disarm()
            // La marque « fin déjà fondue » protège UNE lecture du
            // morceau : la transition faite, elle a rempli son office.
            // La garder collait en répétition (liste d'un seul morceau,
            // morceau en boucle) : le même URI revient, et tous les
            // tours suivants enchaînaient à sec.
            crossfadedFrom = null
            if (mode.value != PlayerMode.DJ) updateFromExo()
            // Nouveaux déclencheurs de timeline pour le nouveau morceau
            // (si sa durée n'est pas encore connue, READY / timeline
            // ci-dessous repasseront).
            scheduleCrossfadeMessages()
            scheduleHousekeeping()
        }

        override fun onTimelineChanged(
            timeline: androidx.media3.common.Timeline,
            reason: Int
        ) {
            // La durée du morceau peut n'être connue qu'ici (TIME_UNSET
            // à l'ouverture) : les déclencheurs de timeline en dépendent.
            if (mode.value != PlayerMode.DJ) scheduleCrossfadeMessages()
            // Ajout/retrait en aléatoire : la permutation a changé
            refreshPlayOrder()
        }

        override fun onPositionDiscontinuity(
            oldPosition: Player.PositionInfo,
            newPosition: Player.PositionInfo,
            reason: Int
        ) {
            // Un seek périme les déclencheurs de timeline : consommés
            // (deleteAfterDelivery), ils ne se redélivrent pas après un
            // retour en arrière, et un saut en avant par-dessus le point
            // ne les délivre pas — on les reprogramme.
            if (reason == Player.DISCONTINUITY_REASON_SEEK ||
                reason == Player.DISCONTINUITY_REASON_SEEK_ADJUSTMENT
            ) {
                if (mode.value != PlayerMode.DJ) scheduleCrossfadeMessages()
            }
        }

        override fun onPlaybackStateChanged(state: Int) {
            // Fin d'un mix classique : la file est allée à son terme
            if (state == Player.STATE_ENDED &&
                mode.value == PlayerMode.MIX
            ) startAutoNext()
            // Durée désormais connue : les déclencheurs de timeline
            // peuvent (enfin) être posés au bon endroit.
            if (state == Player.STATE_READY &&
                mode.value != PlayerMode.DJ
            ) scheduleCrossfadeMessages()
            // Arrêt ou erreur de la platine active : rien ne doit
            // continuer — ni démarrer — derrière elle.
            if (state == Player.STATE_IDLE) dropTransition()
        }
    }

    fun init(context: Context) {
        if (initialized) return
        initialized = true
        appContext = context.applicationContext
        stateStore = PlaybackStateStore(appContext)
        // Connexion d'une sortie externe pendant le canal alarme : retour
        // au média (cf. outputWatcher). Rappels sur le fil principal.
        try {
            appContext.getSystemService(android.media.AudioManager::class.java)
                ?.registerAudioDeviceCallback(outputWatcher, handler)
        } catch (_: Exception) {
        }
        val prefs = appContext.getSharedPreferences("settings", Context.MODE_PRIVATE)
        skipIntros.value = prefs.getBoolean("skipIntros", false)
        normalizeVolume.value = prefs.getBoolean("normalizeVolume", true)
        crossfade.value = prefs.getBoolean("crossfade", true)
        crossfadeSeconds.value = prefs.getInt("crossfadeSeconds", 10).coerceIn(3, 15)
        proTransitions.value = prefs.getBoolean("proTransitions", false)
        // Latences d'amorçage et biais de lecture appris par l'ancien moteur
        // de fondu : sans objet depuis les deux platines (plus rien n'est
        // aligné), on ne les traîne pas.
        if (OBSOLETE_PREFS.any { prefs.contains(it) }) {
            prefs.edit().also { e -> OBSOLETE_PREFS.forEach { e.remove(it) } }.apply()
        }
        repeatMode.value = prefs.getInt("repeatMode", 0).coerceIn(0, 2)
        eqBands.value = Triple(
            prefs.getFloat("eqBass", 0f),
            prefs.getFloat("eqMid", 0f),
            prefs.getFloat("eqTreble", 0f)
        )

        // Deux platines identiques et permanentes (voir ExoDeck). La
        // platine A commence active : elle prend le focus audio et les
        // écouteurs du lecteur ; ils suivront la platine active à chaque
        // échange des rôles.
        val built = listOf(buildDeck("A"), buildDeck("B"))
        decks = built
        engine = DeckEngine(built, engineHost) { android.os.SystemClock.elapsedRealtime() }
        engineTicking = false
        try {
            exo.setAudioAttributes(audioAttrs(), /* handleAudioFocus = */ true)
        } catch (_: Exception) {
        }
        exo.addListener(mainListener)

        mixer = DjMixer(appContext, object : DjMixer.Listener {
            override fun onTrackChanged(track: Track, phaseIndex: Int) {
                // Annonce d'un set déjà arrêté (elle voyage ~1 s en différé) :
                // ne pas écraser l'état d'un autre mode lancé entre-temps.
                if (mode.value != PlayerMode.DJ || !mixer.isRunning) return
                prevDjUri = currentTrack.value?.uri
                currentTrack.value = track
                currentPhase.value = phaseIndex
                // Un enchaînement de set peut reprendre des morceaux déjà
                // joués (petite bibliothèque) : l'occurrence retenue est la
                // plus proche du morceau suivant l'ancien rang — pas la
                // première, déjà passée.
                val q = queue.value
                val prevIdx = currentIndex.value
                val hits = q.indices.filter { q[it].uri == track.uri }
                val idx = if (hits.isEmpty()) -1
                else hits.minByOrNull { kotlin.math.abs(it - (prevIdx + 1)) } ?: hits.first()
                currentIndex.value = idx
                nextTrack.value = djNextAfter(
                    track.uri, if (idx >= 0) hits.indexOf(idx) else 0
                )
                recordHistory(track.uri)
                // Mémoire de set : chaque morceau annoncé rejoint le journal
                // avec son décalage depuis le début du set. Pas en mode
                // répétition — on n'y entend que des bouts de jonctions.
                if (!djSetRehearsal) {
                    synchronized(djSetLog) {
                        djSetLog.add(
                            SetEntry(
                                track.uri, track.title, track.artist,
                                System.currentTimeMillis() - djSetStartMs
                            )
                        )
                    }
                }
                // Différé : le changement de piste DJ tombe en pleine
                // transition battue, pas le moment d'aller peindre des widgets.
                scheduleHousekeeping()
                // La notification média suit ExoPlayer, qui joue la piste
                // silencieuse en DJ : recopier le morceau réel dans ses
                // métadonnées pour que notification, Bluetooth et voiture
                // affichent le bon titre.
                if (mode.value == PlayerMode.DJ && exo.mediaItemCount > 0) {
                    val cur = exo.getMediaItemAt(0)
                    exo.replaceMediaItem(
                        0,
                        cur.buildUpon()
                            .setMediaMetadata(
                                MediaMetadata.Builder()
                                    .setTitle(track.title)
                                    .setArtist(track.artist.ifBlank { null })
                                    .build()
                            )
                            .build()
                    )
                }
                scheduleHousekeeping()
            }

            override fun onProgress(p: Float) {
                progress.value = p
            }

            override fun onProgressMs(posMs: Long, durMs: Long) {
                djPosMs = posMs
                djDurMs = durMs
                djPosAt = android.os.SystemClock.elapsedRealtime()
            }

            override fun onSetEnding(remainingMs: Long) {
                // Fausse alerte : un saut en arrière a relancé le set
                // pendant le décompte — on le retire sans le « supprimer »
                // (la vraie fin, plus tard, doit encore enchaîner).
                if (remainingMs < 0) {
                    clearAutoNext()
                    return
                }
                // Dernières secondes du set : lancer le décompte
                // d'enchaînement PENDANT que le moteur joue encore (après
                // l'arrêt, un processus en arrière-plan peut être gelé
                // avant la fin d'un décompte). onStopped reste le filet.
                if (mode.value != PlayerMode.DJ || !mixer.isRunning) return
                startAutoNext(
                    ((remainingMs + 999) / 1_000L).toInt().coerceIn(1, 15)
                )
            }

            override fun onTransitionChanged(active: Boolean) {
                djTransition.value = active
                // La boucle de sortie manuelle « tient » le morceau
                // jusqu'à la transition : une fois celle-ci terminée elle
                // a rempli son office — la laisser armée mettrait le
                // morceau entrant en boucle dès ses premières mesures.
                // (Le moteur la coupe aussi de son côté ; ici on remet le
                // miroir UI d'équerre.)
                if (!active && exitLoopBeats.value != 0) setExitLoop(0)
            }

            override fun onStopped(natural: Boolean) {
                if (mode.value == PlayerMode.DJ) {
                    exo.stop()
                    isPlaying.value = false
                }
                // Mémoire de set : le set est fini, son journal part en
                // tracklist + playlist (si assez de morceaux joués).
                flushDjSetLog()
                djRecording.value = false
                // Les commandes du mode performance meurent avec le moteur
                resetPerformance()
                try {
                    eqDj?.release()
                } catch (_: Exception) {
                }
                eqDj = null
                if (natural) startAutoNext()
            }

            override fun onSessionReady(sessionId: Int) {
                try {
                    eqDj?.release()
                } catch (_: Exception) {
                }
                eqDj = try {
                    android.media.audiofx.Equalizer(0, sessionId).also { applyEqTo(it) }
                } catch (_: Exception) {
                    null
                }
            }
        })
        // Mode « Transitions pro » (roll, wash, brake, spinback, normale ×2) : réglage
        // persistant transmis au moteur dès sa création, puis à chaud.
        mixer.setProMode(proTransitions.value)
        com.pulsemix.app.mix.MixEngine.djPassageExtraMs =
            if (proTransitions.value) com.pulsemix.app.mix.MixEngine.DJ_LONG_BLEND_MS else 0L

        // Égaliseurs des deux platines (créés avec elles) : réglage courant
        applyDecksEq()

        // Ticker de progression pour les modes ExoPlayer
        ticker = object : Runnable {
            override fun run() {
                trackListening()
                if (mode.value != PlayerMode.DJ) {
                    val d = exo.duration
                    if (d > 0) progress.value =
                        (exo.currentPosition.toFloat() / d).coerceIn(0f, 1f)
                    // Fondu croisé vers le morceau suivant, et pré-armement
                    // de la platine de réserve juste avant. Ce tick n'est
                    // qu'un FILET : il vit sur un Handler que l'écran éteint
                    // retarde parfois de plusieurs secondes — les
                    // déclencheurs de timeline (scheduleCrossfadeMessages)
                    // font le travail à l'heure. Mêmes gardes des deux
                    // côtés (autoFadeRemainMs) : aucun double déclenchement.
                    val fadeRemain = autoFadeRemainMs()
                    if (inFadeWindow(fadeRemain)) {
                        transLog("fondu déclenché (ticker filet), reste $fadeRemain ms")
                        crossfadeToNext()
                    } else if (inPrearmWindow(fadeRemain)) {
                        prearmNext()
                    } else if (engine.armedTarget != null && engine.pendingRequest == null) {
                        // Sorti de la fenêtre (retour en arrière dans le
                        // morceau, suite devenue caduque…) : la réserve ne
                        // garde pas un fichier ouvert pour rien.
                        engine.disarm()
                    }
                    // Fin de mix imminente (dernier morceau de la file) :
                    // le décompte d'enchaînement démarre PENDANT les
                    // dernières secondes, tant que la lecture tourne — le
                    // service reste au premier plan et le processus vivant,
                    // c'est ce qui fait marcher l'enchaînement écran éteint.
                    // (Après l'arrêt, STATE_ENDED sert encore de filet.)
                    if (mode.value == PlayerMode.MIX && isPlaying.value &&
                        d > 0 && !exo.hasNextMediaItem()
                    ) {
                        val remain = d - exo.currentPosition
                        if (remain in 1..AUTO_NEXT_LEAD_MS) {
                            startAutoNext(
                                ((remain + 999) / 1_000L).toInt().coerceIn(1, 15)
                            )
                        }
                    }
                }
                // Minuterie de sommeil : fondu sur les 30 dernières secondes,
                // puis pause (tous modes : la pause est routée vers le DJ).
                if (sleepDeadline > 0) {
                    val rem = sleepDeadline - System.currentTimeMillis()
                    sleepRemainingMs.value = rem.coerceAtLeast(0L)
                    if (rem <= 0) {
                        exo.pause()
                        sleepDeadline = 0L
                        sleepRemainingMs.value = null
                    }
                }
                // Tous modes : en DJ, applyVolume pilote le volume maître
                // du moteur (fondu de sommeil), sinon celui d'ExoPlayer.
                applyVolume()
                if (mode.value != PlayerMode.DJ) {
                    // Boosts progressifs côté ExoPlayer (le moteur DJ les
                    // gère en interne, calé sur sa grille de beats)
                    // Rampes rapides : un cran (5 dB / 8 %) s'applique en ~1 s
                    val targetDb = 5f * bassLevel.value
                    if (bassBoostExtraDb != targetDb) {
                        bassBoostExtraDb = if (targetDb > bassBoostExtraDb)
                            (bassBoostExtraDb + 2.5f).coerceAtMost(targetDb)
                        else (bassBoostExtraDb - 2.5f).coerceAtLeast(targetDb)
                        applyDecksEq()
                    }
                    val targetSpeed = 1f + 0.08f * speedLevel.value
                    if (exoSpeed != targetSpeed) {
                        exoSpeed = if (targetSpeed > exoSpeed)
                            (exoSpeed + 0.04f).coerceAtMost(targetSpeed)
                        else (exoSpeed - 0.04f).coerceAtLeast(targetSpeed)
                        exo.setPlaybackSpeed(exoSpeed)
                        // La platine de réserve suit (pré-armée, elle doit
                        // partir à la même allure). Une platine SORTANTE,
                        // elle, n'est jamais touchée : elle finit à la
                        // vitesse qu'elle avait.
                        if (!engine.fading) {
                            try {
                                decks[1 - engine.active].player.setPlaybackSpeed(exoSpeed)
                            } catch (_: Exception) {
                            }
                        }
                    }
                }
                // Rampe des aigus : s'applique aux deux sessions EQ (exo + DJ)
                val trebleTarget = 5f * trebleLevel.value
                if (trebleExtraDb != trebleTarget) {
                    trebleExtraDb = if (trebleTarget > trebleExtraDb)
                        (trebleExtraDb + 2.5f).coerceAtMost(trebleTarget)
                    else (trebleExtraDb - 2.5f).coerceAtLeast(trebleTarget)
                    applyDecksEq()
                    applyEqTo(eqDj)
                }
                // Sauvegarde régulière de la position pendant la lecture, pour
                // pouvoir reprendre au même endroit même après un plantage.
                // Position SEULE : la structure de la file n'a pas bougé
                // entre deux ticks, resérialiser toute la file toutes les
                // 5 s pendant la lecture usait la flash (~70 Mo/h) pour
                // deux nombres. L'instantané complet, lui, n'est écrit que
                // quand la structure change (persistState).
                // Jamais pendant qu'une transition attend d'échanger les
                // platines : ce travail sur le thread principal attendra
                // le prochain tour.
                if (isPlaying.value && engine.pendingRequest == null &&
                    System.currentTimeMillis() - lastSaveMs > 5_000
                ) {
                    persistPositionOnly()
                }
                // Barre de progression des widgets : toutes les 3 s, assez
                // pour qu'elle avance visiblement sans marteler le système.
                // Chemin LÉGER : seule la progression a changé entre deux
                // ticks — reconstruire tout le widget (25 PendingIntent,
                // jaquette relue sur un thread) toutes les 3 s coûtait cher
                // pour une barre qui avance.
                if (isPlaying.value && engine.pendingRequest == null &&
                    System.currentTimeMillis() - lastWidgetTickMs > 3_000
                ) {
                    lastWidgetTickMs = System.currentTimeMillis()
                    try {
                        com.pulsemix.app.widget.PulseWidgets.refreshProgress(appContext)
                    } catch (_: Exception) {
                    }
                }
                // À l'arrêt complet — rien ne joue, aucune rampe ni minuterie
                // en cours — ce réveil deux fois par seconde ne servait plus
                // qu'à user la batterie. Il s'interrompt et repart au premier
                // signe de vie (lecture, minuterie, réglage d'effet).
                // playWhenReady reste vrai en fin de file (ENDED), après
                // stop() ou une erreur (IDLE) : seul un lecteur qui joue ou
                // charge compte, sinon le tick ne s'endormait jamais.
                val alive = exo.playWhenReady &&
                    exo.playbackState != Player.STATE_ENDED &&
                    exo.playbackState != Player.STATE_IDLE
                if (alive || sleepDeadline > 0 || engine.busy ||
                    trebleExtraDb != 5f * trebleLevel.value ||
                    bassBoostExtraDb != 5f * bassLevel.value ||
                    exoSpeed != 1f + 0.08f * speedLevel.value ||
                    // DJ : seulement tant qu'un set tourne vraiment — mode
                    // DJ au repos, ce réveil 2×/s ne servait qu'à la batterie
                    (mode.value == PlayerMode.DJ && mixer.isRunning)
                ) {
                    handler.postDelayed(this, 500)
                } else {
                    tickerRunning = false
                }
            }
        }
        tickerRunning = true
        handler.post(ticker)
    }

    /** Boucle d'entretien (progression, fondu de fin, minuteries). */
    private lateinit var ticker: Runnable
    private var tickerRunning = false

    /**
     * Relance la boucle d'entretien si elle s'était endormie. À appeler à
     * chaque événement qui redonne du travail au tick : lecture,
     * minuterie de sommeil, changement d'effet.
     */
    private fun ensureTicker() {
        if (!initialized || tickerRunning) return
        tickerRunning = true
        handler.post(ticker)
    }

    // ------------------------------------------------------------ lancements

    /**
     * Lance [tracks] à partir de [startIndex] : ce morceau devient le n° 1
     * de la file, la liste se déroule derrière lui et ce qui le précédait
     * passe à la fin ([QueueMath.startingFrom]).
     */
    fun playNormal(tracks: List<Track>, startIndex: Int = 0) {
        resetAutoNextForLaunch()
        // Plus de mix en cours : rien à enchaîner à la fin de cette file
        mixSpec = null
        dropTransition()
        if (tracks.isEmpty()) {
            // Comme Douce/Mix/DJ : dire pourquoi rien ne démarre
            launchMessage.value =
                "Aucun morceau dans la bibliothèque : ajoute un dossier de musique."
            return
        }
        launchMessage.value = null
        stopDjIfNeeded()
        mode.value = PlayerMode.NORMAL
        clearPlanState()
        val list = QueueMath.startingFrom(tracks, startIndex.coerceIn(0, tracks.size - 1))
        queueTracks = list
        exo.setMediaItems(list.map { mediaItem(it) }, 0, 0)
        // Aléatoire déjà actif : le morceau lancé est le 1er de l'ordre
        if (shuffle.value) applyShuffleOrder(QueueMath.freshShuffle(list.size, 0))
        exo.shuffleModeEnabled = shuffle.value
        applyRepeat()
        exo.volume = 1f
        exo.prepare()
        exo.play()
        startService()
        updateFromExo()
        persistState()
    }

    fun playDouce(all: List<Track>, softness: Float) {
        resetAutoNextForLaunch()
        mixSpec = null
        dropTransition()
        val soft = MixEngine.softSelection(all, softness)
        if (soft.isEmpty()) {
            launchMessage.value = "Aucun morceau assez doux pour ce réglage."
            return
        }
        launchMessage.value = null
        stopDjIfNeeded()
        mode.value = PlayerMode.DOUCE
        clearPlanState()
        queueTracks = soft
        exo.setMediaItems(soft.map { mediaItem(it) }, 0, 0)
        exo.shuffleModeEnabled = false
        applyRepeat()
        exo.volume = 1f
        exo.prepare()
        exo.play()
        startService()
        updateFromExo()
        persistState()
    }

    /** @param startPositionMs position de départ dans le PREMIER morceau
     *  du plan (0 = début) : « mix sur ce morceau » reprend là où la
     *  lecture en était au lieu de recommencer le morceau. */
    fun startMix(mixPlan: MixEngine.MixPlan, startPositionMs: Long = 0L) {
        resetAutoNextForLaunch()
        dropTransition()
        if (mixPlan.phases.sumOf { it.tracks.size } == 0) {
            launchMessage.value = "Ce plan ne contient aucun morceau : rien à lancer."
            return
        }
        launchMessage.value = null
        stopDjIfNeeded()
        mode.value = PlayerMode.MIX
        plan = mixPlan
        planName.value = mixPlan.name
        phaseNames.value = mixPlan.phases.map { it.name }

        val flat = ArrayList<Track>()
        val starts = ArrayList<Int>()
        for (phase in mixPlan.phases) {
            starts.add(flat.size)
            flat.addAll(phase.tracks)
        }
        phaseStartIndices = starts
        queueTracks = flat

        exo.setMediaItems(
            flat.map { mediaItem(it) }, 0, startPositionMs.coerceAtLeast(0L)
        )
        exo.shuffleModeEnabled = false
        exo.repeatMode = Player.REPEAT_MODE_OFF
        exo.volume = 1f
        exo.prepare()
        exo.play()
        startService()
        updateFromExo()
        persistState()
    }

    /** @param firstSeekMs position de reprise dans le PREMIER morceau du
     *  set (null = comportement normal) : « DJ sur ce morceau » reprend
     *  là où la lecture en était au lieu de repartir du début. */
    fun startDj(
        mixPlan: MixEngine.MixPlan,
        fromPhase: Int = 0,
        rehearsal: Boolean = false,
        firstSeekMs: Long? = null
    ) {
        resetAutoNextForLaunch()
        dropTransition()
        if (mixPlan.phases.isEmpty()) return
        // Le moteur DJ ne joue que les morceaux analysés (BPM connu) : un
        // plan sans aucun morceau jouable s'arrêtait en silence, boutons
        // muets. On prévient au lieu de basculer dans un mode mort.
        val playable = mixPlan.phases.sumOf { ph ->
            ph.tracks.count { it.analyzed && it.bpm > 0f }
        }
        if (playable == 0) {
            launchMessage.value =
                "Ce plan DJ ne contient aucun morceau analysé (BPM requis) : " +
                    "lance l'analyse dans Bibliothèque."
            return
        }
        launchMessage.value = null
        // L'ancien set d'abord : son arrêt différé (posté sur le main
        // looper) arrivait APRÈS le lancement du nouveau et le mettait en
        // pause — coupé ici, ses callbacks périmés sont jetés par le mixer.
        stopDjIfNeeded()
        // Mémoire de set : le journal de l'ancien set est sauvegardé TOUT DE
        // SUITE — son onStopped différé sera jeté par le mixer (génération
        // périmée) dès que le nouveau set démarre, et arriverait de toute
        // façon après la remise à zéro ci-dessous.
        flushDjSetLog()
        djSetStartMs = System.currentTimeMillis()
        djSetRehearsal = rehearsal
        mode.value = PlayerMode.DJ
        plan = mixPlan
        planName.value = mixPlan.name + " (DJ)"
        phaseNames.value = mixPlan.phases.map { it.name }
        currentPhase.value = fromPhase.coerceIn(0, mixPlan.phases.size - 1)
        // Le déroulé du set, dans l'ordre : ce qui a été joué et ce qui
        // reste. La file n'est pas éditable en DJ — les fonctions qui la
        // modifient s'en gardent déjà — mais elle a tout lieu d'être
        // consultable, comme dans les autres modes.
        queueTracks = mixPlan.phases.flatMap { it.tracks }
        // Le moteur annoncera le morceau exact dans un instant ; en attendant,
        // se placer au début de la phase demandée plutôt qu'en tête du set.
        currentIndex.value = mixPlan.phases.take(currentPhase.value)
            .sumOf { it.tracks.size }
            .takeIf { it < queueTracks.size } ?: -1

        // Piste silencieuse en boucle : garde le focus audio et la session
        // active pour que les commandes Bluetooth restent routées vers l'app.
        val silence = MediaItem.fromUri(
            "android.resource://${appContext.packageName}/${R.raw.silence}"
        )
        exo.setMediaItem(silence)
        exo.repeatMode = Player.REPEAT_MODE_ONE
        exo.volume = 0f
        exo.prepare()
        exo.play()
        startService()

        // Aucune commande manuelle (performance) n'est héritée d'un set
        // précédent — le moteur remet les siennes à zéro dans start().
        resetPerformance()
        mixer.start(mixPlan, currentPhase.value, rehearsal, firstSeekMs)
        persistState()
    }

    /** Répétition des transitions d'un plan : seules les jonctions sont jouées. */
    fun rehearseTransitions(mixPlan: MixEngine.MixPlan) {
        // Une répétition n'enchaîne sur rien : un mix précédent mémorisé
        // lançait sinon un vrai set d'une heure à sa fin.
        mixSpec = null
        startDj(mixPlan, 0, rehearsal = true)
    }

    /** Démarre/arrête l'enregistrement du set DJ (fichier M4A). */
    fun toggleDjRecording() {
        if (mode.value != PlayerMode.DJ) return
        if (djEngineStoppedAndSay()) return
        if (djRecording.value) {
            mixer.setRecorder(null)
            djRecording.value = false
        } else {
            try {
                val dir = appContext.getExternalFilesDir("Mixes")
                    ?: appContext.filesDir
                val f = java.io.File(
                    dir, "PulseMix-set-${System.currentTimeMillis() / 1000}.m4a"
                )
                mixer.setRecorder(MixRecorder(f))
                djRecording.value = true
            } catch (e: Exception) {
                // Stockage plein/indisponible : sans message, l'icône
                // restait grise sans explication
                launchMessage.value = "Enregistrement impossible : " +
                    (e.message ?: e::class.java.simpleName)
            }
        }
    }

    /**
     * Mémoire de set DJ : si le set qui se termine a joué au moins 3
     * morceaux, écrit une tracklist texte « HH:MM:SS — Artiste - Titre »
     * dans le dossier des enregistrements (Mixes, le même que les M4A de
     * [toggleDjRecording]) et sauvegarde la playlist « Set du <date>
     * <heure> ». Le journal est vidé dans tous les cas : un second appel
     * (onStopped après un flush anticipé) ne fait rien.
     */
    private fun flushDjSetLog() {
        val startMs = djSetStartMs
        val entries: List<SetEntry> = synchronized(djSetLog) {
            val copy = ArrayList(djSetLog)
            djSetLog.clear()
            copy
        }
        // Moins de 3 morceaux : un test ou un faux départ, pas un set
        if (entries.size < 3) return
        // Secondes incluses : PlaylistStore.save remplace par nom, deux
        // sets démarrés dans la même minute ne doivent pas s'écraser.
        val stamp = java.text.SimpleDateFormat(
            "dd/MM/yyyy HH:mm:ss", java.util.Locale.FRANCE
        ).format(java.util.Date(startMs))
        val name = "Set du $stamp"
        // La playlist rejoue le set tel quel : les URIs, dans l'ordre joué
        // …rangée dans le dossier des sets, pas dans la liste principale
        com.pulsemix.app.data.PlaylistStore.save(
            name, entries.map { it.uri },
            folder = com.pulsemix.app.data.PlaylistStore.SETS_FOLDER
        )
        // La tracklist, elle, est un fichier texte partageable
        ioScope.launch {
            val fileName = "PulseMix-set-${startMs / 1000}.txt"
            try {
                val dir = appContext.getExternalFilesDir("Mixes")
                    ?: appContext.filesDir
                java.io.File(dir, fileName).writeText(buildString {
                    for (e in entries) {
                        append(clockOffset(e.tOffsetMs)).append(" — ")
                        if (e.artist.isNotBlank()) append(e.artist).append(" - ")
                        append(e.title).append('\n')
                    }
                })
                lastSetSavedMessage.value =
                    "Set sauvegardé : playlist « $name » (dossier « Sets enregistrés ») et tracklist $fileName."
            } catch (_: Exception) {
                // La playlist, au moins, est déjà sauvegardée
                lastSetSavedMessage.value = "Set sauvegardé : playlist « $name » (dossier « Sets enregistrés »)."
            }
        }
    }

    /** Décalage depuis le début du set → « HH:MM:SS » (tracklist). */
    private fun clockOffset(ms: Long): String {
        val s = ms.coerceAtLeast(0L) / 1000
        return String.format(
            java.util.Locale.US, "%02d:%02d:%02d",
            s / 3600, (s % 3600) / 60, s % 60
        )
    }

    /** Marque la transition qui vient de se produire comme ratée. */
    fun markBadTransition() {
        // Premier morceau d'un set : aucune transition encore jouée — le
        // dire, le bouton restait muet. Et confirmer l'enregistrement :
        // sans retour, impossible de savoir si le geste a compté.
        val from = prevDjUri
        val to = currentTrack.value?.uri
        if (from == null || to == null || from == to) {
            launchMessage.value =
                "Aucune transition encore jouée dans ce set."
            return
        }
        com.pulsemix.app.data.TransitionFeedback.record(from, to)
        launchMessage.value =
            "Transition notée : ces deux morceaux ne s'enchaîneront plus."
    }

    /** Réglages exportés dans la sauvegarde du dossier de musique. */
    fun exportSettings(): org.json.JSONObject {
        val o = org.json.JSONObject()
        o.put("skipIntros", skipIntros.value)
        o.put("normalizeVolume", normalizeVolume.value)
        o.put("eqBass", eqBands.value.first.toDouble())
        o.put("eqMid", eqBands.value.second.toDouble())
        o.put("eqTreble", eqBands.value.third.toDouble())
        o.put("crossfade", crossfade.value)
        o.put("crossfadeSeconds", crossfadeSeconds.value)
        o.put("proTransitions", proTransitions.value)
        return o
    }

    /** Restaure les réglages depuis une sauvegarde (installation fraîche). */
    fun applySettings(o: org.json.JSONObject) {
        handler.post {
            setSkipIntros(o.optBoolean("skipIntros", skipIntros.value))
            setNormalizeVolume(o.optBoolean("normalizeVolume", normalizeVolume.value))
            setEq(
                o.optDouble("eqBass", 0.0).toFloat(),
                o.optDouble("eqMid", 0.0).toFloat(),
                o.optDouble("eqTreble", 0.0).toFloat()
            )
            setCrossfade(o.optBoolean("crossfade", crossfade.value))
            setCrossfadeSeconds(
                o.optInt("crossfadeSeconds", crossfadeSeconds.value)
            )
            setProTransitions(
                o.optBoolean("proTransitions", proTransitions.value)
            )
        }
    }

    // ------------------------------------------------------------ transport

    /**
     * « Lecture » venue de la session média (casque, voiture, écran
     * verrouillé) : ces commandes appellent play() du lecteur directement.
     * Set DJ terminé ou restauré, file perdue : c'est le chemin du bouton
     * de l'appli qui sait (re)démarrer — sinon la piste silencieuse du DJ
     * jouait, « en lecture », sans un son. @return vrai si pris en charge.
     */
    fun resumeFromSession(): Boolean {
        if (!initialized) return false
        if ((mode.value == PlayerMode.DJ && !mixer.isRunning) ||
            (exo.mediaItemCount == 0 && queueTracks.isNotEmpty())
        ) {
            togglePlayPause()
            return true
        }
        return false
    }

    fun togglePlayPause() {
        endAlarmAudioOnGesture("pause/reprise")
        // Mode DJ restauré (ou terminé) : le moteur n'est pas lancé, on
        // redémarre au début de la phase courante.
        if (mode.value == PlayerMode.DJ && !mixer.isRunning) {
            val p = plan ?: return
            startDj(p, currentPhase.value.coerceAtLeast(0))
            return
        }
        // En DJ, la pause est routée vers le moteur (via le listener) : les
        // micro-fondus ci-dessous ne concernent que le lecteur ExoPlayer.
        if (mode.value == PlayerMode.DJ) {
            if (exo.isPlaying) exo.pause() else exo.play()
            return
        }
        if (exo.isPlaying) {
            // Couper net fait un clic : le son tombe en ~120 ms d'abord —
            // sur les deux platines si un fondu est en vol.
            engine.fadeOutAll(PAUSE_FADE_MS) {
                exo.pause()
                // Prêt pour la reprise : plein volume dès que voulu
                engine.resetMainGain()
            }
        } else {
            if (exo.mediaItemCount == 0) {
                // File perdue mais connue : la reconstruire au lieu d'un
                // bouton play muet.
                if (queueTracks.isEmpty()) return
                exo.setMediaItems(queueTracks.map { mediaItem(it) }, 0, 0)
                if (exo.shuffleModeEnabled) {
                    applyShuffleOrder(QueueMath.freshShuffle(queueTracks.size, 0))
                }
            }
            // Après une erreur de lecture, ExoPlayer reste inerte tant qu'on
            // ne re-prépare pas : play/next semblaient morts.
            if (exo.playbackState == Player.STATE_IDLE) exo.prepare()
            // File jouée jusqu'au bout (sans répétition) : le lecteur reste
            // en ENDED et play() ne faisait rien — le bouton semblait mort.
            // On repart du début de la file, comme le fait la session média.
            if (exo.playbackState == Player.STATE_ENDED) {
                val first = exo.currentTimeline.getFirstWindowIndex(exo.shuffleModeEnabled)
                if (first != C.INDEX_UNSET) exo.seekTo(first, 0) else exo.seekTo(0, 0)
            }
            // Reprise en douceur, symétrique de la pause
            engine.soloFadeIn(RESUME_FADE_MS)
            exo.play()
            startService()
        }
    }

    /**
     * Un changement de morceau demandé à la main, en fondu croisé comme
     * l'enchaînement naturel de fin de morceau : l'élément [index] de la
     * file démarre sur la platine de réserve, et les rôles s'échangent dès
     * qu'il sort du son. Saut direct ([go]) si le réglage est coupé, s'il
     * n'y a rien à prolonger, ou si [possible] est faux (bout de file : le
     * fondu jouerait contre lui-même).
     */
    private fun crossfadeTo(possible: Boolean, index: Int, go: () -> Unit) {
        val target = if (possible && crossfade.value && isPlaying.value &&
            currentTrack.value != null
        ) targetAt(index, 0L) else null
        if (target == null) {
            consumePendingBeforeGesture()
            go()
            return
        }
        // Pas besoin de marquer le morceau comme déjà fondu : tant que la
        // transition est en vol, le déclencheur de fin ne tire pas.
        engine.request(
            Switch(
                target, GESTURE_FADE_MS, bassSwap = false, fromGesture = true,
                watchdogMs = GESTURE_WATCHDOG_MS, direct = go, newPlay = true
            )
        )
    }

    /**
     * Mode DJ affiché mais moteur arrêté (fin de set + enchaînement
     * annulé, ou reprise après fermeture — seul « lecture » relance) :
     * les gestes DJ n'ont personne pour les consommer. Le dire, plutôt
     * que des boutons actifs qui ne font rien — même famille de bug que
     * le « Jaquettes » muet.
     */
    private fun djEngineStoppedAndSay(): Boolean {
        if (mode.value != PlayerMode.DJ || mixer.isRunning) return false
        launchMessage.value = "Set arrêté — appuie sur lecture pour le relancer."
        return true
    }

    /**
     * Double appui = COUPE. Un second appui sur « suivant » (ou
     * « précédent ») moins de [DOUBLE_TAP_MS] après le premier ne lance
     * pas une transition de plus : il COUPE celle en cours — le morceau
     * demandé arrive tout de suite, sans fondu. Un appui de coupe remet
     * le compteur à zéro : l'appui d'après est à nouveau une transition
     * normale (suivant, coupe, suivant, coupe… pour avancer vite).
     * @return vrai si cet appui est une coupe.
     */
    private fun doubleTap(dir: Int): Boolean {
        val now = android.os.SystemClock.elapsedRealtime()
        val cut = lastTapDir == dir && now - lastTapAt < DOUBLE_TAP_MS
        lastTapDir = if (cut) 0 else dir
        lastTapAt = now
        return cut
    }

    private var lastTapDir = 0
    private var lastTapAt = 0L
    private const val DOUBLE_TAP_MS = 3_000L

    /**
     * Coupe franche (double appui) hors DJ : ce qui attendait est appliqué
     * et le fondu en cours est coupé net — le morceau demandé est seul,
     * tout de suite. S'il n'y avait rien en cours, c'est un saut direct
     * vers la cible, sans fondu.
     * @return vrai si une transition en cours a été coupée (rien d'autre
     * à faire) ; faux : il faut sauter vers la cible.
     */
    private fun cutTransition(): Boolean {
        val pending = engine.cancelPending() as? Switch
        val inFlight = engine.fading || pending != null
        engine.stop(gentle = false)
        if (pending != null && pending.fromGesture) pending.direct()
        if (inFlight) transLog("coupe franche (double appui)")
        return inFlight
    }

    fun next() {
        endAlarmAudioOnGesture("suivant")
        // Tout changement voulu rend caduque la marque « fin déjà fondue » :
        // si on revient plus tard sur ce morceau, sa fin doit l'être encore.
        crossfadedFrom = null
        val cut = doubleTap(+1)
        if (mode.value == PlayerMode.DJ) {
            if (djEngineStoppedAndSay()) return
            dropTransition()
            // Morceau suivant, pas phase suivante : « suivant » avance d'un
            // morceau quel que soit le mode. Le moteur y fait une vraie
            // transition battue, comme pour un enchaînement naturel —
            // ou une COUPE sur double appui.
            if (cut) mixer.cutNow() else mixer.nextTrack()
            return
        }
        // Double appui : la transition en cours est coupée ; s'il n'y en
        // avait pas, saut direct sans fondu.
        if (cut && cutTransition()) return
        // Un geste précédent encore en attente est appliqué d'abord : les
        // cibles du nouveau s'arrêtent sur l'état qui en résulte — deux
        // « suivant » rapprochés avancent bien de deux morceaux.
        consumePendingBeforeGesture()
        // Cibles ABSOLUES, arrêtées au moment de l'appui : l'échange des
        // platines n'a lieu qu'une fois la réserve prête, et la file a pu
        // enchaîner toute seule entre-temps. Une cible relative
        // avancerait alors d'un morceau de trop ; l'index, lui, reste juste
        // — shuffle compris, nextMediaItemIndex suit l'ordre de lecture.
        // En MIX aussi : « suivant » avance d'un morceau dans la file, le
        // saut de phase n'est plus son affaire.
        // En répétition du morceau, nextMediaItemIndex désigne… le morceau
        // courant : l'appui relançait le même titre. Le bouton, lui, veut
        // dire « avance quand même » — cible calculée à la main.
        val target = if (exo.repeatMode == Player.REPEAT_MODE_ONE) {
            // Ordre de LECTURE (aléatoire compris), en bouclant la file
            if (exo.mediaItemCount > 0) exo.currentTimeline.getNextWindowIndex(
                exo.currentMediaItemIndex, Player.REPEAT_MODE_ALL, exo.shuffleModeEnabled
            ) else C.INDEX_UNSET
        } else {
            exo.nextMediaItemIndex
        }
        // Bout de file sans répétition : seekToNextMediaItem serait un
        // no-op silencieux — le bouton semblait mort. Le dire.
        if (target == C.INDEX_UNSET && !exo.hasNextMediaItem()) {
            launchMessage.value = "Fin de la file d'attente."
            return
        }
        val go = {
            when {
                target != C.INDEX_UNSET -> exo.seekTo(target, 0)
                else -> exo.seekToNextMediaItem()
            }
        }
        if (cut) quickSwitch(go, CUT_FADE_MS)
        else crossfadeTo(exo.hasNextMediaItem(), target, go)
    }

    fun previous() {
        endAlarmAudioOnGesture("précédent")
        // On peut revenir sur un morceau dont la fin a déjà été fondue : sa
        // fin doit pouvoir l'être à nouveau.
        crossfadedFrom = null
        val cut = doubleTap(-1)
        if (mode.value == PlayerMode.DJ) {
            if (djEngineStoppedAndSay()) return
            dropTransition()
            // Morceau précédent, pas phase précédente : même règle que
            // « suivant », la navigation se fait morceau par morceau —
            // ou une COUPE sur double appui.
            if (cut) mixer.cutNow() else mixer.prevTrack()
            return
        }
        if (cut && cutTransition()) return
        // Un geste précédent encore en attente est appliqué d'abord, puis
        // les cibles sont arrêtées en ABSOLU — mêmes raisons que next().
        // « Reviens au début de CE morceau » doit rester ce morceau-là,
        // même si la file enchaîne toute seule pendant la préparation.
        // En MIX aussi : retour au début du morceau (ou au précédent),
        // le saut de phase n'est plus son affaire.
        consumePendingBeforeGesture()
        val restart = exo.currentPosition > 3000
        val restartIndex = exo.currentMediaItemIndex
        // Même règle que next() : en répétition du morceau, l'index
        // « précédent » du lecteur désigne le morceau courant.
        val prevIndex = if (exo.repeatMode == Player.REPEAT_MODE_ONE) {
            if (exo.mediaItemCount > 0) exo.currentTimeline.getPreviousWindowIndex(
                exo.currentMediaItemIndex, Player.REPEAT_MODE_ALL, exo.shuffleModeEnabled
            ) else C.INDEX_UNSET
        } else {
            exo.previousMediaItemIndex
        }
        val go = {
            when {
                restart -> {
                    // Réécouté depuis le début : une nouvelle lecture à compter
                    listenUri = null
                    exo.seekTo(restartIndex, 0)
                }
                prevIndex != C.INDEX_UNSET -> exo.seekTo(prevIndex, 0)
                else -> exo.seekToPreviousMediaItem()
            }
        }
        if (cut) quickSwitch(go, CUT_FADE_MS)
        else crossfadeTo(
            restart || exo.hasPreviousMediaItem(),
            if (restart) restartIndex else prevIndex, go
        )
    }

    // Le déplacement dans le morceau passe UNIQUEMENT par
    // seekToFractionSmooth (fondu croisé à la lecture, seek silencieux à
    // l'arrêt) : l'ancien chemin direct, que l'interface n'appelait plus,
    // contournait le fondu et la purge des transitions en attente.

    // ------------------------------------------------------- deux platines

    /**
     * Fondus croisés hors DJ (lecture classique, Douce, Mix) : DEUX
     * PLATINES identiques et permanentes, dont les rôles s'échangent
     * (moteur [DeckEngine], qui en porte le raisonnement complet).
     *
     * L'invariant qui rend saccades et décalages impossibles à l'amorce
     * d'une transition : **un son qui s'entend ne change jamais de
     * lecteur**. L'ancien moteur confiait la fin du morceau en cours à un
     * second lecteur et envoyait le principal ailleurs — il fallait donc
     * raccorder deux lecteurs indépendants sur le même son (latences
     * d'amorçage apprises, biais de lecture, recalages, pont de bascule…),
     * et tout écart s'entendait comme un bégaiement ou un saut à l'instant
     * du passage. Ici, la platine qui joue CONTINUE de jouer, intacte ; le
     * morceau d'arrivée démarre sur l'autre platine, depuis le silence ;
     * quand il sort vraiment du son, les rôles s'échangent et il ne reste
     * que deux rampes de volume. Rien n'est aligné, rien n'est raccordé.
     *
     * Ce qui suit la platine active à chaque échange : la file (recopiée
     * autour du morceau qui joue déjà), la répétition et l'ordre aléatoire,
     * le focus audio, les écouteurs du lecteur, la session média
     * ([onActiveDeckChanged]).
     */
    private class ExoDeck(val name: String, val player: ExoPlayer) : DeckPort {

        /**
         * Égaliseur de la platine, créé une fois pour toutes sur sa session
         * audio : plus aucun AudioEffect n'est inséré ni retiré au moment
         * d'un fondu (l'insertion pouvait cliquer).
         */
        var eq: android.media.audiofx.Equalizer? = null

        /** Coupe des graves posée par le fondu en cours (dB ≤ 0). */
        var bassCutDb = 0

        private var loaded = false
        private var failed = false
        private var leftItem = false

        /** Position à l'appel de play() ; -1 tant qu'il n'a pas eu lieu. */
        private var playFromMs = -1L

        /** Platine sortante : elle sonnait déjà avant de le devenir. */
        private var wasSounding = false

        /** Niveau de la platine à l'instant où elle est devenue sortante. */
        private var baseVolume = 1f

        /**
         * Garde-fou de fin de fichier de la platine SORTANTE : un message
         * ancré sur la position de lecture, exécuté par le fil de lecture
         * lui-même, qui coupe le son de la platine juste avant la fin de
         * son morceau. Le fondu est déjà à zéro à cet instant (il est borné
         * par ce qu'il reste) ; ce verrou garantit que, même si le fil
         * principal prenait du retard, la platine sortante ne peut PAS
         * entamer le morceau suivant de sa file à portée d'oreille.
         */
        @Volatile private var endMuted = false
        @Volatile private var endGuardToken: Any? = null
        private var endGuard: PlayerMessage? = null

        private val audioRenderer: androidx.media3.exoplayer.Renderer? = try {
            (0 until player.rendererCount)
                .firstOrNull { player.getRendererType(it) == C.TRACK_TYPE_AUDIO }
                ?.let { player.getRenderer(it) }
        } catch (_: Exception) {
            null
        }

        /** Ce que la platine a besoin de savoir d'elle-même, quel que soit son rôle. */
        val listener = object : Player.Listener {
            override fun onMediaItemTransition(item: MediaItem?, reason: Int) {
                // Fin naturelle du morceau tenu (enchaînement ou rebouclage) :
                // une platine sortante n'a plus rien à prolonger.
                if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO ||
                    reason == Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT
                ) {
                    leftItem = true
                    pokeEngine()
                }
            }

            override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                failed = true
                pokeEngine()
            }

            override fun onPlaybackStateChanged(state: Int) = pokeEngine()

            override fun onIsPlayingChanged(isPlaying: Boolean) = pokeEngine()
        }

        override fun load(target: DeckTarget) {
            cancelEndGuard()
            loaded = true
            failed = false
            leftItem = false
            endMuted = false
            wasSounding = false
            playFromMs = -1L
            val item = target.payload as? MediaItem
            if (item == null) {
                failed = true
                return
            }
            try {
                // Muette et à l'arrêt tant qu'elle n'a pas de quoi jouer.
                player.volume = 0f
                player.playWhenReady = false
                // Un seul morceau, sans répétition : la file ne la rejoint
                // qu'à l'échange des rôles (toujours fraîche, donc).
                player.repeatMode = Player.REPEAT_MODE_OFF
                player.shuffleModeEnabled = false
                player.setPlaybackSpeed(exoSpeed)
                player.setMediaItem(item, target.positionMs.coerceAtLeast(0L))
                player.prepare()
            } catch (_: Exception) {
                failed = true
            }
        }

        override fun play() {
            try {
                playFromMs = player.currentPosition
                player.play()
            } catch (_: Exception) {
                failed = true
            }
        }

        override fun state(): DeckState {
            if (!loaded) return DeckState.EMPTY
            if (failed) return DeckState.FAILED
            if (leftItem || endMuted) return DeckState.DONE
            return try {
                when (player.playbackState) {
                    Player.STATE_IDLE -> DeckState.FAILED
                    Player.STATE_ENDED -> DeckState.DONE
                    Player.STATE_BUFFERING -> DeckState.LOADING
                    else ->
                        // « Elle sonne » = elle joue ET sa position avance :
                        // la sortie audio consomme réellement ses échantillons.
                        if (player.isPlaying && (wasSounding ||
                                (playFromMs >= 0L &&
                                    player.currentPosition - playFromMs >= SOUNDING_MS))
                        ) DeckState.SOUNDING else DeckState.READY
                }
            } catch (_: Exception) {
                DeckState.FAILED
            }
        }

        override fun remainingRealMs(): Long? = try {
            val d = player.duration
            if (d == C.TIME_UNSET || d <= 0L) null
            else {
                val speed = player.playbackParameters.speed.coerceAtLeast(0.1f)
                ((d - player.currentPosition).coerceAtLeast(0L) / speed).toLong()
            }
        } catch (_: Exception) {
            null
        }

        override fun beginOutgoing() {
            cancelEndGuard()
            loaded = true
            failed = false
            leftItem = false
            endMuted = false
            wasSounding = true
            baseVolume = try {
                player.volume
            } catch (_: Exception) {
                0f
            }
            armEndGuard()
        }

        private fun armEndGuard() {
            try {
                val d = player.duration
                if (d == C.TIME_UNSET || d <= 0L) return
                val at = d - END_MUTE_MS
                if (player.currentPosition >= at) {
                    // Déjà dans ses tout derniers instants : rien à prolonger.
                    endMuted = true
                    player.volume = 0f
                    return
                }
                val renderer = audioRenderer ?: return
                val token = Any()
                endGuardToken = token
                // Sans setLooper : livré sur le fil de LECTURE de la platine,
                // à la position visée — indépendant du fil principal.
                endGuard = player.createMessage { _, _ ->
                    if (endGuardToken === token) {
                        renderer.handleMessage(
                            androidx.media3.exoplayer.Renderer.MSG_SET_VOLUME, 0f
                        )
                        endMuted = true
                    }
                }.setPosition(player.currentMediaItemIndex, at).send()
            } catch (_: Exception) {
            }
        }

        private fun cancelEndGuard() {
            endGuardToken = null
            val g = endGuard ?: return
            endGuard = null
            try {
                g.cancel()
            } catch (_: Exception) {
            }
        }

        override fun setOutGain(gain: Float) {
            // Le garde-fou de fin a déjà fait taire la platine : la laisser.
            if (endMuted) return
            try {
                player.volume = (baseVolume * gain).coerceIn(0f, 1f)
            } catch (_: Exception) {
            }
        }

        override fun unload() {
            cancelEndGuard()
            loaded = false
            failed = false
            leftItem = false
            endMuted = false
            wasSounding = false
            playFromMs = -1L
            try {
                player.volume = 0f
                player.stop()
                player.clearMediaItems()
            } catch (_: Exception) {
            }
        }

        companion object {
            /** Avance de position qui prouve qu'une platine sort du son. */
            const val SOUNDING_MS = 40L

            /** Le garde-fou coupe la platine sortante à cette distance de la fin. */
            const val END_MUTE_MS = 150L
        }
    }

    /**
     * Une transition demandée au moteur, avec ce qu'il faut pour l'appliquer
     * autrement si elle ne peut pas avoir lieu en fondu.
     */
    private class Switch(
        target: DeckTarget,
        fadeMs: Long,
        bassSwap: Boolean,
        fromGesture: Boolean,
        watchdogMs: Long,
        /** Le même changement, appliqué directement sur la platine active. */
        val direct: () -> Unit,
        /** Nouvelle écoute d'un morceau (faux : déplacement dans le morceau). */
        val newPlay: Boolean,
        /** Enchaînement automatique : rang du morceau qu'il quitte. */
        val fromIndex: Int = C.INDEX_UNSET
    ) : DeckEngine.Request(target, fadeMs, bassSwap, fromGesture, watchdogMs)

    /** L'élément [index] de la file, à jouer depuis [positionMs]. */
    private fun targetAt(index: Int, positionMs: Long): DeckTarget? {
        if (index < 0 || index >= exo.mediaItemCount) return null
        // Le MediaItem de la file elle-même : rognage d'intro compris, les
        // positions des deux platines sont dans le même repère.
        val item = exo.getMediaItemAt(index)
        return DeckTarget(item.mediaId, index, positionMs.coerceAtLeast(0L), item)
    }

    /** Construit une platine complète (lecteur + égaliseur). */
    private fun buildDeck(name: String): ExoDeck {
        val p = ExoPlayer.Builder(appContext, bigBufferRenderers())
            .setMediaSourceFactory(mediaSources())
            .setWakeMode(C.WAKE_MODE_LOCAL)
            .build()
        p.addAnalyticsListener(underrunWatch("platine $name"))
        // Sans focus audio : seule la platine ACTIVE le tient (il lui est
        // remis à chaque échange des rôles).
        p.setAudioAttributes(audioAttrs(), /* handleAudioFocus = */ false)
        p.setHandleAudioBecomingNoisy(true)
        val deck = ExoDeck(name, p)
        p.addListener(deck.listener)
        deck.eq = try {
            android.media.audiofx.Equalizer(0, p.audioSessionId)
        } catch (_: Exception) {
            null
        }
        return deck
    }

    /**
     * La platine active vient de changer (ancien lecteur, nouveau) : le
     * service y raccroche la session média et sa notification.
     */
    internal var onActiveDeckChanged: ((ExoPlayer, ExoPlayer) -> Unit)? = null

    private val engineHost = object : DeckEngine.Host {
        override fun onMainGain() {
            if (initialized) applyVolume()
        }

        override fun onBassCut(deck: Int, db: Int) {
            val d = decks.getOrNull(deck) ?: return
            d.bassCutDb = db
            applyDeckEq(d)
        }

        override fun confirm(req: DeckEngine.Request): Boolean {
            val s = req as? Switch ?: return false
            if (mode.value == PlayerMode.DJ) return false
            // La lecture doit toujours être voulue ET permise (pas d'appel
            // en cours) : l'entrant ne doit pas jouer seul sous une pause.
            if (!exo.playWhenReady ||
                exo.playbackSuppressionReason != Player.PLAYBACK_SUPPRESSION_REASON_NONE ||
                exo.playbackState == Player.STATE_IDLE
            ) return false
            // La cible est toujours à sa place dans la file.
            val t = req.target
            if (t.index < 0 || t.index >= exo.mediaItemCount) return false
            if (exo.getMediaItemAt(t.index).mediaId != t.key) return false
            // Enchaînement automatique : le morceau qu'il devait quitter
            // est toujours celui qui joue (sinon la file a déjà enchaîné).
            if (!s.fromGesture && exo.currentMediaItemIndex != s.fromIndex) return false
            return true
        }

        override fun onSwapped(req: DeckEngine.Request, from: Int, to: Int) {
            val s = req as Switch
            val old = decks[from].player
            val new = decks[to].player
            val t0 = android.os.SystemClock.elapsedRealtime()
            // Les déclencheurs de timeline visaient l'ancienne platine.
            cancelCrossfadeMessages()
            old.removeListener(mainListener)
            // La file rejoint la nouvelle platine AUTOUR du morceau qu'elle
            // joue déjà : simple changement de timeline, sans discontinuité.
            try {
                mirrorQueue(old, new, req.target.index)
            } catch (e: Exception) {
                transLog("recopie de la file impossible : ${e::class.java.simpleName} ${e.message}")
            }
            // Le focus audio change de main. L'ordre compte : rendu d'abord
            // (l'ancienne platine continue de jouer, elle n'est pas mise en
            // pause), pris ensuite — le demander d'abord enverrait une perte
            // de focus à l'ancienne, donc une pause en plein fondu. Mêmes
            // attributs des deux côtés : aucun tampon de sortie n'est vidé.
            val attrs = audioAttrs()
            try {
                old.setAudioAttributes(attrs, /* handleAudioFocus = */ false)
            } catch (_: Exception) {
            }
            try {
                new.setAudioAttributes(attrs, /* handleAudioFocus = */ true)
            } catch (_: Exception) {
                // Canal alarme : media3 ne gère pas le focus pour cet usage
            }
            new.addListener(mainListener)
            try {
                onActiveDeckChanged?.invoke(old, new)
            } catch (_: Exception) {
            }
            // Nouveau passage d'un morceau : une nouvelle écoute à compter
            if (s.newPlay) listenUri = null
            // La marque « fin déjà fondue » a rempli son office
            crossfadedFrom = null
            isPlaying.value = new.isPlaying
            updateFromExo()
            scheduleCrossfadeMessages()
            // État sur disque et widgets : en différé, comme à tout
            // changement de morceau.
            scheduleHousekeeping()
            transLog(
                "échange des platines ${decks[from].name} → ${decks[to].name}" +
                    (if (s.fromGesture) " (geste)" else " (fin de morceau)") +
                    " : « ${currentTrack.value?.title ?: "?"} », suivi en " +
                    "${android.os.SystemClock.elapsedRealtime() - t0} ms"
            )
            // Focus refusé (appel en cours…) : la nouvelle platine vient
            // d'être mise en pause — rien ne doit continuer derrière elle.
            if (!new.playWhenReady) {
                isPlaying.value = false
                dropTransition()
            }
        }

        override fun onFadeStarted(
            req: DeckEngine.Request,
            fadeMs: Long,
            prearmed: Boolean,
            startLagMs: Long
        ) {
            transLog(
                (if (fadeMs > 0L) {
                    "fondu croisé : $fadeMs ms" +
                        (if (fadeMs < req.fadeMs)
                            " (réglage ${req.fadeMs} ms, borné par la fin du sortant)"
                        else "")
                } else "arrivée franche : le sortant n'avait plus de quoi fondre") +
                    (if (prearmed) ", platine pré-armée" else "") +
                    (if (req.fromGesture) ", geste" else "") +
                    // LA mesure à surveiller : le temps que la platine de
                    // réserve, une fois lancée, met à sortir du son.
                    ", entrant audible en $startLagMs ms"
            )
        }

        override fun onAbandoned(req: DeckEngine.Request, reason: String) {
            val s = req as? Switch ?: return
            transLog(
                "transition sans fondu ($reason) : " +
                    (if (s.fromGesture) "saut direct" else "enchaînement direct du lecteur")
            )
            // Geste : il a lieu quand même, directement. Automatique : rien
            // à faire, la platine active enchaîne d'elle-même, sans blanc.
            if (s.fromGesture) quickSwitch(s.direct)
        }

        override fun needTicks() = ensureEngineTicks()
    }

    /**
     * Recopie la file de [old] sur [new] autour du morceau que [new] joue
     * déjà (celui de rang [index] dans la file) : mêmes éléments, même
     * répétition, même ordre aléatoire. [new] ne portait que ce morceau.
     */
    private fun mirrorQueue(old: ExoPlayer, new: ExoPlayer, index: Int) {
        val n = old.mediaItemCount
        if (n == 0 || index < 0 || index >= n || new.mediaItemCount != 1) return
        if (index > 0) {
            new.addMediaItems(0, (0 until index).map { old.getMediaItemAt(it) })
        }
        if (index < n - 1) {
            new.addMediaItems((index + 1 until n).map { old.getMediaItemAt(it) })
        }
        new.repeatMode = old.repeatMode
        if (old.shuffleModeEnabled) {
            // L'ordre de lecture aléatoire est celui de l'ancienne platine :
            // « suivant » et « précédent » continuent la même séquence.
            shuffleOrderOf(old)?.let {
                new.setShuffleOrder(
                    androidx.media3.exoplayer.source.ShuffleOrder.DefaultShuffleOrder(
                        it, System.currentTimeMillis()
                    )
                )
            }
        }
        new.shuffleModeEnabled = old.shuffleModeEnabled
    }

    /** Ordre de lecture aléatoire courant de [player], null si illisible. */
    private fun shuffleOrderOf(player: ExoPlayer): IntArray? {
        val tl = player.currentTimeline
        val n = tl.windowCount
        if (n == 0) return null
        val order = IntArray(n)
        var k = 0
        var i = tl.getFirstWindowIndex(true)
        while (i != C.INDEX_UNSET && k < n) {
            order[k++] = i
            i = tl.getNextWindowIndex(i, Player.REPEAT_MODE_OFF, true)
        }
        return if (k == n) order else null
    }

    /** Impose l'ordre de lecture aléatoire du lecteur ; ignoré s'il ne
     *  couvre pas exactement sa file (ExoPlayer planterait). */
    private fun applyShuffleOrder(order: List<Int>) {
        if (!QueueMath.isPermutation(order, exo.mediaItemCount)) return
        exo.setShuffleOrder(
            androidx.media3.exoplayer.source.ShuffleOrder.DefaultShuffleOrder(
                order.toIntArray(), System.currentTimeMillis()
            )
        )
    }

    /** Publie l'ordre de lecture aléatoire ([playOrder]) du lecteur. */
    private fun refreshPlayOrder() {
        val order = if (initialized && exo.shuffleModeEnabled) shuffleOrderOf(exo) else null
        // Lecteur et file désaccordés (platine en cours d'échange) : pas
        // d'ordre plutôt qu'un ordre faux
        playOrder.value =
            if (order != null && order.size == queueTracks.size) order.toList()
            else emptyList()
    }

    /**
     * Déplace une LIGNE de la file telle qu'affichée : en aléatoire, c'est
     * l'ordre de lecture qui est remanié (la file d'origine ne bouge pas) ;
     * sinon, la file elle-même ([moveQueueItem]).
     */
    fun moveQueueRow(from: Int, to: Int) {
        if (mode.value == PlayerMode.DJ) return
        if (!initialized || !exo.shuffleModeEnabled) return moveQueueItem(from, to)
        val order = shuffleOrderOf(exo)?.toMutableList() ?: return
        if (from == to || from !in order.indices || to !in order.indices) return
        prepareQueueEdit()
        order.add(to, order.removeAt(from))
        applyShuffleOrder(order)
        updateFromExo()
        persistState()
    }

    /** Cadence du moteur de transitions pendant qu'il a du travail. */
    private const val ENGINE_TICK_MS = 20L

    private var engineTicking = false

    private val engineTick = object : Runnable {
        override fun run() {
            if (!initialized) {
                engineTicking = false
                return
            }
            stepEngine()
            if (engine.busy) handler.postDelayed(this, ENGINE_TICK_MS)
            else engineTicking = false
        }
    }

    private fun stepEngine() {
        try {
            engine.tick()
        } catch (e: Exception) {
            transLog("moteur de transitions : ${e::class.java.simpleName} ${e.message}")
            try {
                engine.stop()
            } catch (_: Exception) {
            }
        }
    }

    private fun ensureEngineTicks() {
        if (engineTicking || !initialized) return
        engineTicking = true
        handler.postDelayed(engineTick, ENGINE_TICK_MS)
    }

    /** Un événement de platine (prête, lancée, finie…) : le moteur en tient
     *  compte tout de suite, sans attendre son prochain pas. Posté, jamais
     *  appelé de l'intérieur d'un rappel du lecteur. */
    private val enginePoke = Runnable { if (initialized && engine.busy) stepEngine() }

    private fun pokeEngine() {
        if (initialized && engine.busy) handler.post(enginePoke)
    }

    /**
     * Arrête tout ce qui est en vol — transition en attente, platine
     * pré-armée, fondu en cours — et rétablit le plein volume : à utiliser
     * dès que la lecture change de nature (nouveau lancement, pause, arrêt),
     * un fondu ne doit jamais survivre à ce qui le rend caduc.
     * @param gentle le sortant s'efface en 150 ms au lieu d'être coupé net.
     */
    private fun dropTransition(gentle: Boolean = false) {
        if (!initialized) return
        // Les déclencheurs de timeline se reprogramment au prochain
        // morceau / seek / reprise.
        cancelCrossfadeMessages()
        val p = engine.cancelPending() as? Switch
        // Un enchaînement automatique jeté avant d'avoir eu lieu : la fin
        // de ce morceau pourra encore être fondue (reprise après pause).
        if (p != null && !p.fromGesture) crossfadedFrom = null
        engine.stop(gentle)
    }

    /**
     * Avant un geste : la transition en attente est retirée — appliquée
     * directement si c'était un geste (deux « suivant » rapprochés avancent
     * de deux morceaux), jetée si c'était l'enchaînement automatique
     * (l'utilisateur ne l'a pas encore entendue : la rejouer sous son geste
     * faisait sauter un morceau de trop). Un fondu en cours s'achève en
     * douceur (150 ms).
     */
    private fun consumePendingBeforeGesture() {
        val p = engine.cancelPending() as? Switch
        // La platine pré-armée est gardée : un « suivant » pressé dans les
        // dernières secondes vise justement le morceau qu'elle tient. (Si
        // le geste va ailleurs, elle est rechargée, ou vidée au prochain
        // changement de morceau.)
        engine.stop(gentle = true, keepArmed = true)
        if (p != null && p.fromGesture) quickSwitch(p.direct)
    }

    /**
     * Avant de remanier la file : une transition en attente visait un rang
     * de l'ancienne file — un geste est appliqué tout de suite, un
     * enchaînement automatique sera redéclenché sur la file remaniée ; la
     * platine pré-armée est vidée (elle se réarme d'elle-même). Un fondu
     * déjà en cours, lui, n'est pas concerné : la platine sortante ne
     * dépend plus de la file.
     */
    private fun prepareQueueEdit() {
        if (!initialized) return
        val p = engine.cancelPending() as? Switch
        if (p != null) {
            if (p.fromGesture) quickSwitch(p.direct) else crossfadedFrom = null
        }
        engine.disarm()
    }

    /**
     * Saut immédiat, sans fondu croisé : on remonte du silence en un quart
     * de seconde. Assez court pour rester vif, assez long pour couvrir la
     * mise en tampon du morceau d'arrivée — à plein volume, elle
     * s'entendait comme un claquement suivi d'un blanc.
     */
    private fun quickSwitch(go: () -> Unit, fadeMs: Long = DeckEngine.NO_TAIL_FADE_MS) {
        engine.soloFadeIn(fadeMs)
        go()
    }

    /** Remontée après une coupe franche (double appui) : plus courte que
     *  le saut ordinaire — l'utilisateur a demandé « tout de suite ». */
    private const val CUT_FADE_MS = 120L

    /** Micro-fondus de pause et de reprise. */
    private const val PAUSE_FADE_MS = 120L
    private const val RESUME_FADE_MS = 150L

    /** Durée d'un fondu croisé entre deux morceaux (réglage utilisateur). */
    private val CROSSFADE_MS: Long get() = crossfadeSeconds.value * 1_000L

    /**
     * Durées des fondus de GESTE, plus courtes que l'enchaînement de fin :
     * sur « suivant », l'utilisateur attend le morceau demandé et n'a que
     * faire de dix secondes de l'ancien ; sur un déplacement, dix secondes
     * de deux passages du MÊME morceau superposés sonnaient faux. Bornées
     * par le réglage (un fondu de 3 s reste à 3 s).
     */
    private val GESTURE_FADE_MS: Long get() = minOf(CROSSFADE_MS, 2_500L)
    private val SEEK_CROSSFADE_MS: Long get() = minOf(CROSSFADE_MS, 1_500L)

    /**
     * Marge de déclenchement : ouvrir le fichier et remplir son tampon
     * prend un instant, et le fondu ne commence qu'après. Sans cette
     * avance, il déborderait de la fin du morceau et serait raccourci.
     */
    private const val CROSSFADE_LEAD_MS = 2_000L

    /** Attente maximale sur un geste : l'utilisateur ne doit pas patienter. */
    private const val GESTURE_WATCHDOG_MS = 2_500L

    /**
     * Attente maximale sur l'enchaînement automatique de fin de morceau.
     * Personne n'attend, et le fondu est déclenché douze secondes avant la
     * fin : mieux vaut laisser au fichier le temps de s'ouvrir que de
     * renoncer au fondu.
     */
    private const val AUTO_WATCHDOG_MS = 6_000L

    /**
     * Avance du pré-armement de la platine de réserve sur le déclenchement
     * du fondu : l'ouverture du fichier se fait pendant cette marge, et la
     * transition n'a plus rien à attendre. (L'ancien moteur demandait 30 s :
     * il lui fallait le temps d'ALIGNER son second lecteur. Il n'y a plus
     * rien à aligner — il ne reste qu'un fichier à ouvrir.)
     */
    private const val PREARM_AHEAD_MS = 15_000L

    /**
     * Avance du pré-déclenchement de l'enchaînement automatique sur la fin
     * du DERNIER morceau d'un mix : le décompte et la régénération du plan
     * se font pendant que la lecture tourne encore — indispensable pour
     * que l'enchaînement survive écran éteint / appli en arrière-plan.
     */
    private const val AUTO_NEXT_LEAD_MS = 12_000L

    /**
     * En deçà de ce reste, on ne lance plus de fondu de fin : il n'aurait
     * plus le temps d'exister, et l'enchaînement direct du lecteur, sans
     * blanc, vaut mieux. Un déclenchement tardif n'a plus rien de
     * dangereux — le fondu est simplement borné par ce qu'il reste au
     * sortant, et si le morceau se termine avant, la transition est
     * abandonnée sans rien toucher — d'où un plancher bas.
     */
    private const val MIN_AUTO_CROSSFADE_REMAIN_MS = 2_000L

    /**
     * Fin MUSICALE du morceau en cours, dans le repère des positions du
     * lecteur : la fin audible mesurée à l'analyse (`musicEndMs`) plutôt
     * que la durée du fichier — un titre qui se termine par trois secondes
     * de silence encodé ne fond plus « dans le vide », l'entrant arrive
     * sous du son. Retenue seulement si elle est plausible (dans la
     * seconde moitié, à moins de 20 s de la fin) ; sinon la durée [d].
     * Avec « sauter les intros », les positions sont relatives au point
     * de rognage : la fin l'est aussi.
     */
    private fun musicEndFor(d: Long): Long {
        val t = currentTrack.value ?: return d
        val clip = if (skipIntros.value && t.musicStartMs > 1_500L) t.musicStartMs else 0L
        val end = t.musicEndMs - clip
        return if (t.musicEndMs > 0L && end > d / 2 && end < d && d - end <= 20_000L) end
        else d
    }

    /**
     * Tampon PCM de sortie de chaque platine (ms) — sa taille RÉELLE : voir
     * [DeckBufferSize], qui empêche media3 de la multiplier par 8.
     */
    private const val OUTPUT_BUFFER_MS = 2_000L

    /** Sources du lecteur : les WMA sont décodés en natif et servis en WAV
     *  ([com.pulsemix.app.audio.WmaDataSource]), le reste passe tel quel. */
    private fun mediaSources() =
        androidx.media3.exoplayer.source.DefaultMediaSourceFactory(
            com.pulsemix.app.audio.PulseDataSourceFactory(appContext)
        )

    /**
     * Fabrique de renderers avec un tampon audio de 2 s, au lieu des
     * 250-750 ms par défaut de media3. Cette réserve est le temps dont
     * dispose le décodeur quand une autre appli au premier plan accapare
     * le CPU : en dessous, la musique saccadait dès que le téléphone
     * ramait. Le volume (fondus) et la pause s'appliquent sur la SORTIE,
     * pas sur le tampon : ils restent immédiats.
     *
     * Ce tampon a un prix, qu'il faut garder petit : Android ne fait
     * sortir AUCUN son d'une piste tant que son tampon n'a pas été rempli
     * une première fois jusqu'en haut. Deux secondes se remplissent en
     * deux dixièmes de seconde ; les seize secondes que media3 allouait en
     * réalité (×8, voir [DeckBufferSize]) en demandaient une à deux — à
     * chaque lancement, chaque saut, et pour la platine de réserve de
     * chaque transition, qui n'arrivait plus à temps.
     *
     * Les deux platines sont construites à l'identique. La vitesse passe
     * par l'AudioTrack (setPlaybackParams) et non par le ré-échantillonneur
     * logiciel : appliquée par le mélangeur système au son DÉJÀ mis en
     * tampon, elle prend effet en quelques dizaines de ms — le cran de
     * vitesse manuel reste instantané. (L'ancien moteur gardait son second
     * lecteur en vitesse logicielle pour pouvoir MESURER sa position au
     * milliseconde près ; plus aucune position n'est comparée entre les
     * platines.)
     */
    private fun bigBufferRenderers(): DefaultRenderersFactory =
        object : DefaultRenderersFactory(appContext) {
            override fun buildAudioSink(
                context: Context,
                enableFloatOutput: Boolean,
                enableAudioTrackPlaybackParams: Boolean
            ): AudioSink = DefaultAudioSink.Builder(context)
                .setEnableFloatOutput(enableFloatOutput)
                .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                .setAudioTrackBufferSizeProvider(DeckBufferSize(OUTPUT_BUFFER_MS))
                .build()
        }.setEnableAudioTrackPlaybackParams(true)

    /**
     * Vigie des sous-alimentations : le système signale chaque fois qu'un
     * lecteur n'a pas fourni le son à temps — LA mesure objective d'une
     * saccade réellement entendue. Journalisée avec sa source : on sait
     * QUELLE platine a saccadé, et quand.
     */
    private fun underrunWatch(who: String) =
        object : androidx.media3.exoplayer.analytics.AnalyticsListener {
            override fun onAudioUnderrun(
                eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime,
                bufferSize: Int,
                bufferSizeMs: Long,
                elapsedSinceLastFeedMs: Long
            ) {
                transLog(
                    "sous-alimentation audio ($who) : tampon $bufferSizeMs ms, " +
                        "$elapsedSinceLastFeedMs ms sans données"
                )
            }
        }

    // ------------------------------------------- déclencheurs de fin de morceau

    /**
     * Rang du morceau que la lecture enchaînerait d'elle-même à la fin de
     * celui-ci : lui-même en répétition du morceau (sa fin fond dans son
     * propre début), sinon le suivant dans l'ordre de lecture (aléatoire et
     * répétition de la liste compris). [C.INDEX_UNSET] en bout de file.
     */
    private fun autoNextIndex(): Int =
        if (exo.repeatMode == Player.REPEAT_MODE_ONE) exo.currentMediaItemIndex
        else exo.nextMediaItemIndex

    /**
     * Ce qu'il reste à jouer avant la fin MUSICALE du morceau en cours, si
     * un fondu de fin est envisageable ; -1 sinon. Gardes communes au
     * ticker et aux déclencheurs de timeline : fondu activé, lecture en
     * cours, un morceau à enchaîner, aucune transition déjà en vol, ce
     * morceau n'a pas déjà eu son fondu, et il est PLUS LONG que la fenêtre
     * (un titre de 12 s sous un fondu de 10 s partait sinon en fondu dès sa
     * première seconde).
     */
    private fun autoFadeRemainMs(): Long {
        if (!initialized || !crossfade.value || mode.value == PlayerMode.DJ) return -1L
        if (!isPlaying.value) return -1L
        val d = exo.duration
        if (d <= 0L) return -1L
        if (engine.fading || engine.pendingRequest != null) return -1L
        if (currentTrack.value?.uri == crossfadedFrom) return -1L
        if (autoNextIndex() == C.INDEX_UNSET) return -1L
        val end = musicEndFor(d)
        if (end <= CROSSFADE_MS + CROSSFADE_LEAD_MS + 3_000L) return -1L
        return end - exo.currentPosition
    }

    /** Fenêtre de déclenchement du fondu de fin. */
    private fun inFadeWindow(remain: Long): Boolean =
        remain in MIN_AUTO_CROSSFADE_REMAIN_MS..(CROSSFADE_MS + CROSSFADE_LEAD_MS)

    /** Fenêtre de pré-armement, juste avant celle du fondu. */
    private fun inPrearmWindow(remain: Long): Boolean =
        remain in (CROSSFADE_MS + CROSSFADE_LEAD_MS + 1)..
            (CROSSFADE_MS + CROSSFADE_LEAD_MS + PREARM_AHEAD_MS)

    /**
     * Pré-armement : le morceau suivant s'ouvre et se met en tampon sur la
     * platine de réserve dès que la fin approche. À l'heure du fondu, il
     * n'y a plus qu'à la lancer.
     */
    private fun prearmNext() {
        val t = targetAt(autoNextIndex(), 0L) ?: return
        if (engine.armedTarget?.matches(t) == true) return
        if (engine.prearm(t)) {
            transLog(
                "platine de réserve pré-armée : « " +
                    (queueTracks.getOrNull(t.index)?.title ?: "?") + " »"
            )
        }
    }

    /**
     * Déclencheurs ancrés sur la TIMELINE du morceau (PlayerMessage) : le
     * tick de 500 ms vit sur un Handler que l'écran éteint retarde parfois
     * de plusieurs secondes — assez pour manquer la fenêtre du fondu et
     * laisser passer l'enchaînement sec. Un PlayerMessage, lui, est délivré
     * par le thread de lecture quand LA LECTURE atteint la position visée,
     * écran allumé ou non, et son rappel s'exécute sur le thread principal
     * (setLooper). Le ticker reste en filet : les gardes communes
     * ([autoFadeRemainMs]) excluent tout double déclenchement.
     */
    private var prearmMessage: PlayerMessage? = null
    private var fadeMessage: PlayerMessage? = null

    /** Jeton de génération des messages : cancel() est asynchrone vis-à-vis
     *  d'une livraison déjà postée sur le main looper — une livraison
     *  PÉRIMÉE (ancien morceau, ancienne platine, ancien index après
     *  édition de file, seek) pouvait encore passer les gardes et
     *  déclencher un fondu en plein milieu d'un morceau. Chaque
     *  (re)programmation invalide tout ce qui la précède. */
    private var crossfadeMsgGen = 0

    private fun cancelCrossfadeMessages() {
        crossfadeMsgGen++
        try {
            prearmMessage?.cancel()
        } catch (_: Exception) {
        }
        try {
            fadeMessage?.cancel()
        } catch (_: Exception) {
        }
        prearmMessage = null
        fadeMessage = null
    }

    /**
     * (Re)programme les deux déclencheurs du morceau COURANT, sur la platine
     * active : pré-armement de la réserve, puis départ du fondu. Appelé à
     * chaque changement de morceau ou de platine, quand la durée devient
     * connue (READY / timeline — elle est TIME_UNSET au tout début), et
     * après un seek : un message consommé (deleteAfterDelivery) ne se
     * redélivre pas après un retour en arrière, et un saut en avant
     * PAR-DESSUS le point ne le délivre pas non plus — on repart donc sur
     * des messages neufs. Les CONDITIONS de tir sont réévaluées à la
     * livraison, pas ici : entre la programmation et la fin du morceau,
     * tout peut changer.
     */
    private fun scheduleCrossfadeMessages() {
        cancelCrossfadeMessages()
        if (!initialized) return
        if (!crossfade.value || mode.value == PlayerMode.DJ) return
        // Mêmes exigences que le ticker : durée connue (TIME_UNSET est
        // négatif), morceau plus long que la fenêtre, un suivant à
        // enchaîner.
        val d = exo.duration
        // Fin MUSICALE (musicEndFor) : le fondu vise la fin audible, pas le
        // silence encodé qui peut la suivre.
        val end = musicEndFor(d)
        if (end <= CROSSFADE_MS + CROSSFADE_LEAD_MS + 3_000L) return
        if (autoNextIndex() == C.INDEX_UNSET) return
        val index = exo.currentMediaItemIndex
        val fadeAt = end - CROSSFADE_MS - CROSSFADE_LEAD_MS
        val prearmAt = (fadeAt - PREARM_AHEAD_MS / 2).coerceAtLeast(0L)
        val gen = crossfadeMsgGen
        prearmMessage = try {
            exo.createMessage { _, _ -> onPrearmPositionReached(gen) }
                .setPosition(index, prearmAt)
                .setLooper(Looper.getMainLooper())
                .setDeleteAfterDelivery(true)
                .also { it.send() }
        } catch (_: Exception) {
            null
        }
        fadeMessage = try {
            exo.createMessage { _, _ -> onCrossfadePositionReached(gen) }
                .setPosition(index, fadeAt)
                .setLooper(Looper.getMainLooper())
                .setDeleteAfterDelivery(true)
                .also { it.send() }
        } catch (_: Exception) {
            null
        }
        // Atterrissage DIRECT dans la fenêtre (un geste pose la lecture à
        // moins de 12 s de la fin, morceau court…) : un message positionné
        // DERRIÈRE la position courante ne se délivre jamais — la lecture
        // ne repasse pas par ce point. Ce qui est déjà dépassé se tire tout
        // de suite (les rappels revérifient toutes les gardes).
        val pos = exo.currentPosition
        if (pos >= prearmAt) handler.post { onPrearmPositionReached(gen) }
        if (pos >= fadeAt) handler.post { onCrossfadePositionReached(gen) }
    }

    /** Point de pré-armement atteint : mêmes gardes que le ticker, fenêtre
     *  COMPLÈTE comprise (plancher ET plafond) — une livraison périmée qui
     *  tomberait loin de la fin ne doit rien déclencher. */
    private fun onPrearmPositionReached(gen: Int) {
        if (gen != crossfadeMsgGen) return
        if (inPrearmWindow(autoFadeRemainMs())) prearmNext()
    }

    /** Point de départ du fondu atteint : mêmes gardes que le ticker —
     *  fenêtre COMPLÈTE (plancher « trop tard » ET plafond « pas trop
     *  tôt ») : sans plafond, une livraison périmée déclenchait un fondu en
     *  plein milieu du morceau. */
    private fun onCrossfadePositionReached(gen: Int) {
        if (gen != crossfadeMsgGen) return
        val remain = autoFadeRemainMs()
        if (!inFadeWindow(remain)) return
        val d = exo.duration
        val end = musicEndFor(d)
        transLog(
            "fondu déclenché (message), reste $remain ms" +
                (if (end != d) " (fin musicale, ${d - end} ms de silence évités)" else "")
        )
        crossfadeToNext()
    }

    /**
     * Déplacement demandé à la barre de progression, une fois le doigt
     * relâché. On n'y saute pas sèchement : le passage qu'on quitte
     * continue sur sa platine pendant que l'endroit visé démarre sur
     * l'autre, et les deux se croisent. En DJ, c'est le moteur qui s'en
     * charge — il rouvre le morceau à l'endroit visé et y fait une vraie
     * transition.
     */
    fun seekToFractionSmooth(f: Float) {
        endAlarmAudioOnGesture("déplacement")
        val frac = f.coerceIn(0f, 1f)
        if (mode.value == PlayerMode.DJ) {
            // Moteur arrêté : la demande ne serait jamais consommée, et
            // l'UI affichait la position « voulue » pendant 20 s avant de
            // retomber — le geste semblait pris puis annulé.
            if (djEngineStoppedAndSay()) return
            mixer.requestSeek(frac)
            return
        }
        // Repositionnement explicite : le fondu de fin redevient possible
        crossfadedFrom = null
        // Geste : tout ce qui attendait est réglé d'abord, puis la cible est
        // arrêtée en absolu (morceau + position) — la barre visait CE
        // morceau, pas celui où la file serait rendue au moment d'échanger.
        consumePendingBeforeGesture()
        val d = exo.duration
        if (d <= 0) return
        val target = (d * frac).toLong()
        val targetIndex = exo.currentMediaItemIndex
        // À L'ARRÊT, il n'y a aucun son à prolonger : lancer une platine
        // ferait sonner l'appareil en pleine pause — on se replace en
        // silence, comme les boutons suivant/précédent le font déjà.
        val t = if (crossfade.value && isPlaying.value && currentTrack.value != null)
            targetAt(targetIndex, target) else null
        if (t == null) {
            exo.seekTo(targetIndex, target)
            persistState()
            return
        }
        engine.request(
            Switch(
                t, SEEK_CROSSFADE_MS, bassSwap = false, fromGesture = true,
                watchdogMs = GESTURE_WATCHDOG_MS,
                direct = {
                    exo.seekTo(targetIndex, target)
                    scheduleHousekeeping()
                },
                newPlay = false
            )
        )
    }

    /**
     * Fondu croisé vers le morceau suivant (fin de morceau) : il démarre
     * sur la platine de réserve — déjà chargée par le pré-armement — et les
     * rôles s'échangent dès qu'il sort du son. Le morceau en cours, lui,
     * finit sur sa platine sans avoir été touché.
     */
    private fun crossfadeToNext() {
        val t = targetAt(autoNextIndex(), 0L) ?: return
        // Une seule fois par lecture du morceau
        crossfadedFrom = currentTrack.value?.uri
        engine.request(
            Switch(
                t, CROSSFADE_MS, bassSwap = true, fromGesture = false,
                watchdogMs = AUTO_WATCHDOG_MS,
                direct = {},
                newPlay = true,
                fromIndex = exo.currentMediaItemIndex
            )
        )
    }

    // -------------------------------------------------- volume / EQ / sommeil

    /** Gain de normalisation (atténue les morceaux masterisés fort). */
    private fun normGain(t: Track?): Float {
        if (!normalizeVolume.value) return 1f
        t ?: return 1f
        // Gain MESURÉ à l'analyse (RMS global → dB, voir gainDbFor) : plus
        // juste que l'approximation par energyMean. Seuls les morceaux
        // passés par l'analyse récente le portent (gainDb != 0) ; les
        // autres restent sur la formule historique ci-dessous.
        if (t.gainDb != 0f) {
            return com.pulsemix.app.analysis.AudioAnalyzer.gainFactor(t.gainDb)
                .coerceIn(0.3f, 1.2f)
        }
        val e = t.energyMean
        if (e <= 0.01f) return 1f
        return (0.18f / e).coerceIn(0.45f, 1f)
    }

    private fun applyVolume() {
        // Minuterie de sommeil : fondu sur les 30 dernières secondes
        val rem = sleepRemainingMs.value
        val sleep = if (rem != null && rem < 30_000L)
            (rem / 30_000f).coerceIn(0f, 1f) else 1f
        if (mode.value == PlayerMode.DJ) {
            // ExoPlayer joue la piste silencieuse à 0 : c'est le volume
            // maître du moteur qui porte le fondu de sommeil — sans lui,
            // la pause tombait sans les 30 s de descente promises.
            mixer.setMasterVolume(sleep)
            return
        }
        // Normalisation × sommeil × gain de fondu de la platine active
        // (qui s'applique par-dessus tout le reste). Une platine sortante
        // garde le niveau qu'elle avait à l'échange, multiplié par son
        // propre fondu (ExoDeck.setOutGain).
        val v = normGain(currentTrack.value) * sleep * engine.mainGain
        exo.volume = v.coerceIn(0f, 1f)
    }

    fun setNormalizeVolume(enabled: Boolean) {
        normalizeVolume.value = enabled
        appContext.getSharedPreferences("settings", Context.MODE_PRIVATE)
            .edit().putBoolean("normalizeVolume", enabled).apply()
        applyVolume()
    }

    /** minutes = null pour annuler. */
    fun setSleepTimer(minutes: Int?) {
        if (minutes == null) {
            sleepDeadline = 0L
            sleepRemainingMs.value = null
        } else {
            sleepDeadline = System.currentTimeMillis() + minutes * 60_000L
            sleepRemainingMs.value = minutes * 60_000L
        }
        applyVolume()
        ensureTicker()
    }

    fun setEq(bass: Float, mid: Float, treble: Float) {
        eqBands.value = Triple(bass, mid, treble)
        appContext.getSharedPreferences("settings", Context.MODE_PRIVATE).edit()
            .putFloat("eqBass", bass)
            .putFloat("eqMid", mid)
            .putFloat("eqTreble", treble)
            .apply()
        applyDecksEq()
        applyEqTo(eqDj)
    }

    /**
     * Applique le réglage courant aux égaliseurs des deux platines.
     *
     * Tant que le fondu croisé est activé, ils restent EN SERVICE même à
     * plat : l'échange de basses d'un fondu doit pouvoir agir sans qu'un
     * effet soit mis en service ou hors service sur une platine qui
     * s'entend (cela pouvait cliquer). Fondu désactivé, un égaliseur à plat
     * est simplement coupé, comme avant.
     */
    private fun applyDecksEq() {
        if (!initialized) return
        for (d in decks) applyDeckEq(d)
    }

    private fun applyDeckEq(deck: ExoDeck) {
        applyEqTo(
            deck.eq, includeFilter = true,
            fadeCut = deck.bassCutDb.toFloat(), keepEnabled = crossfade.value
        )
    }

    /**
     * Répartit graves/médiums/aigus sur les bandes de l'égaliseur système.
     * includeFilter : approxime le filtre DJ (passe-haut/passe-bas par crans)
     * en creusant les bandes — utilisé pour les platines ExoPlayer seulement,
     * le moteur DJ ayant son vrai filtre balayé.
     * fadeCut : coupe des graves (dB ≤ 0) de l'échange de basses d'un fondu.
     * keepEnabled : laisser l'effet en service même à plat.
     */
    private fun applyEqTo(
        eq: android.media.audiofx.Equalizer?,
        includeFilter: Boolean = false,
        fadeCut: Float = 0f,
        keepEnabled: Boolean = false
    ) {
        eq ?: return
        try {
            val (bass, mid, treble) = eqBands.value
            val fl = if (includeFilter) filterLevel.value else 0
            var bassAdj = 0f
            var midAdj = 0f
            var trebAdj = 0f
            if (fl > 0) { // passe-haut : couper les graves, puis les médiums
                bassAdj = -10f * fl
                midAdj = -6f * (fl - 1).coerceAtLeast(0)
            } else if (fl < 0) { // passe-bas : couper les aigus, puis les médiums
                trebAdj = -10f * -fl
                midAdj = -6f * (-fl - 1).coerceAtLeast(0)
            }
            eq.enabled = keepEnabled || bass != 0f || mid != 0f || treble != 0f ||
                bassBoostExtraDb != 0f || trebleExtraDb != 0f || fl != 0 ||
                fadeCut != 0f
            val range = eq.bandLevelRange
            for (i in 0 until eq.numberOfBands) {
                val centerHz = eq.getCenterFreq(i.toShort()) / 1000
                val db = when {
                    centerHz < 250 -> bass + bassBoostExtraDb + bassAdj + fadeCut
                    centerHz < 4000 -> mid + midAdj
                    else -> treble + trebleExtraDb + trebAdj
                }
                val level = (db * 100).toInt()
                    .coerceIn(range[0].toInt(), range[1].toInt())
                eq.setBandLevel(i.toShort(), level.toShort())
            }
        } catch (_: Exception) {
        }
    }

    // ----------------------------------------------------- file & pré-écoute

    /** Pré-écoute du « meilleur passage » d'un morceau. */
    fun playPreview(t: Track) {
        resetAutoNextForLaunch()
        mixSpec = null
        dropTransition()
        stopDjIfNeeded()
        mode.value = PlayerMode.NORMAL
        clearPlanState()
        queueTracks = listOf(t)
        val end = if (t.durationMs > 0) minOf(t.durationMs, t.bestStartMs + t.segmentMs)
        else t.bestStartMs + t.segmentMs
        val item = MediaItem.Builder()
            .setUri(t.uri)
            .setMediaId(t.uri)
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle("${t.title} (meilleur passage)")
                    .setArtist(t.artist.ifBlank { null })
                    .build()
            )
            .setClippingConfiguration(
                MediaItem.ClippingConfiguration.Builder()
                    .setStartPositionMs(t.bestStartMs)
                    .setEndPositionMs(end)
                    .build()
            )
            .build()
        exo.setMediaItem(item)
        exo.repeatMode = Player.REPEAT_MODE_OFF
        exo.prepare()
        exo.play()
        startService()
        updateFromExo()
    }

    /** Retire un élément de la file en cours (édition type playlist). */
    fun removeFromQueue(index: Int) {
        if (mode.value == PlayerMode.DJ) return
        if (index < 0 || index >= queueTracks.size) return
        // Dernier morceau retiré : c'est vider la file (sinon le lecteur
        // tombait en fin de file et, en Mix, enchaînait un mix tout neuf).
        if (queueTracks.size == 1) {
            clearQueue()
            return
        }
        // Les rangs vont glisser : ce qui attendait est réglé d'abord
        prepareQueueEdit()
        // Le morceau en cours s'en va : un fondu en vol y menait — caduc.
        if (index == exo.currentMediaItemIndex) dropTransition()
        queueTracks = queueTracks.toMutableList().also { it.removeAt(index) }
        if (index < exo.mediaItemCount) exo.removeMediaItem(index)
        phaseStartIndices = phaseStartIndices.map { if (it > index) it - 1 else it }
        updateFromExo()
        persistState()
    }

    /** Retire plusieurs éléments de la file (sélection multiple). Du plus
     *  grand rang au plus petit : chaque retrait ne décale pas les suivants. */
    fun removeFromQueue(indices: Collection<Int>) {
        if (mode.value == PlayerMode.DJ) return
        val valid = indices.filter { it in queueTracks.indices }.distinct()
        if (valid.isEmpty()) return
        if (valid.size >= queueTracks.size) {
            clearQueue()
            return
        }
        for (i in valid.sortedDescending()) removeFromQueue(i)
    }

    /** Vide la file en cours : lecture arrêtée, plus rien de programmé. */
    fun clearQueue() {
        if (!initialized) return
        resetAutoNextForLaunch()
        dropTransition()
        stopPlayback()
        mixSpec = null
        mode.value = PlayerMode.NORMAL
        clearPlanState()
        phaseStartIndices = emptyList()
        queueTracks = emptyList()
        try {
            exo.clearMediaItems()
        } catch (_: Exception) {
        }
        currentIndex.value = -1
        currentTrack.value = null
        nextTrack.value = null
        persistState()
    }

    /** Déplace un élément de la file (édition type playlist). */
    fun moveQueueItem(from: Int, to: Int) {
        if (mode.value == PlayerMode.DJ) return
        if (from == to || from !in queueTracks.indices || to !in queueTracks.indices) return
        prepareQueueEdit()
        queueTracks = queueTracks.toMutableList().also {
            val t = it.removeAt(from)
            it.add(to, t)
        }
        if (from < exo.mediaItemCount && to < exo.mediaItemCount) {
            exo.moveMediaItem(from, to)
        }
        shiftPhaseStartsForMove(from, to)
        updateFromExo()
        persistState()
    }

    /**
     * Bornes des phases d'un mix après déplacement d'un morceau [from] →
     * [to]. La formule vit dans [QueueMath] (pur, testé en JVM) : ici on
     * ne fait que l'appliquer à l'état courant.
     */
    private fun shiftPhaseStartsForMove(from: Int, to: Int) {
        if (phaseStartIndices.isEmpty()) return
        phaseStartIndices = QueueMath.shiftPhaseStartsForMove(
            phaseStartIndices, from, to, queueTracks.size
        )
    }

    /**
     * Programme [track] juste après le morceau en cours (lecture normale
     * et mix). S'il figure déjà dans la file, il y est DÉPLACÉ plutôt que
     * dupliqué — la file affiche chaque chanson une seule fois. Sans
     * lecture en cours, le morceau est simplement lancé.
     */
    fun playNext(track: Track) {
        if (mode.value == PlayerMode.DJ) return // le moteur DJ tient son plan
        if (!initialized || exo.mediaItemCount == 0 || queueTracks.isEmpty()) {
            playNormal(listOf(track))
            return
        }
        // Comme les autres gestes qui remanient la file : une transition
        // en attente ou une platine pré-armée visait un rang de l'ancienne
        // file — laisser le déclencheur en réarmer une propre sur la file
        // remaniée.
        prepareQueueEdit()
        crossfadedFrom = null
        val cur = exo.currentMediaItemIndex.coerceAtLeast(0)
        val existing = queueTracks.indexOfFirst { it.uri == track.uri }
        val oldOrder = shuffleOrderBeforeEdit()
        val target: Int
        if (existing >= 0) {
            if (existing == cur) return // déjà en train de jouer
            // Après retrait, l'index du morceau en cours a pu glisser :
            // la place « juste après lui » n'est pas la même selon le sens.
            target = if (existing < cur) cur else cur + 1
            if (existing != target) {
                queueTracks = queueTracks.toMutableList().also {
                    val t = it.removeAt(existing)
                    it.add(target, t)
                }
                exo.moveMediaItem(existing, target)
                shiftPhaseStartsForMove(existing, target)
            }
        } else {
            target = (cur + 1).coerceAtMost(queueTracks.size)
            queueTracks = queueTracks.toMutableList().also { it.add(target, track) }
            exo.addMediaItem(target, mediaItem(track))
            // Le morceau inséré rejoint la phase du morceau en cours : les
            // phases qui commençaient à cet endroit ou après reculent.
            phaseStartIndices = phaseStartIndices.map { s ->
                if (s >= target) s + 1 else s
            }
        }
        applyPlayNextOrder(
            oldOrder, cur, if (existing >= 0) setOf(existing) else emptySet(), target, 1
        )
        updateFromExo()
        persistState()
    }

    /** Ordre aléatoire à relever AVANT de remanier la file ; null hors aléatoire. */
    private fun shuffleOrderBeforeEdit(): List<Int>? {
        if (!exo.shuffleModeEnabled) return null
        return shuffleOrderOf(exo)?.toList()?.takeIf { it.size == queueTracks.size }
            // Ordre illisible : on en tire un neuf, morceau en cours en tête
            ?: QueueMath.freshShuffle(
                queueTracks.size, exo.currentMediaItemIndex.coerceAtLeast(0)
            )
    }

    /**
     * En aléatoire, « lire ensuite » passe juste après le morceau en cours
     * et le RESTE garde son ordre : rebrasser le reste perdait au hasard
     * les morceaux programmés juste avant — ils suivent désormais le
     * dernier ajouté. Paramètres : voir [QueueMath.playNextOrder].
     */
    private fun applyPlayNextOrder(
        oldOrder: List<Int>?, cur: Int, removed: Set<Int>, target: Int, count: Int
    ) {
        oldOrder ?: return
        applyShuffleOrder(QueueMath.playNextOrder(oldOrder, cur, removed, target, count))
    }

    /**
     * « Lire ensuite » de PLUSIEURS morceaux : ils passent juste après le
     * morceau en cours, dans l'ordre donné, en un seul bloc. Les insérer un
     * par un (à l'envers) se trompait d'ordre : file vide (le dernier
     * partait en premier) et aléatoire (seul le premier restait « suivant »).
     */
    fun playNext(tracks: List<Track>) {
        if (mode.value == PlayerMode.DJ) {
            // Rien ne se passait, sans un mot
            launchMessage.value = "Mode DJ : « Lire ensuite » n'est pas disponible, le set suit son plan."
            return
        }
        val list = tracks.distinctBy { it.uri }
        if (list.isEmpty()) return
        if (list.size == 1) {
            playNext(list[0])
            return
        }
        if (!initialized || exo.mediaItemCount == 0 || queueTracks.isEmpty()) {
            playNormal(list)
            return
        }
        prepareQueueEdit()
        crossfadedFrom = null
        val curUri = queueTracks.getOrNull(exo.currentMediaItemIndex)?.uri
        val block = list.filter { it.uri != curUri }
        if (block.isEmpty()) return
        // Occurrences déjà dans la file (hors morceau en cours) : retirées,
        // elles reviennent dans le bloc
        val uris = block.map { it.uri }.toHashSet()
        val cur0 = exo.currentMediaItemIndex
        val oldOrder = shuffleOrderBeforeEdit()
        val removed = queueTracks.indices
            .filter { it != cur0 && queueTracks[it].uri in uris }.toSet()
        for (i in queueTracks.indices.reversed()) {
            if (i !in removed) continue
            queueTracks = queueTracks.toMutableList().also { it.removeAt(i) }
            if (i < exo.mediaItemCount) exo.removeMediaItem(i)
            phaseStartIndices = phaseStartIndices.map { if (it > i) it - 1 else it }
        }
        val cur = exo.currentMediaItemIndex.coerceAtLeast(0)
        val target = (cur + 1).coerceAtMost(queueTracks.size)
        val n = block.size
        queueTracks = queueTracks.toMutableList().also { it.addAll(target, block) }
        exo.addMediaItems(target, block.map { mediaItem(it) })
        phaseStartIndices = phaseStartIndices.map { s -> if (s >= target) s + n else s }
        applyPlayNextOrder(oldOrder, cur0, removed, target, n)
        updateFromExo()
        persistState()
    }

    /** Saute directement à un élément de la file. */
    fun playQueueItem(index: Int) {
        if (mode.value == PlayerMode.DJ) return
        if (index < 0 || index >= exo.mediaItemCount) return
        // Choisir un morceau dans la file rend caduc tout ce qui attendait :
        // sans cette purge, une transition déjà en préparation s'appliquait
        // PAR-DESSUS ce choix quelques dixièmes de seconde plus tard, et la
        // lecture repartait ailleurs.
        dropTransition()
        crossfadedFrom = null
        exo.seekTo(index, 0)
        exo.play()
    }

    /**
     * Saut vers un autre élément de la file demandé par la SESSION média
     * (liste affichée par la voiture, le système) : comme [playQueueItem],
     * tout ce qui attendait est purgé d'abord — sinon une transition en
     * préparation s'appliquait par-dessus ce choix. Ne lance pas la
     * lecture : la session le demande à part.
     */
    internal fun seekFromSession(index: Int, positionMs: Long) {
        if (!initialized) return
        if (index < 0 || index >= exo.mediaItemCount) return
        dropTransition()
        crossfadedFrom = null
        exo.seekTo(index, positionMs)
    }

    /** Retire un morceau supprimé de la file en cours (hors mode DJ). */
    fun onTrackDeleted(uri: String) {
        if (mode.value == PlayerMode.DJ) return // le moteur sautera le fichier
        // TOUTES ses occurrences (un même titre peut figurer deux fois) :
        // un fichier effacé resté dans la file arrêtait la lecture en route.
        val hits = queueTracks.indices.filter { queueTracks[it].uri == uri }
        if (hits.isEmpty()) return
        if (hits.size >= queueTracks.size) {
            clearQueue()
            return
        }
        prepareQueueEdit()
        if (exo.currentMediaItemIndex in hits) dropTransition()
        for (idx in hits.reversed()) {
            queueTracks = queueTracks.toMutableList().also { it.removeAt(idx) }
            if (idx < exo.mediaItemCount) exo.removeMediaItem(idx)
            phaseStartIndices = phaseStartIndices.map { if (it > idx) it - 1 else it }
        }
        updateFromExo()
        persistState()
    }

    fun setSkipIntros(enabled: Boolean) {
        skipIntros.value = enabled
        appContext.getSharedPreferences("settings", Context.MODE_PRIVATE)
            .edit().putBoolean("skipIntros", enabled).apply()
    }

    fun setShuffle(enabled: Boolean) {
        shuffle.value = enabled
        if (mode.value == PlayerMode.NORMAL || mode.value == PlayerMode.DOUCE) {
            // Le « morceau suivant » change : ce qui le visait est réglé
            prepareQueueEdit()
            exo.shuffleModeEnabled = enabled
            // L'aléatoire part du morceau en cours : sans cela il tombait
            // au milieu de la permutation, et la file affichait comme
            // « déjà joués » des morceaux jamais entendus.
            if (enabled && exo.mediaItemCount > 0) {
                val cur = exo.currentMediaItemIndex.coerceAtLeast(0)
                applyShuffleOrder(QueueMath.freshShuffle(exo.mediaItemCount, cur))
            }
            // Retour à l'ordre de la file : elle repart elle aussi du
            // morceau en cours, sinon il reprenait son rang d'origine,
            // derrière des morceaux jamais entendus.
            val cur = exo.currentMediaItemIndex
            val n = exo.mediaItemCount
            if (!enabled && cur in 1 until n && n == queueTracks.size) {
                queueTracks = QueueMath.startingFrom(queueTracks, cur)
                exo.moveMediaItems(0, cur, n - cur)
            }
            updateFromExo()
        }
        persistState()
    }

    /**
     * Répétition en lecture normale : 0 = aucune, 1 = la liste en boucle,
     * 2 = le morceau en boucle. Le bouton fait le tour des trois.
     */
    val repeatMode = MutableStateFlow(0)

    fun cycleRepeat() {
        repeatMode.value = (repeatMode.value + 1) % 3
        appContext.getSharedPreferences("settings", Context.MODE_PRIVATE)
            .edit().putInt("repeatMode", repeatMode.value).apply()
        applyRepeat()
    }

    /** Traduit le réglage vers ExoPlayer — hors mix et DJ, qui n'en ont pas. */
    private fun applyRepeat() {
        if (mode.value != PlayerMode.NORMAL && mode.value != PlayerMode.DOUCE) return
        // Le « morceau suivant » change : ce qui le visait est réglé
        prepareQueueEdit()
        exo.repeatMode = when (repeatMode.value) {
            1 -> Player.REPEAT_MODE_ALL
            2 -> Player.REPEAT_MODE_ONE
            else -> Player.REPEAT_MODE_OFF
        }
    }

    // ------------------------------------------------- reprise après arrêt

    /**
     * Sauvegarde d'état et rafraîchissement des widgets, remis à dans un
     * instant et fusionnés s'ils se répètent. Ce travail — photographier le
     * plan complet, construire les RemoteViews — tombait sur le thread
     * principal à l'instant exact des bascules de lecture, précisément là où
     * chaque milliseconde compte pour l'oreille. Rien n'exige qu'il soit
     * fait à la milliseconde : 600 ms plus tard, la bascule est passée.
     */
    private var housekeepingPending = false
    private fun scheduleHousekeeping() {
        if (housekeepingPending) return
        housekeepingPending = true
        handler.postDelayed({
            housekeepingPending = false
            persistState()
            notifyWidgets()
        }, 600L)
    }

    /**
     * Photographie l'état courant (sur le thread principal, ExoPlayer oblige)
     * puis l'écrit sur disque en arrière-plan.
     */
    private fun persistState() {
        if (!initialized) return
        lastSaveMs = System.currentTimeMillis()
        val m = mode.value
        val p = plan
        val state: PlaybackState? = when (m) {
            PlayerMode.NORMAL, PlayerMode.DOUCE -> {
                if (queueTracks.isEmpty()) null
                else PlaybackState(
                    mode = m.name,
                    queueUris = queueTracks.map { it.uri },
                    currentIndex = exo.currentMediaItemIndex,
                    positionMs = exo.currentPosition.coerceAtLeast(0L),
                    shuffle = shuffle.value,
                    playOrder = if (exo.shuffleModeEnabled)
                        shuffleOrderOf(exo)?.toList().orEmpty() else emptyList()
                )
            }
            PlayerMode.MIX -> p?.let {
                // La file VIVANTE, découpée par les bornes de phases — pas
                // le plan d'origine : morceaux programmés « juste après »,
                // réordonnés ou retirés doivent survivre à la reprise,
                // sinon l'index sauvegardé retombe sur la mauvaise chanson.
                val starts = phaseStartIndices
                val phaseUris = it.phases.indices.map { i ->
                    val s = (starts.getOrNull(i) ?: 0)
                        .coerceIn(0, queueTracks.size)
                    val e = (starts.getOrNull(i + 1) ?: queueTracks.size)
                        .coerceIn(s, queueTracks.size)
                    queueTracks.subList(s, e).map { t -> t.uri }
                }
                PlaybackState(
                    mode = m.name,
                    planId = it.id,
                    planName = it.name,
                    planDescription = it.description,
                    phaseNames = it.phases.map { ph -> ph.name },
                    phaseMoods = it.phases.map { ph -> ph.mood.name },
                    phaseUris = phaseUris,
                    currentIndex = exo.currentMediaItemIndex,
                    positionMs = exo.currentPosition.coerceAtLeast(0L),
                    currentPhase = currentPhase.value.coerceAtLeast(0),
                    shuffle = shuffle.value
                )
            }
            PlayerMode.DJ -> p?.let {
                PlaybackState(
                    mode = m.name,
                    planId = it.id,
                    planName = it.name,
                    planDescription = it.description,
                    phaseNames = it.phases.map { ph -> ph.name },
                    phaseMoods = it.phases.map { ph -> ph.mood.name },
                    phaseUris = it.phases.map { ph -> ph.tracks.map { t -> t.uri } },
                    currentPhase = currentPhase.value.coerceAtLeast(0)
                )
            }
        }
        ioScope.launch(stateWriter) {
            if (state != null) {
                stateStore.save(state)
                // Le mini-fichier de position est réaligné sur l'instantané
                // frais : sans ça, une position périmée (écrite avant un
                // seek ou un remaniement de file) survivait avec un index
                // par hasard concordant et gagnait à la reprise.
                stateStore.savePosition(state.currentIndex, state.positionMs)
            } else {
                stateStore.clear()
            }
        }
    }

    /**
     * Tick périodique : n'écrit QUE {index, position} dans un mini-fichier
     * séparé (voir PlaybackStateStore). L'instantané complet reste celui
     * de la dernière modification de structure ; restore() applique cette
     * position par-dessus si les index concordent toujours.
     */
    private fun persistPositionOnly() {
        if (!initialized) return
        lastSaveMs = System.currentTimeMillis()
        // En DJ, ExoPlayer boucle sur la piste silencieuse : sa position
        // ne veut rien dire, et la reprise DJ repart au début de phase.
        if (mode.value == PlayerMode.DJ) return
        val idx = exo.currentMediaItemIndex
        val pos = exo.currentPosition.coerceAtLeast(0L)
        ioScope.launch(stateWriter) { stateStore.savePosition(idx, pos) }
    }

    /** Restaure la dernière session dès que library.json est chargé. */
    fun scheduleRestore(store: TrackStore) {
        ioScope.launch {
            store.loaded.first { it }
            val saved = stateStore.load() ?: return@launch
            // Position du dernier tick (mini-fichier séparé) : plus fraîche
            // que celle de l'instantané complet, elle prime — mais seulement
            // si la file n'a pas bougé depuis (même index), sinon elle
            // viserait un autre morceau.
            val tick = stateStore.loadPosition()
            val merged = if (tick != null && tick.first == saved.currentIndex)
                saved.copy(positionMs = tick.second.coerceAtLeast(0L))
            else saved
            handler.post { restore(merged, store) }
        }
    }

    private fun restore(saved: PlaybackState, store: TrackStore) {
        if (!initialized) return
        // L'utilisateur a déjà lancé quelque chose : ne rien écraser.
        if (exo.mediaItemCount > 0 || mixer.isRunning) return
        val byUri = store.tracks.value.associateBy { it.uri }
        when (saved.mode) {
            PlayerMode.NORMAL.name, PlayerMode.DOUCE.name -> {
                // Rangs d'avant des morceaux toujours présents : ceux qui
                // ont quitté la bibliothèque décalent tous les suivants
                val kept = saved.queueUris.indices.filter { saved.queueUris[it] in byUri }
                val list = kept.mapNotNull { byUri[saved.queueUris[it]] }
                if (list.isEmpty()) return
                mode.value = PlayerMode.valueOf(saved.mode)
                clearPlanState()
                queueTracks = list
                shuffle.value = saved.shuffle
                val found = kept.indexOf(saved.currentIndex)
                // Morceau en cours disparu : son suivant dans la file,
                // depuis le début
                val idx = if (found >= 0) found
                else kept.indexOfFirst { it > saved.currentIndex }
                    .let { if (it >= 0) it else list.size - 1 }
                exo.setMediaItems(
                    list.map { mediaItem(it) }, idx,
                    if (found >= 0) saved.positionMs.coerceAtLeast(0L) else 0L
                )
                // Le MÊME ordre aléatoire qu'avant la fermeture : un ordre
                // retiré au sort plaçait le morceau en cours n'importe où
                // (« 1623e » après trois chansons) et faisait repasser des
                // titres déjà joués. Ancienne sauvegarde sans ordre : un
                // neuf, qui part du morceau en cours. Douce se lance hors
                // aléatoire : sans ordre sauvegardé, elle y reste.
                val order = QueueMath.restoreOrder(saved.playOrder, kept)
                val shuffled = saved.shuffle &&
                    (order != null || saved.mode == PlayerMode.NORMAL.name)
                if (shuffled) {
                    applyShuffleOrder(order ?: QueueMath.freshShuffle(list.size, idx))
                }
                exo.shuffleModeEnabled = shuffled
                applyRepeat()
                exo.volume = 1f
                exo.playWhenReady = false
                exo.prepare()
                updateFromExo()
            }
            PlayerMode.MIX.name -> {
                val restored = rebuildPlan(saved, byUri) ?: return
                mode.value = PlayerMode.MIX
                plan = restored
                planName.value = restored.name
                phaseNames.value = restored.phases.map { it.name }

                val flat = ArrayList<Track>()
                val starts = ArrayList<Int>()
                for (phase in restored.phases) {
                    starts.add(flat.size)
                    flat.addAll(phase.tracks)
                }
                phaseStartIndices = starts
                queueTracks = flat
                if (flat.isEmpty()) return
                val idx = saved.currentIndex.coerceIn(0, flat.size - 1)
                exo.setMediaItems(
                    flat.map { mediaItem(it) }, idx, saved.positionMs.coerceAtLeast(0L)
                )
                exo.shuffleModeEnabled = false
                exo.repeatMode = Player.REPEAT_MODE_OFF
                exo.volume = 1f
                exo.playWhenReady = false
                exo.prepare()
                updateFromExo()
            }
            PlayerMode.DJ.name -> {
                val restored = rebuildPlan(saved, byUri) ?: return
                mode.value = PlayerMode.DJ
                plan = restored
                planName.value = restored.name + " (DJ)"
                phaseNames.value = restored.phases.map { it.name }
                val phase = saved.currentPhase.coerceIn(0, restored.phases.size - 1)
                currentPhase.value = phase
                currentTrack.value = restored.phases[phase].tracks.firstOrNull()
                nextTrack.value = currentTrack.value?.let { djNextAfter(it.uri) }
                queueTracks = restored.phases.flatMap { it.tracks }
                currentIndex.value = currentTrack.value?.let { cur ->
                    queueTracks.indexOfFirst { it.uri == cur.uri }
                } ?: -1
                // Le moteur DJ repartira au début de cette phase au prochain play
                // (voir togglePlayPause) : pas de lecture surprise au démarrage.
            }
        }
    }

    private fun rebuildPlan(
        saved: PlaybackState,
        byUri: Map<String, Track>
    ): MixEngine.MixPlan? {
        val phases = ArrayList<MixEngine.Phase>()
        for (i in saved.phaseNames.indices) {
            val tracks = saved.phaseUris.getOrElse(i) { emptyList() }
                .mapNotNull { byUri[it] }
            if (tracks.isNotEmpty()) {
                val mood = saved.phaseMoods.getOrNull(i)?.let { m ->
                    com.pulsemix.app.mix.Passages.Mood.entries.firstOrNull { it.name == m }
                } ?: com.pulsemix.app.mix.Passages.Mood.FORT
                phases.add(MixEngine.Phase(saved.phaseNames[i], tracks, mood))
            }
        }
        if (phases.isEmpty()) return null
        return MixEngine.MixPlan(
            saved.planId ?: "restored",
            saved.planName ?: "Mix",
            saved.planDescription ?: "",
            phases
        )
    }

    // -------------------------------------------------------------- interne

    /** Morceau qui suivra `uri` dans le plan DJ (mêmes filtres que le moteur). */
    /** Morceau qui suit la [occurrence]-ième (0 = première) apparition de
     *  [uri] dans le plan DJ. */
    private fun djNextAfter(uri: String, occurrence: Int = 0): Track? {
        val flat = plan?.phases?.flatMap { ph ->
            ph.tracks.filter { it.analyzed && it.bpm > 0f }
        } ?: return null
        val hits = flat.indices.filter { flat[it].uri == uri }
        val i = hits.getOrNull(occurrence) ?: hits.firstOrNull() ?: return null
        return flat.getOrNull(i + 1)
    }

    private fun updateFromExo() {
        val idx = exo.currentMediaItemIndex
        currentIndex.value = if (idx in queueTracks.indices) idx else -1
        currentTrack.value = queueTracks.getOrNull(idx)
        // Suivant selon l'ordre réel de lecture (shuffle compris)
        nextTrack.value = queueTracks.getOrNull(exo.nextMediaItemIndex)
        refreshPlayOrder()
        if (mode.value == PlayerMode.MIX) {
            var phase = 0
            for ((i, start) in phaseStartIndices.withIndex()) {
                if (idx >= start) phase = i
            }
            currentPhase.value = phase
        }
        applyVolume()
        recordHistory(currentTrack.value?.uri)
        scheduleHousekeeping()
    }

    /** Redessine les widgets d'écran d'accueil (morceau, file, play/pause). */
    private fun notifyWidgets() {
        if (!initialized) return
        try {
            com.pulsemix.app.widget.PulseWidgets.refresh(appContext)
        } catch (_: Exception) {
        }
    }

    // Comptage des lectures : temps RÉELLEMENT écouté du morceau en cours
    private var listenUri: String? = null
    private var listenMs = 0L
    private var listenAt = 0L
    private var listenCounted = false

    /**
     * Appelé à chaque tick (~500 ms) : cumule le temps de lecture effective
     * du morceau en cours et compte UNE lecture au seuil
     * ([com.pulsemix.app.data.PlayHistory.listenThresholdMs]).
     */
    private fun trackListening() {
        val now = android.os.SystemClock.elapsedRealtime()
        val t = currentTrack.value
        val uri = t?.uri
        if (uri != listenUri) {
            listenUri = uri
            listenMs = 0L
            listenCounted = false
            listenAt = now
            return
        }
        val dt = now - listenAt
        listenAt = now
        if (uri == null || listenCounted || !isPlaying.value) return
        // Pause du tick (processus gelé, ticker endormi) : pas de rattrapage
        listenMs += dt.coerceIn(0L, 2_000L)
        if (listenMs >= com.pulsemix.app.data.PlayHistory.listenThresholdMs(t.durationMs)) {
            listenCounted = true
            com.pulsemix.app.data.PlayHistory.recordPlay(uri)
        }
    }

    private fun recordHistory(uri: String?) {
        if (uri == null || uri == lastRecordedUri) return
        lastRecordedUri = uri
        com.pulsemix.app.data.PlayHistory.record(uri)
    }

    private fun clearPlanState() {
        plan = null
        planName.value = null
        phaseNames.value = emptyList()
        currentPhase.value = -1
    }

    private fun stopDjIfNeeded() {
        if (mixer.isRunning) mixer.stop()
        exo.volume = 1f
        // Défait la boucle de la piste silencieuse du DJ — et seulement
        // elle : hors DJ, c'était le réglage de répétition de l'utilisateur
        // qui sautait en silence (arrêt du réveil, par exemple).
        if (mode.value == PlayerMode.DJ) exo.repeatMode = Player.REPEAT_MODE_OFF
    }

    // ------------------------------------------------- enchaînement des mix

    /**
     * Ce qui a produit le mix en cours : de quoi en régénérer un autre du
     * même genre quand celui-ci se termine. Les plans sont tirés au sort
     * dans la bibliothèque, donc le suivant aura les mêmes caractéristiques
     * sans être le même.
     */
    data class MixSpec(
        val planId: String,
        val dj: Boolean,
        val targetMinutes: Int?,
        val genre: String?,
        /** Morceau-graine du mix « comme ce morceau » (pour le régénérer). */
        val seedUri: String? = null
    )

    private var mixSpec: MixSpec? = null

    /** Décompte affiché avant l'enchaînement (3, 2, 1), null sinon. */
    val autoNextIn = MutableStateFlow<Int?>(null)

    private val autoScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var autoJob: Job? = null

    /** Mémorise de quoi enchaîner (appelé au lancement d'un mix). */
    fun setMixSpec(spec: MixSpec?) {
        mixSpec = spec
    }

    /**
     * L'utilisateur a annulé l'enchaînement de CETTE fin de mix : ne pas le
     * redéclencher quand la lecture s'arrête pour de bon (le pré-déclenchement
     * pendant les dernières secondes et l'arrêt final passeraient chacun par
     * startAutoNext sinon). Réarmé à chaque nouveau lancement.
     */
    private var autoNextSuppressed = false

    /** Défait un décompte en cours sans le « suppression » utilisateur :
     *  pour les lancements internes (le nouveau mix reprend la main). */
    private fun clearAutoNext() {
        autoJob?.cancel()
        autoJob = null
        autoNextIn.value = null
    }

    /** Annule un enchaînement en cours (l'utilisateur reprend la main). */
    fun cancelAutoNext() {
        autoNextSuppressed = true
        clearAutoNext()
    }

    /** Toute nouvelle lecture repart d'un état d'enchaînement neuf : le
     *  décompte en cours meurt et une annulation passée ne vaut plus. */
    private fun resetAutoNextForLaunch() {
        autoNextSuppressed = false
        clearAutoNext()
        // Un lancement qui ne vient pas du réveil rend la sortie au canal
        // média : le réveil est fini dès que l'utilisateur lance autre chose.
        if (alarmAudio && !alarmLaunching) setAlarmAudio(false)
        // La file n'est plus celle du réveil : « Arrêter » ne la coupera pas
        // (sauf enchaînement automatique du mix du réveil : internalLaunch)
        if (!alarmLaunching && !internalLaunch) AlarmClock.onUserLaunch()
    }

    // ---------------------------------------------------- canal du réveil

    /**
     * Pendant le réveil, la musique sort sur le canal ALARME (usage
     * `USAGE_ALARM`, volume « alarme ») et non sur le canal média : il ne
     * dépend pas du volume média — souvent à zéro au coucher — et traverse
     * « ne pas déranger » / l'heure du coucher, qui peuvent couper le
     * média. C'est le canal des applications de réveil, pour ces raisons.
     * S'applique aux deux platines (même canal, toujours) et au moteur DJ
     * (AudioTrack construit au start).
     */
    @Volatile private var alarmAudio = false

    /** Vrai tant que la musique d'un réveil sort sur le canal alarme. */
    internal val alarmRinging: Boolean get() = alarmAudio

    /** Vrai pendant que [AlarmClock] lance sa lecture : les lancements de
     *  cette fenêtre ne rendent pas le canal média (cf. resetAutoNextForLaunch). */
    @Volatile internal var alarmLaunching = false

    /** La lecture est voulue (lecteur en marche, ou seulement suspendu
     *  par une perte de focus passagère : Assistant, appel). Fil principal. */
    internal val wantsToPlay: Boolean
        get() = initialized && (
            isPlaying.value ||
                // playWhenReady reste vrai en fin de file, après stop() ou
                // une erreur : seul un lecteur prêt (ou en chargement) que
                // le système fait taire compte
                (exo.playWhenReady && (
                    exo.playbackState == Player.STATE_READY ||
                        exo.playbackState == Player.STATE_BUFFERING
                    ))
            )

    /** Lancement fait par PlayerCore lui-même (enchaînement automatique
     *  d'un mix) : ce n'est pas l'utilisateur qui reprend la main. */
    @Volatile private var internalLaunch = false

    private fun audioAttrs(): AudioAttributes =
        AudioAttributes.Builder()
            .setUsage(if (alarmAudio) C.USAGE_ALARM else C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
            .build()

    internal fun setAlarmAudio(on: Boolean) {
        if (!initialized || alarmAudio == on) return
        alarmAudio = on
        // Changer les attributs vide le tampon de sortie d'un lecteur : un
        // fondu en vol s'arrête d'abord (aucune platine sortante ne doit
        // subir ce saut), et la platine de réserve prend le même canal.
        dropTransition()
        val attrs = audioAttrs()
        try {
            decks[1 - engine.active].player
                .setAudioAttributes(attrs, /* handleAudioFocus = */ false)
        } catch (_: Exception) {
        }
        try {
            exo.setAudioAttributes(attrs, /* handleAudioFocus = */ true)
            // Changer les attributs vide le tampon de sortie (~2 s) sans
            // reculer le décodeur : sans ce seek sur place, la musique
            // sautait deux secondes en avant. Inaudible en pause ; en
            // lecture, un court blanc, une fois.
            if (mode.value != PlayerMode.DJ && exo.playbackState == Player.STATE_READY) {
                exo.seekTo(exo.currentPosition)
            }
        } catch (_: Exception) {
        }
        // dropTransition a retiré les déclencheurs de fin de morceau
        scheduleCrossfadeMessages()
        mixer.setAlarmUsage(on)
    }

    /** Sorties audio externes connues (ids AudioDeviceInfo), tenues par
     *  [outputWatcher] : une sortie qui n'y est pas encore est une
     *  connexion NOUVELLE. Fil principal seulement. */
    private val knownExternalOutputs = HashSet<Int>()
    private var outputWatcherPrimed = false

    /**
     * Connexion d'une sortie externe (voiture, enceinte, casque…) pendant
     * le canal alarme : la musique redevient du média, tout de suite.
     * Android diffuse le canal alarme sur le haut-parleur ET le Bluetooth
     * à la fois — monter en voiture après un réveil faisait jouer le
     * téléphone et l'autoradio ensemble jusqu'au premier geste (ou rampe
     * + 30 min). Une sortie DÉJÀ connectée au déclenchement (écouteurs
     * restés branchés la nuit) ne compte pas : le réveil doit aussi
     * s'entendre sur le haut-parleur (cf. AlarmClock.chooseChannel).
     * Le premier appel (à l'enregistrement, avec les sorties présentes)
     * ne fait que les mémoriser.
     */
    private val outputWatcher = object : android.media.AudioDeviceCallback() {
        override fun onAudioDevicesAdded(added: Array<out android.media.AudioDeviceInfo>) {
            val fresh = added.filter {
                it.isSink && it.type in AlarmClock.EXTERNAL_OUTPUT_TYPES &&
                    knownExternalOutputs.add(it.id)
            }
            if (!outputWatcherPrimed) {
                outputWatcherPrimed = true
                return
            }
            if (fresh.isEmpty() || !alarmAudio) return
            engineLog(
                "Réveil",
                "canal média rendu (sortie connectée : " +
                    fresh.joinToString(", ") { it.productName.toString() } + ")"
            )
            setAlarmAudio(false)
        }

        override fun onAudioDevicesRemoved(removed: Array<out android.media.AudioDeviceInfo>) {
            for (d in removed) knownExternalOutputs.remove(d.id)
        }
    }

    /**
     * Fin du canal alarme sur un GESTE de l'utilisateur (pause, reprise,
     * suivant, précédent, déplacement, arrêt) : réveillé, il reprend la
     * main, la musique redevient du média. Indispensable : Android diffuse
     * le canal alarme sur le haut-parleur ET le Bluetooth à la fois — un
     * réveil jamais « arrêté » laissait la journée entière sortir des deux
     * (journal : « mon téléphone et le Bluetooth lisent en même temps »).
     */
    private fun endAlarmAudioOnGesture(gesture: String) {
        // La sonnerie de secours du réveil, si elle tourne, s'arrête au
        // premier geste — quel que soit l'état du canal ; et le filet
        // sonore du lancement est désarmé (arrêt volontaire ≠ réveil muet).
        AlarmClock.stopFallbackIfRinging(gesture)
        AlarmClock.noteUserGesture(gesture)
        if (!alarmAudio || alarmLaunching) return
        engineLog("Réveil", "canal média rendu ($gesture)")
        setAlarmAudio(false)
    }

    /**
     * Fin d'un mix : décompte à l'écran, puis un nouveau mix du même type.
     *
     * Appelé de préférence PENDANT les dernières secondes du dernier
     * morceau ([seconds] calé sur ce qu'il reste à jouer) : la lecture
     * tourne encore, donc le service média est toujours au premier plan et
     * le processus vivant — c'est ce qui fait marcher l'enchaînement écran
     * éteint ou appli en arrière-plan. Une fois la lecture arrêtée, plus
     * rien ne garantit qu'un décompte survive (gel des applis en cache,
     * restrictions de redémarrage) : l'appel depuis l'arrêt final ne sert
     * que de filet quand le pré-déclenchement n'a pas pu avoir lieu. Un
     * réveil (wakelock) borné couvre le décompte quand l'écran est éteint.
     *
     * Le plan se construit pendant le décompte, pour enchaîner sans blanc.
     * Si rien ne peut être construit, on s'arrête simplement.
     */
    private fun startAutoNext(seconds: Int = 3) {
        val spec = mixSpec ?: return
        if (mode.value == PlayerMode.DJ && djSetRehearsal) return
        if (autoNextSuppressed) return
        if (autoJob?.isActive == true) return
        // Réveil borné : le Handler et les delay() continuent de tourner
        // écran éteint le temps du décompte et du lancement.
        val wake = try {
            (appContext.getSystemService(Context.POWER_SERVICE)
                as android.os.PowerManager)
                .newWakeLock(
                    android.os.PowerManager.PARTIAL_WAKE_LOCK,
                    "pulsemix:autonext"
                )
                .apply { acquire(seconds * 1_000L + 20_000L) }
        } catch (_: Exception) {
            null
        }
        autoJob = autoScope.launch {
            try {
                val store = try {
                    com.pulsemix.app.Graph.store
                } catch (_: Exception) {
                    autoNextIn.value = null
                    return@launch
                }
                // Le plan se prépare pendant que le décompte tourne
                val building = async {
                    val all = store.tracks.value
                    nextMixPlan(all, spec)
                }
                var next: MixEngine.MixPlan? = null
                var chained = false
                for (n in seconds.coerceIn(1, 30) downTo 1) {
                    autoNextIn.value = n
                    // Dès que le plan suivant est prêt et que la lecture
                    // tourne encore : ENCHAÎNER EN FONDU — les morceaux
                    // du plan suivant rejoignent la file (mix) ou le set
                    // (DJ), et le fondu croisé habituel fait la jonction.
                    // Plus de fin sèche ni de départ franc entre deux mix.
                    if (next == null && building.isCompleted) {
                        val built = try {
                            building.await()
                        } catch (_: Exception) {
                            null
                        }
                        next = built
                        if (built != null) {
                            chained = withContext(Dispatchers.Main) { chainNow(spec, built) }
                            if (chained) break
                        }
                    }
                    delay(1_000)
                }
                if (chained) {
                    autoNextIn.value = null
                    autoJob = null
                    return@launch
                }
                if (next == null) {
                    next = try {
                        building.await()
                    } catch (_: Exception) {
                        null
                    }
                }
                autoNextIn.value = null
                // Lancer la lecture appelle clearAutoNext() : on se retire
                // d'abord, sinon la coroutine s'annulerait elle-même.
                autoJob = null
                withContext(Dispatchers.Main) {
                    // Le décompte a été déclenché EN AVANCE, pendant les
                    // dernières secondes : au moment de lancer, vérifier que
                    // la fin est toujours d'actualité. Un seek en arrière ou
                    // une pause dans l'intervalle rend l'enchaînement caduc
                    // — la vraie fin, plus tard, redéclenchera son décompte.
                    val stillEnding = if (spec.dj) {
                        !mixer.isRunning || isPlaying.value
                    } else {
                        exo.playbackState == Player.STATE_ENDED ||
                            (isPlaying.value && exo.duration > 0 &&
                                !exo.hasNextMediaItem() &&
                                exo.duration - exo.currentPosition <=
                                AUTO_NEXT_LEAD_MS + 2_000L)
                    }
                    if (!stillEnding) return@withContext
                    if (next != null) {
                        // Lancement INTERNE (enchaînement du même mix) : la
                        // file reste celle de qui l'avait lancée — un réveil
                        // garde la main sur sa musique (« Arrêter » la coupe).
                        internalLaunch = true
                        try {
                            if (spec.dj) startDj(next) else startMix(next)
                        } finally {
                            internalLaunch = false
                        }
                    } else {
                        launchMessage.value =
                            "Impossible d'enchaîner : plus assez de morceaux " +
                            "pour un nouveau « ${spec.planId} »."
                    }
                }
            } finally {
                try {
                    wake?.release()
                } catch (_: Exception) {
                }
            }
        }
    }

    /**
     * Enchaînement EN FONDU : greffe le plan suivant sur la lecture en
     * cours, pendant que le dernier morceau joue encore, pour que la
     * jonction soit un fondu croisé ordinaire au lieu d'une fin sèche
     * suivie d'un départ franc (limite L7 de l'état des lieux).
     *
     *  - mix : les morceaux du plan rejoignent la file ExoPlayer (ceux déjà
     *    dans la file sont ignorés — chaque chanson y figure une fois) ;
     *    les déclencheurs de fondu sont reprogrammés, et comme la fin est
     *    proche, le fondu part tout de suite ;
     *  - DJ : les passages rejoignent le set en cours (DjMixer.appendPlan) ;
     *    le moteur enchaîne le dernier deck sur le premier nouveau par une
     *    jonction battue, comme entre deux passages.
     *
     * Le plan affiché devient le nouveau, ses phases s'ajoutent aux
     * anciennes (indices de phase continus, le moteur DJ compte de même).
     * @return false si rien n'a pu être greffé (fin déjà passée, lecture
     *   arrêtée, aucun morceau nouveau) : l'appelant relance alors comme
     *   avant, franchement.
     */
    private fun chainNow(spec: MixSpec, next: MixEngine.MixPlan): Boolean {
        val old = plan ?: return false
        if (!isPlaying.value) return false
        if (spec.dj) {
            if (mode.value != PlayerMode.DJ || !mixer.isRunning) return false
            // Sans les morceaux déjà au set (comme en Mix) : un set « comme
            // ce morceau » régénéré repart de la même graine — elle et ses
            // voisins revenaient, et la file désignait la mauvaise occurrence.
            val known = queueTracks.map { it.uri }.toHashSet()
            val phases = next.phases
                .map { ph -> MixEngine.Phase(ph.name, ph.tracks.filter { it.uri !in known }, ph.mood) }
                .filter { it.tracks.isNotEmpty() }
            // Que des morceaux déjà joués (petite bibliothèque) : on les
            // reprend, en fondu — mieux qu'un redémarrage sec du set
            val toAppend = phases.ifEmpty { next.phases.filter { it.tracks.isNotEmpty() } }
            if (toAppend.isEmpty()) return false
            val added = mixer.appendPlan(
                MixEngine.MixPlan(next.id, next.name, next.description, toAppend)
            )
            if (added == 0) return false
            plan = MixEngine.MixPlan(next.id, next.name, next.description, old.phases + toAppend)
            planName.value = next.name + " (DJ)"
            phaseNames.value = plan?.phases?.map { it.name } ?: emptyList()
            // Comme le moteur (appendPlan) : seuls les morceaux analysés
            // entrent au set — la file n'en montre pas d'autres
            queueTracks = queueTracks + toAppend.flatMap { ph ->
                ph.tracks.filter { it.analyzed && it.bpm > 0f }
            }
            transLog("enchaînement en fondu (DJ) : $added passage(s) ajoutés au set — « ${next.name} »")
            persistState()
            return true
        }
        if (mode.value != PlayerMode.MIX) return false
        val d = exo.duration
        if (d <= 0 || exo.hasNextMediaItem()) return false
        // Il faut encore de quoi fondre : sous le plancher, ExoPlayer
        // enchaînera sans blanc, mais sans fondu — on n'y gagne rien.
        if (musicEndFor(d) - exo.currentPosition < MIN_AUTO_CROSSFADE_REMAIN_MS + 500L) return false
        val known = queueTracks.map { it.uri }.toHashSet()
        val phases = next.phases
            .map { ph -> MixEngine.Phase(ph.name, ph.tracks.filter { it.uri !in known }, ph.mood) }
            .filter { it.tracks.isNotEmpty() }
        val newTracks = phases.flatMap { it.tracks }
        if (newTracks.isEmpty()) return false
        prepareQueueEdit()
        var idx = queueTracks.size
        val newStarts = phases.map { ph ->
            val s = idx
            idx += ph.tracks.size
            s
        }
        exo.addMediaItems(newTracks.map { mediaItem(it) })
        queueTracks = queueTracks + newTracks
        phaseStartIndices = phaseStartIndices + newStarts
        plan = MixEngine.MixPlan(next.id, next.name, next.description, old.phases + phases)
        planName.value = next.name
        phaseNames.value = plan?.phases?.map { it.name } ?: emptyList()
        // Le morceau en cours n'a pas encore fondu : les déclencheurs se
        // reposent sur la file rallongée (le point de fondu est sans doute
        // déjà dépassé : tir immédiat).
        crossfadedFrom = null
        scheduleCrossfadeMessages()
        updateFromExo()
        transLog("enchaînement en fondu (mix) : ${newTracks.size} morceau(x) ajoutés — « ${next.name} »")
        persistState()
        return true
    }

    /**
     * Le mix suivant pour [spec] : idéalement le même type de plan, sinon
     * N'IMPORTE quel plan proposable — un mix différent vaut mieux que le
     * silence (le plan d'origine peut ne plus être generable : conditions
     * d'effectifs, mix « similaire » ou édité jamais régénérés).
     */
    private fun nextMixPlan(
        all: List<Track>,
        spec: MixSpec
    ): MixEngine.MixPlan? {
        // Mix « comme ce morceau » : on repart du même morceau-graine.
        if (spec.planId == "similar") {
            val seed = spec.seedUri?.let { u -> all.firstOrNull { it.uri == u } }
            val plan = seed?.let { MixEngine.similarPlan(all, it, dj = spec.dj) }
            if (plan != null) return plan
        }
        val proposals = MixEngine.proposeMixes(
            all, spec.dj, spec.targetMinutes, spec.genre
        )
        return proposals.firstOrNull { it.id == spec.planId }
            ?: proposals.firstOrNull()
    }

    /** Coupe la lecture en cours (réveil arrêté / répété). */
    fun stopPlayback() {
        if (!initialized) return
        // Arrêt = fin du réveil aussi (stopRinging passe par ici)
        AlarmClock.stopFallbackIfRinging("arrêt")
        AlarmClock.noteUserGesture("arrêt")
        if (alarmAudio && !alarmLaunching) {
            engineLog("Réveil", "canal média rendu (arrêt)")
            setAlarmAudio(false)
        }
        // Rien ne doit continuer derrière l'arrêt (platine sortante d'un
        // fondu en vol, transition en attente)
        dropTransition()
        stopDjIfNeeded()
        try {
            exo.stop()
        } catch (_: Exception) {
        }
        isPlaying.value = false
    }

    fun releaseAll() {
        if (!initialized) return
        // Les deux platines partent ensemble, avec leurs égaliseurs et les
        // réveils du ticker — sans ça, des AudioEffect et des instances
        // ExoPlayer fuyaient, avec du son fantôme possible après fermeture.
        dropTransition()
        for (d in decks) {
            try {
                d.eq?.release()
            } catch (_: Exception) {
            }
            d.eq = null
        }
        handler.removeCallbacksAndMessages(null)
        tickerRunning = false
        engineTicking = false
        mixer.stop()
        for (d in decks) {
            try {
                d.player.release()
            } catch (_: Exception) {
            }
        }
        initialized = false
    }

    private fun mediaItem(t: Track): MediaItem {
        val b = MediaItem.Builder()
            .setUri(t.uri)
            .setMediaId(t.uri)
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(t.title)
                    .setArtist(t.artist.ifBlank { null })
                    .build()
            )
        // Option « sauter les intros parlées » : démarrer au début détecté de
        // la musique (sketchs, préambules parlés)
        if (skipIntros.value && t.musicStartMs > 1_500L) {
            b.setClippingConfiguration(
                MediaItem.ClippingConfiguration.Builder()
                    .setStartPositionMs(t.musicStartMs)
                    .build()
            )
        }
        return b.build()
    }

    /** Journal partagé avec PlaybackService : service_log.txt (interne +
     *  externe, comme crash_log.txt). */
    /** Journal des transitions : mêmes fichiers que diagLog, mais écrits
     *  HORS du thread principal — diagLog est synchrone, et deux écritures
     *  disque en plein raccord seraient elles-mêmes une source de saccade. */
    private fun transLog(message: String) {
        autoScope.launch(Dispatchers.IO) { diagLog(message) }
    }

    /**
     * Journal partagé, ouvert aux autres pièces du lecteur (moteur DJ) :
     * même fichier, même rotation, et surtout même écriture HORS du fil
     * appelant — le thread audio du mixeur ne doit jamais toucher le
     * disque. Le tag distingue la source dans le journal exporté.
     */
    internal fun engineLog(tag: String, message: String) {
        autoScope.launch(Dispatchers.IO) { diagLog(message, tag) }
    }

    private fun diagLog(message: String, tag: String = "PlayerCore") {
        try {
            for (dir in listOfNotNull(
                appContext.filesDir, appContext.getExternalFilesDir(null)
            )) {
                val f = java.io.File(dir, "service_log.txt")
                trimDiagFile(f)
                f.appendText("${java.util.Date()}: [$tag] $message\n")
            }
        } catch (_: Exception) {
        }
    }

    /**
     * Rotation du journal : au-delà de 96 ko on ne GARDE QUE la fin
     * (~48 ko). L'effacement pur d'avant jetait justement l'historique
     * qu'on vient chercher — un journal exporté après une longue session
     * pouvait avoir perdu l'incident.
     */
    internal fun trimDiagFile(f: java.io.File) {
        try {
            if (f.length() <= 96_000L) return
            val tail = f.readText().takeLast(48_000)
            // Repartir d'une ligne entière, pas du milieu de l'une d'elles.
            f.writeText(tail.substringAfter('\n', tail))
        } catch (_: Exception) {
            try {
                f.delete()
            } catch (_: Exception) {
            }
        }
    }

    private fun startService() {
        // Surtout pas startForegroundService : c'est une promesse que le
        // service appellera startForeground() sous ~10 s, or MediaSessionService
        // ne le fait que quand la lecture est réellement active. Une pause
        // rapide après le lancement rompait la promesse et Android tuait
        // l'appli 10-30 s plus tard (ForegroundServiceDidNotStartInTimeException,
        // cf. crash_log). Un simple startService suffit : Media3 se met
        // lui-même en avant-plan quand la lecture démarre.
        try {
            appContext.startService(Intent(appContext, PlaybackService::class.java))
            diagLog("startService demandé")
        } catch (e: Exception) {
            diagLog("startService refusé : ${e::class.java.simpleName} ${e.message}")
            // App en arrière-plan (rare, les commandes viennent de l'UI) :
            // là, la version foreground est permise et la lecture qui démarre
            // fera poster la notification immédiatement.
            try {
                ContextCompat.startForegroundService(
                    appContext, Intent(appContext, PlaybackService::class.java)
                )
                diagLog("startForegroundService demandé")
            } catch (e2: Exception) {
                diagLog(
                    "startForegroundService refusé : " +
                        "${e2::class.java.simpleName} ${e2.message}"
                )
            }
        }
    }
}
