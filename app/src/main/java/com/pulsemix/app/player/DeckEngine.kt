package com.pulsemix.app.player

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Moteur de transitions « deux platines » des modes ExoPlayer (lecture
 * classique, Douce, Mix).
 *
 * PRINCIPE — et c'est tout l'objet de ce moteur : **un son qui s'entend ne
 * change jamais de lecteur**. L'ancien moteur confiait la fin du morceau
 * en cours à un second lecteur (la « queue ») pendant que le principal
 * partait ailleurs : il fallait donc raccorder deux lecteurs indépendants
 * sur le même son, à la milliseconde — latences d'amorçage, biais de
 * lecture, recalages, pont de bascule… et, quoi qu'on mesure, un raccord
 * qui pouvait rejouer ou sauter un bout au moment d'amorcer la transition.
 *
 * Ici il n'y a plus rien à raccorder :
 *
 *  - deux platines identiques et permanentes ; l'une est ACTIVE (elle porte
 *    la file, la session média, le focus audio), l'autre est en réserve ;
 *  - une transition charge la cible sur la platine de RÉSERVE, la lance
 *    muette, attend qu'elle sorte vraiment du son, puis **les rôles
 *    s'échangent** : la réserve devient l'active et monte, l'ancienne
 *    active devient la SORTANTE et descend ;
 *  - la sortante n'est plus jamais touchée, sinon par son volume : ni
 *    seek, ni changement de vitesse, ni rechargement. Elle continue
 *    exactement le flux qu'elle jouait. Une fois à zéro, elle est vidée et
 *    redevient la réserve.
 *
 * Aucune position n'est comparée entre les deux platines, aucune horloge
 * n'est recalée : un décalage ou une saccade de raccord est impossible
 * par construction — il n'existe plus de raccord.
 *
 * Cette classe est PURE (aucune dépendance Android) : elle pilote les
 * platines à travers [DeckPort] et parle à son hôte par [Host]. Elle est
 * cadencée par [tick], appelé toutes les ~20 ms tant que [busy] est vrai ;
 * toutes les courbes sont calées sur l'horloge [now], jamais sur le compte
 * des appels — un tick en retard saute des pas, il n'étire rien. Elle vit
 * sur un seul fil (le fil principal). Testée en JVM avec de fausses
 * platines ([DeckEngineTest]).
 */
internal class DeckEngine(
    private val decks: List<DeckPort>,
    private val host: Host,
    private val now: () -> Long
) {
    init {
        require(decks.size == 2) { "le moteur pilote exactement deux platines" }
    }

    /** Une transition demandée. L'hôte y accroche ce dont il a besoin. */
    open class Request(
        /** Ce que la platine de réserve doit jouer. */
        val target: DeckTarget,
        /** Durée souhaitée du fondu croisé (bornée par ce qu'il reste au sortant). */
        val fadeMs: Long,
        /** Échange de basses pendant le fondu (enchaînement automatique). */
        val bassSwap: Boolean,
        /** Geste de l'utilisateur (sinon : enchaînement automatique). */
        val fromGesture: Boolean,
        /** Attente maximale avant d'abandonner (fichier lent, illisible). */
        val watchdogMs: Long
    )

    interface Host {
        /** Le gain de fondu de la platine active a changé : réappliquer son volume. */
        fun onMainGain()

        /** Coupe des graves (dB ≤ 0) à poser sur la platine [deck]. */
        fun onBassCut(deck: Int, db: Int)

        /**
         * Dernière vérification, juste avant l'échange des rôles : la
         * transition a-t-elle encore un sens (lecture en cours, cible
         * toujours à sa place dans la file) ? Faux : elle est abandonnée.
         */
        fun confirm(req: Request): Boolean

        /**
         * Les rôles viennent de s'échanger : la platine [to] — qui joue
         * déjà, muette — est l'active ; [from] sort. À l'hôte de déplacer
         * ce qui suit l'active (file, session, focus, écouteurs). Les deux
         * platines sonnent pendant cet appel : rien n'y est urgent.
         */
        fun onSwapped(req: Request, from: Int, to: Int)

        /**
         * Le fondu part, sur [fadeMs] effectifs (0 : arrivée franche).
         * [startLagMs] : temps que l'entrant, une fois lancé, a mis à
         * sortir du son (remplissage de sa piste de sortie, latence).
         */
        fun onFadeStarted(req: Request, fadeMs: Long, prearmed: Boolean, startLagMs: Long)

        /** La transition n'aura pas lieu ([reason]) ; rien n'a été touché. */
        fun onAbandoned(req: Request, reason: String)

        /** Le moteur a du travail : appeler [tick] régulièrement. */
        fun needTicks()
    }

    private enum class Stage { WAIT, LOAD, START }

    private class Pending(val req: Request, val startedAt: Long) {
        var stage = Stage.WAIT
        var playAt = 0L
        var prearmed = false
    }

    private enum class Shape { CROSS, SETTLE, SOLO_IN, ALL_OUT }

    /**
     * Une animation de gains. CROSS : fondu croisé à puissance constante
     * (actif 0→1 en sinus, sortant 1→0 en cosinus). SETTLE : fin rapide de
     * ce qui est en vol (actif → 1, sortant → 0, linéaire). SOLO_IN :
     * l'actif remonte seul du silence. ALL_OUT : tout descend (pause).
     */
    private class Anim(
        val shape: Shape,
        val startAt: Long,
        val durMs: Long,
        val mainFrom: Float,
        val outFrom: Float,
        val bassSwap: Boolean,
        val onDone: (() -> Unit)?
    )

    /** Rang de la platine active. */
    var active: Int = 0
        private set

    private val standby: Int get() = 1 - active

    /** Gain de fondu de la platine active (0..1), à multiplier à son volume. */
    var mainGain: Float = 1f
        private set

    /** Platine sortante (-1 : aucune) et son gain de fondu. */
    private var outgoing = -1
    private var outGain = 0f

    private var anim: Anim? = null
    private var pending: Pending? = null
    private var armed: DeckTarget? = null
    private val bassCut = IntArray(2)

    /** Une platine sortante s'entend encore. */
    val fading: Boolean get() = outgoing >= 0

    /** Transition demandée, pas encore basculée. */
    val pendingRequest: Request? get() = pending?.req

    /** Cible chargée d'avance sur la réserve. */
    val armedTarget: DeckTarget? get() = armed

    /** Vrai tant que [tick] doit être appelé. */
    val busy: Boolean get() = anim != null || pending != null || outgoing >= 0

    // ------------------------------------------------------------ commandes

    /**
     * Charge [target] d'avance sur la platine de réserve (prête, à l'arrêt,
     * muette) pour que la transition parte sans attendre l'ouverture du
     * fichier. Sans effet pendant un fondu ou une transition en attente.
     * @return vrai si la réserve porte (ou charge) cette cible.
     */
    fun prearm(target: DeckTarget): Boolean {
        if (outgoing >= 0 || pending != null) return false
        val cur = armed
        if (cur != null && cur.matches(target)) {
            // Déjà chargée. En échec, on ne recharge pas en boucle : la
            // demande de transition retentera une fois, à froid.
            val s = decks[standby].state()
            return s == DeckState.LOADING || s == DeckState.READY
        }
        decks[standby].load(target)
        armed = target
        return true
    }

    /** Vide la platine de réserve chargée d'avance. */
    fun disarm() {
        if (armed == null) return
        armed = null
        if (pending == null && outgoing < 0) decks[standby].unload()
    }

    /**
     * Demande une transition. La platine active n'est pas touchée : elle
     * continue de jouer jusqu'à ce que la réserve sorte vraiment du son.
     * Un fondu encore en vol est d'abord terminé en douceur (la platine
     * sortante EST la réserve : il faut qu'elle se taise avant de resservir).
     */
    fun request(req: Request) {
        cancelPending()
        if (outgoing >= 0 && anim?.shape != Shape.SETTLE) settle()
        pending = Pending(req, now())
        host.needTicks()
        tick()
    }

    /**
     * Retire la transition en attente sans l'appliquer.
     * @return la demande retirée (à l'hôte d'en faire ce qu'il veut).
     */
    fun cancelPending(): Request? {
        val p = pending ?: return null
        pending = null
        if (p.stage != Stage.WAIT) decks[standby].unload()
        return p.req
    }

    /**
     * Arrête tout ce qui est en vol : transition en attente jetée, réserve
     * vidée, fondu terminé — en douceur ([gentle], ~150 ms) ou net.
     * [keepArmed] : la réserve chargée d'avance est gardée — un geste suit,
     * qui vise peut-être justement ce morceau.
     */
    fun stop(gentle: Boolean = false, keepArmed: Boolean = false) {
        cancelPending()
        if (!keepArmed) disarm()
        if (gentle) settle() else cut()
    }

    /**
     * La platine active remonte seule du silence en [ms] (saut direct,
     * reprise). Un sortant encore audible n'est pas coupé net : il finit de
     * s'effacer pendant la remontée.
     */
    fun soloFadeIn(ms: Long) {
        dropAnim()
        clearMainBassCut()
        setMainGain(0f)
        anim = Anim(Shape.SOLO_IN, now(), ms.coerceAtLeast(1L), 0f, outGain, false, null)
        host.needTicks()
    }

    /** Tout descend en [ms] (micro-fondu de pause), puis [onDone]. */
    fun fadeOutAll(ms: Long, onDone: () -> Unit) {
        if (anim?.shape == Shape.ALL_OUT) return
        dropAnim()
        clearMainBassCut()
        anim = Anim(Shape.ALL_OUT, now(), ms.coerceAtLeast(1L), mainGain, outGain, false, onDone)
        host.needTicks()
    }

    /** Plein gain sur la platine active (après une pause), hors animation. */
    fun resetMainGain() {
        if (anim == null) setMainGain(1f)
    }

    // --------------------------------------------------------------- cadence

    /**
     * Un pas du moteur. Sans effet s'il est rappelé pendant qu'il tourne
     * (un rappel de lecteur déclenché par une de ses propres commandes) :
     * le pas en cours, ou le suivant, verra le nouvel état.
     */
    fun tick() {
        if (ticking) return
        ticking = true
        try {
            val t = now()
            stepAnim(t)
            watchOutgoing()
            stepPending(t)
        } finally {
            ticking = false
        }
    }

    private var ticking = false

    private fun stepAnim(t: Long) {
        val a = anim ?: return
        val x = ((t - a.startAt).toFloat() / a.durMs).coerceIn(0f, 1f)
        when (a.shape) {
            Shape.CROSS -> {
                setOutGain(FadeMath.outGain(x))
                setMainGain(FadeMath.inGain(x))
                if (a.bassSwap) {
                    if (outgoing >= 0) setBassCut(outgoing, FadeMath.outBassCutDb(x))
                    setBassCut(active, FadeMath.inBassCutDb(x))
                }
            }
            Shape.SETTLE -> {
                setOutGain(a.outFrom * (1f - x))
                setMainGain(a.mainFrom + (1f - a.mainFrom) * x)
            }
            Shape.SOLO_IN -> {
                if (outgoing >= 0) {
                    val xo = ((t - a.startAt).toFloat() / minOf(a.durMs, SETTLE_MS))
                        .coerceIn(0f, 1f)
                    setOutGain(a.outFrom * (1f - xo))
                }
                setMainGain(FadeMath.inGain(x))
            }
            Shape.ALL_OUT -> {
                setOutGain(a.outFrom * (1f - x))
                setMainGain(a.mainFrom * (1f - x))
            }
        }
        // `anim === a` : un rappel de l'hôte a pu, entre-temps, remplacer
        // ou annuler cette animation.
        if (x >= 1f && anim === a) {
            anim = null
            if (a.bassSwap) clearMainBassCut()
            if (outgoing >= 0) retireOutgoing()
            a.onDone?.invoke()
        }
    }

    /**
     * La sortante a fini son morceau (ou s'est arrêtée) avant la fin du
     * fondu : elle n'a plus rien à tenir, on la retire tout de suite —
     * sa file contient la suite, qu'elle ne doit jamais entamer. L'active
     * poursuit sa montée.
     */
    private fun watchOutgoing() {
        if (outgoing < 0) return
        val s = decks[outgoing].state()
        if (s == DeckState.DONE || s == DeckState.FAILED || s == DeckState.EMPTY) {
            retireOutgoing()
        } else if (anim == null) {
            // Jamais de sortante sans animation pour l'éteindre.
            retireOutgoing()
            setMainGain(1f)
        }
    }

    private fun stepPending(t: Long) {
        val p = pending ?: return
        if (t - p.startedAt > p.req.watchdogMs) {
            abandon(
                when (p.stage) {
                    Stage.WAIT -> "délai dépassé : le fondu précédent n'était pas terminé"
                    Stage.LOAD -> "délai dépassé : le fichier ne s'est pas ouvert à temps"
                    Stage.START -> "délai dépassé : l'entrant, lancé, n'a pas sorti de son"
                }
            )
            return
        }
        if (p.stage == Stage.WAIT) {
            // La réserve est encore la platine sortante du fondu précédent.
            if (outgoing >= 0) return
            val d = decks[standby]
            val a = armed
            armed = null
            val s = d.state()
            if (a != null && a.matches(p.req.target) &&
                (s == DeckState.LOADING || s == DeckState.READY)
            ) {
                p.prearmed = true
            } else {
                d.load(p.req.target)
            }
            p.stage = Stage.LOAD
        }
        val d = decks[standby]
        if (p.stage == Stage.LOAD) {
            when (d.state()) {
                DeckState.LOADING -> return
                DeckState.READY -> {
                    d.play()
                    p.stage = Stage.START
                    p.playAt = t
                }
                DeckState.SOUNDING -> {
                    p.stage = Stage.START
                    p.playAt = t
                }
                else -> {
                    abandon("ouverture impossible")
                    return
                }
            }
        }
        if (p.stage == Stage.START) {
            when (d.state()) {
                DeckState.SOUNDING -> swap(p)
                // Lancée, pas encore de son : sa piste de sortie se remplit
                // (Android ne la fait sonner qu'une fois son tampon plein),
                // puis vient la latence de la sortie. Ce temps appartient
                // au téléphone, pas au moteur : on ATTEND. Rien ne presse —
                // l'active joue toujours, intacte — et seul le délai de la
                // demande borne l'attente. (Un délai propre à cette étape,
                // 1,5 s, a existé : plus court que le démarrage réel d'une
                // platine, il supprimait tous les fondus.)
                DeckState.READY, DeckState.LOADING -> Unit
                else -> abandon("l'entrant s'est arrêté")
            }
        }
    }

    /**
     * L'échange des rôles. À cet instant la réserve sort déjà du son
     * (muette) et l'active joue toujours, intacte : la bascule n'est qu'un
     * changement d'étiquettes, suivi de deux rampes de volume.
     */
    private fun swap(p: Pending) {
        // Une pause en train de descendre va à son terme d'abord : si elle
        // a lieu, l'hôte arrête tout et la transition n'a plus d'objet.
        if (anim?.shape == Shape.ALL_OUT) {
            dropAnim()
            if (pending !== p) return
        }
        if (!host.confirm(p.req)) {
            abandon("caduque")
            return
        }
        val from = active
        val to = standby
        pending = null
        armed = null
        dropAnim()
        clearMainBassCut()
        decks[from].beginOutgoing()
        outgoing = from
        outGain = 1f
        active = to
        mainGain = 0f
        try {
            host.onSwapped(p.req, from, to)
        } catch (_: Exception) {
            // Quoi qu'il arrive chez l'hôte, les rampes partent : sans
            // elles l'entrant resterait muet.
        }
        // L'hôte a pu tout arrêter pendant son rappel (lecture refusée…).
        if (active != to || outgoing != from || anim != null) {
            host.needTicks()
            return
        }
        val t = now()
        val eff = FadeMath.effectiveFadeMs(p.req.fadeMs, decks[from].remainingRealMs())
        if (eff <= 0L) {
            // Le sortant n'a plus de quoi tenir un fondu : arrivée franche,
            // pendant qu'il s'efface sur ce qu'il lui reste.
            anim = Anim(Shape.SOLO_IN, t, NO_TAIL_FADE_MS, 0f, 1f, false, null)
        } else {
            anim = Anim(Shape.CROSS, t, eff, 0f, 1f, p.req.bassSwap, null)
            if (p.req.bassSwap) setBassCut(active, FadeMath.inBassCutDb(0f))
        }
        host.onFadeStarted(p.req, eff, p.prearmed, (t - p.playAt).coerceAtLeast(0L))
        host.needTicks()
    }

    private fun abandon(reason: String) {
        val p = pending ?: return
        pending = null
        if (p.stage != Stage.WAIT) decks[standby].unload()
        host.onAbandoned(p.req, reason)
    }

    // --------------------------------------------------------------- interne

    /** Fin rapide de ce qui est en vol : le sortant s'efface, l'actif remonte. */
    private fun settle() {
        dropAnim()
        clearMainBassCut()
        if (outgoing < 0 && mainGain >= 1f) return
        anim = Anim(Shape.SETTLE, now(), SETTLE_MS, mainGain, outGain, false, null)
        host.needTicks()
    }

    /** Fin nette : le sortant est retiré, l'actif est à plein gain. */
    private fun cut() {
        dropAnim()
        clearMainBassCut()
        if (outgoing >= 0) retireOutgoing()
        setMainGain(1f)
    }

    /**
     * Retire l'animation en cours. Une pause en train de descendre
     * (ALL_OUT) est menée à son terme tout de suite : son `onDone` — la
     * pause elle-même — ne doit pas se perdre parce qu'un geste est arrivé
     * pendant ses 120 ms.
     */
    private fun dropAnim() {
        val a = anim ?: return
        anim = null
        if (a.shape == Shape.ALL_OUT) a.onDone?.invoke()
    }

    private fun retireOutgoing() {
        val o = outgoing
        if (o < 0) return
        outgoing = -1
        outGain = 0f
        decks[o].setOutGain(0f)
        decks[o].unload()
        setBassCut(o, 0)
    }

    private fun setMainGain(g: Float) {
        if (g == mainGain) return
        mainGain = g
        host.onMainGain()
    }

    private fun setOutGain(g: Float) {
        if (outgoing < 0 || g == outGain) return
        outGain = g
        decks[outgoing].setOutGain(g)
    }

    private fun setBassCut(deck: Int, db: Int) {
        if (bassCut[deck] == db) return
        bassCut[deck] = db
        host.onBassCut(deck, db)
    }

    /** Les graves de la platine active ne restent jamais coupés. */
    private fun clearMainBassCut() = setBassCut(active, 0)

    companion object {
        /** Fin rapide d'un fondu interrompu par un geste. */
        const val SETTLE_MS = 150L

        /** Montée de l'actif quand le sortant n'a plus rien à tenir. */
        const val NO_TAIL_FADE_MS = 250L
    }
}

/** Ce qu'une platine doit jouer : un élément de la file, à une position. */
internal class DeckTarget(
    /** Identité du morceau (son URI). */
    val key: String,
    /** Rang dans la file de la platine active. */
    val index: Int,
    /** Position de départ dans le morceau (ms). */
    val positionMs: Long,
    /** Ce que la platine charge réellement (le MediaItem) ; opaque ici. */
    val payload: Any? = null
) {
    fun matches(o: DeckTarget): Boolean =
        key == o.key && index == o.index && positionMs == o.positionMs
}

internal enum class DeckState {
    /** Rien de chargé. */
    EMPTY,

    /** Chargement / mise en tampon. */
    LOADING,

    /** Prête : peut partir (ou lancée, mais pas encore de son). */
    READY,

    /** Elle joue et sa position AVANCE : elle sort réellement du son. */
    SOUNDING,

    /** Elle a fini le morceau qu'elle tenait (ou l'a quitté). */
    DONE,

    /** Erreur de lecture. */
    FAILED
}

/** Ce que le moteur sait faire d'une platine — et rien d'autre. */
internal interface DeckPort {
    /** Charge [target], muette et à l'arrêt (n'est appelé que sur la réserve). */
    fun load(target: DeckTarget)

    /** Lance la lecture (toujours muette : le volume vient après l'échange). */
    fun play()

    fun state(): DeckState

    /**
     * Ce qu'il reste à jouer du morceau en cours, en millisecondes de temps
     * RÉEL (vitesse de lecture comprise) ; null si inconnu.
     */
    fun remainingRealMs(): Long?

    /** La platine devient la sortante : elle fige son niveau de référence. */
    fun beginOutgoing()

    /** Gain de fondu du sortant (0..1), multiplié à son niveau de référence. */
    fun setOutGain(gain: Float)

    /** Silence, arrêt, vidage : la platine redevient la réserve. */
    fun unload()
}

/** Calculs purs des fondus (testés en JVM). */
internal object FadeMath {
    /**
     * Échange de basses : deux lignes de basse qui cohabitent dix
     * secondes, c'est ce qui rend un mix boueux. Le sortant perd ses graves
     * (jusqu'à −15 dB) entre 25 % et 55 % du fondu, l'entrant — parti sans
     * — les reçoit entre 35 % et 65 % : une seule ligne de basse à la fois.
     */
    const val BASS_SWAP_DB = -15f

    private const val HALF_PI = (PI / 2).toFloat()

    /** Gain de l'entrant à la progression [x] : sinus. */
    fun inGain(x: Float): Float = sin(x.coerceIn(0f, 1f) * HALF_PI).coerceIn(0f, 1f)

    /** Gain du sortant : cosinus — inGain² + outGain² = 1 à tout instant. */
    fun outGain(x: Float): Float = cos(x.coerceIn(0f, 1f) * HALF_PI).coerceIn(0f, 1f)

    private fun ramp01(x: Float, from: Float, to: Float): Float =
        ((x - from) / (to - from)).coerceIn(0f, 1f)

    /** Coupe des graves du SORTANT (dB ≤ 0), par pas de 1 dB. */
    fun outBassCutDb(x: Float): Int =
        (BASS_SWAP_DB * ramp01(x, 0.25f, 0.55f)).roundToInt()

    /** Coupe des graves de l'ENTRANT (dB ≤ 0), par pas de 1 dB. */
    fun inBassCutDb(x: Float): Int =
        (BASS_SWAP_DB * (1f - ramp01(x, 0.35f, 0.65f))).roundToInt()

    /**
     * Durée effective d'un fondu de [requestedMs] quand il reste
     * [remainingRealMs] à jouer au sortant : le fondu ne déborde JAMAIS de
     * la fin du fichier — le sortant est à zéro avant d'y arriver, avec une
     * marge (la fin encodée réelle précède souvent la durée annoncée).
     * @return 0 quand il ne reste pas de quoi fondre : arrivée franche.
     */
    fun effectiveFadeMs(requestedMs: Long, remainingRealMs: Long?): Long {
        if (remainingRealMs == null) return requestedMs.coerceAtLeast(0L)
        val guard = if (remainingRealMs >= 3_000L) END_GUARD_MS else END_GUARD_SHORT_MS
        val eff = minOf(requestedMs, remainingRealMs - guard)
        return if (eff < MIN_FADE_MS) 0L else eff
    }

    /** Marge gardée avant la fin du fichier du sortant. */
    const val END_GUARD_MS = 750L

    /** Même marge quand il reste moins de 3 s (geste en toute fin de morceau). */
    const val END_GUARD_SHORT_MS = 250L

    /** En deçà, un fondu croisé n'a plus de sens. */
    const val MIN_FADE_MS = 150L
}
