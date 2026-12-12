package com.pulsemix.app.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import kotlin.math.abs

/**
 * Tests du moteur de transitions « deux platines » ([DeckEngine]).
 *
 * Ce que ces tests PROUVENT, sur de fausses platines et une fausse horloge :
 * l'invariant qui rend saccades et décalages impossibles à l'amorce d'une
 * transition — **une platine qui s'entend ne reçoit jamais ni chargement,
 * ni lancement, ni arrêt**. Les fausses platines lèvent une erreur à la
 * moindre commande de ce genre reçue alors qu'elles sont audibles : chaque
 * scénario ci-dessous (fondu nominal, geste en plein fondu, abandon, pause,
 * coupe…) vérifie donc l'invariant à chaque pas, en plus de ce qu'il
 * affirme explicitement.
 */
class DeckEngineTest {

    // ------------------------------------------------------------ le banc

    private class FakeDeck(val index: Int) : DeckPort {
        lateinit var rig: Rig

        /** Temps d'ouverture du fichier, puis d'amorçage de la sortie. */
        var loadDelayMs = 100L
        var startDelayMs = 60L
        var failOnLoad = false

        /** État imposé par le test (fin naturelle, erreur…). */
        var forced: DeckState? = null

        /** Instant où le morceau tenu se termine ; null : durée inconnue. */
        var endAt: Long? = null

        var target: DeckTarget? = null
        var loaded = false
        var outgoing = false
        var lastOutGain = 1f
        val outGains = ArrayList<Float>()
        val calls = ArrayList<String>()
        var unloadedAt = -1L

        private var loadedAt = 0L
        private var playedAt = -1L
        private var alreadySounding = false

        /** Échec constaté au chargement : il tient jusqu'au prochain. */
        private var failed = false

        /** Vrai si cette platine s'entend à cet instant. */
        private fun audible(): Boolean =
            rig.engine.active == index || (outgoing && lastOutGain > 0f)

        private fun mustBeSilent(what: String) {
            if (audible()) {
                throw AssertionError("$what sur la platine $index alors qu'elle s'entend")
            }
        }

        override fun load(target: DeckTarget) {
            mustBeSilent("load")
            calls += "load"
            this.target = target
            loaded = true
            outgoing = false
            alreadySounding = false
            forced = null
            endAt = null
            failed = failOnLoad
            loadedAt = rig.now
            playedAt = -1L
        }

        override fun play() {
            mustBeSilent("play")
            calls += "play"
            playedAt = rig.now
        }

        override fun state(): DeckState {
            forced?.let { return it }
            val e = endAt
            return when {
                !loaded -> DeckState.EMPTY
                failed -> DeckState.FAILED
                e != null && rig.now >= e -> DeckState.DONE
                alreadySounding -> DeckState.SOUNDING
                rig.now - loadedAt < loadDelayMs -> DeckState.LOADING
                playedAt < 0L -> DeckState.READY
                rig.now - playedAt >= startDelayMs -> DeckState.SOUNDING
                else -> DeckState.READY
            }
        }

        override fun remainingRealMs(): Long? = endAt?.let { (it - rig.now).coerceAtLeast(0L) }

        override fun beginOutgoing() {
            calls += "beginOutgoing"
            loaded = true
            outgoing = true
            alreadySounding = true
            lastOutGain = 1f
            outGains.clear()
        }

        override fun setOutGain(gain: Float) {
            assertTrue("gain hors bornes : $gain", gain in 0f..1f)
            lastOutGain = gain
            outGains += gain
        }

        override fun unload() {
            mustBeSilent("unload")
            calls += "unload"
            loaded = false
            outgoing = false
            alreadySounding = false
            target = null
            unloadedAt = rig.now
        }
    }

    private class FakeHost : DeckEngine.Host {
        lateinit var rig: Rig
        var confirmResult = true
        var onSwappedHook: (() -> Unit)? = null

        val swaps = ArrayList<Pair<Int, Int>>()
        val swapAt = ArrayList<Long>()
        val fades = ArrayList<Long>()
        val prearmed = ArrayList<Boolean>()
        val startLags = ArrayList<Long>()
        val abandoned = ArrayList<Pair<DeckEngine.Request, String>>()
        val bass = arrayOf(ArrayList<Int>(), ArrayList<Int>())
        val mainGains = ArrayList<Float>()

        override fun onMainGain() {
            mainGains += rig.engine.mainGain
        }

        override fun onBassCut(deck: Int, db: Int) {
            bass[deck] += db
        }

        override fun confirm(req: DeckEngine.Request): Boolean = confirmResult

        override fun onSwapped(req: DeckEngine.Request, from: Int, to: Int) {
            // À l'instant de l'échange : l'entrant sonne déjà (muet), le
            // sortant n'a reçu qu'un changement d'étiquette.
            assertEquals(DeckState.SOUNDING, rig.decks[to].state())
            assertEquals(0f, rig.engine.mainGain, 0f)
            assertEquals(to, rig.engine.active)
            swaps += from to to
            swapAt += rig.now
            onSwappedHook?.invoke()
        }

        override fun onFadeStarted(
            req: DeckEngine.Request,
            fadeMs: Long,
            prearmed: Boolean,
            startLagMs: Long
        ) {
            fades += fadeMs
            this.prearmed += prearmed
            startLags += startLagMs
        }

        override fun onAbandoned(req: DeckEngine.Request, reason: String) {
            abandoned += req to reason
        }

        override fun needTicks() {}
    }

    /** Deux fausses platines, la 0 active et en lecture, et le moteur. */
    private class Rig(remainingMs: Long? = 60_000L) {
        var now = 0L
        val decks = listOf(FakeDeck(0), FakeDeck(1))
        val host = FakeHost()
        val engine: DeckEngine

        init {
            decks.forEach { it.rig = this }
            host.rig = this
            decks[0].endAt = remainingMs
            engine = DeckEngine(decks, host) { now }
        }

        /** Fait tourner le moteur [ms] ms, un pas toutes les 20 ms. */
        fun run(ms: Long, each: () -> Unit = {}) {
            var t = 0L
            while (t < ms) {
                now += TICK
                t += TICK
                engine.tick()
                each()
            }
        }

        fun target(key: String, index: Int = 1, pos: Long = 0L) =
            DeckTarget(key, index, pos, payload = key)

        fun auto(key: String = "b", fadeMs: Long = 10_000L) =
            DeckEngine.Request(target(key), fadeMs, bassSwap = true, fromGesture = false, watchdogMs = 6_000L)

        fun gesture(key: String = "b", fadeMs: Long = 2_500L, index: Int = 1, pos: Long = 0L) =
            DeckEngine.Request(target(key, index, pos), fadeMs, bassSwap = false, fromGesture = true, watchdogMs = 2_500L)

        companion object {
            const val TICK = 20L
        }
    }

    // ------------------------------------------------- le fondu nominal

    @Test
    fun `fondu nominal - la platine active n est jamais touchee, l echange attend que l entrant sonne`() {
        val r = Rig()
        r.engine.request(r.auto())
        // Tant que l'entrant ne sonne pas : rien n'a bougé côté actif
        r.run(140) {
            assertEquals(0, r.engine.active)
            assertEquals(1f, r.engine.mainGain, 0f)
            assertTrue(r.decks[0].calls.isEmpty())
            assertTrue(r.host.swaps.isEmpty())
        }
        r.run(40)
        // L'entrant a été chargé, lancé, et seulement ALORS les rôles changent
        assertEquals(listOf("load", "play"), r.decks[1].calls)
        assertEquals(listOf(0 to 1), r.host.swaps)
        assertEquals(1, r.engine.active)
        assertTrue(r.engine.fading)
        assertEquals(listOf(10_000L), r.host.fades)
        // La platine sortante n'a reçu QUE son changement de rôle
        assertEquals(listOf("beginOutgoing"), r.decks[0].calls)

        // Tout le fondu : puissance constante, rampes monotones
        var lastIn = 0f
        var lastOut = 1f
        r.run(9_980) {
            val gin = r.engine.mainGain
            val gout = r.decks[0].lastOutGain
            assertTrue("l'entrant redescend", gin >= lastIn)
            assertTrue("le sortant remonte", gout <= lastOut)
            assertEquals(1f, gin * gin + gout * gout, 1e-3f)
            lastIn = gin
            lastOut = gout
        }
        r.run(40)
        // Fin : le sortant est à zéro PUIS vidé ; l'actif est à plein gain
        assertEquals(listOf("beginOutgoing", "unload"), r.decks[0].calls)
        assertEquals(0f, r.decks[0].outGains.last(), 0f)
        assertEquals(1f, r.engine.mainGain, 0f)
        assertFalse(r.engine.fading)
        assertFalse(r.engine.busy)
        assertTrue(r.host.abandoned.isEmpty())
    }

    @Test
    fun `le fondu ne deborde jamais de la fin du fichier sortant`() {
        // Il reste 5 s au morceau en cours ; réglage de 10 s
        val r = Rig(remainingMs = 5_000L)
        r.engine.request(r.auto(fadeMs = 10_000L))
        r.run(6_000)
        val swapAt = r.host.swapAt.single()
        // Borné par ce qu'il restait à l'échange, moins la marge de fin
        assertEquals(5_000L - swapAt - FadeMath.END_GUARD_MS, r.host.fades.single())
        // Le sortant est vidé AVANT la fin de son fichier, à gain nul
        assertTrue(r.decks[0].unloadedAt in 1 until 5_000L - 500L)
        assertEquals(0f, r.decks[0].outGains.last(), 0f)
        assertEquals(1f, r.engine.mainGain, 0f)
    }

    @Test
    fun `sortant qui finit avant la fin du fondu - retire aussitot, l entrant poursuit sa montee`() {
        val r = Rig(remainingMs = null) // durée inconnue : fondu non borné
        r.engine.request(r.auto(fadeMs = 10_000L))
        r.run(3_000)
        assertTrue(r.engine.fading)
        val before = r.engine.mainGain
        r.decks[0].forced = DeckState.DONE // fin naturelle (ou sortie de son morceau)
        r.run(20)
        assertFalse(r.engine.fading)
        assertEquals("unload", r.decks[0].calls.last())
        // La montée de l'entrant n'est ni coupée ni précipitée
        assertTrue(r.engine.mainGain >= before && r.engine.mainGain < 1f)
        r.run(8_000)
        assertEquals(1f, r.engine.mainGain, 0f)
        assertFalse(r.engine.busy)
    }

    @Test
    fun `sortant sans rien a tenir - arrivee franche, mais jamais de coupure nette`() {
        val r = Rig(remainingMs = 450L)
        r.engine.request(r.gesture())
        r.run(400)
        assertEquals(listOf(0L), r.host.fades) // pas de fondu croisé possible
        r.run(400)
        // Le sortant s'est effacé (gains décroissants jusqu'à zéro) ou a fini
        val gains = r.decks[0].outGains
        assertTrue(gains.zipWithNext().all { (a, b) -> b <= a })
        assertEquals(0f, gains.last(), 0f)
        assertEquals(1f, r.engine.mainGain, 0f)
        assertFalse(r.engine.busy)
    }

    @Test
    fun `un pas en retard saute des pas, il n etire pas le fondu`() {
        val r = Rig()
        r.engine.request(r.auto(fadeMs = 10_000L))
        r.run(1_160)
        val t0 = r.host.swapAt.single()
        // Le fil principal dort 3 s en plein fondu
        r.now += 3_000L
        r.engine.tick()
        val x = (r.now - t0) / 10_000f
        assertEquals(FadeMath.inGain(x), r.engine.mainGain, 1e-4f)
        assertEquals(FadeMath.outGain(x), r.decks[0].lastOutGain, 1e-4f)
        // …et le fondu finit à l'heure prévue
        r.run(t0 + 10_000L - r.now + 20L)
        assertFalse(r.engine.busy)
        assertEquals(1f, r.engine.mainGain, 0f)
    }

    // --------------------------------------------------- échange de basses

    @Test
    fun `echange de basses - une seule ligne de basse a la fois, tout revient a plat`() {
        val r = Rig()
        r.engine.request(r.auto(fadeMs = 10_000L))
        r.run(12_000)
        val incoming = r.host.bass[1]
        val outgoing = r.host.bass[0]
        // L'entrant arrive sans ses graves et les récupère
        assertEquals(-15, incoming.first())
        assertEquals(0, incoming.last())
        assertTrue(incoming.zipWithNext().all { (a, b) -> b >= a })
        // Le sortant les perd, puis son égaliseur est remis à plat une fois vidé
        assertEquals(-15, outgoing.min())
        assertEquals(0, outgoing.last())
    }

    @Test
    fun `fondu de geste - pas d echange de basses`() {
        val r = Rig()
        r.engine.request(r.gesture())
        r.run(4_000)
        assertTrue(r.host.bass[0].isEmpty())
        assertTrue(r.host.bass[1].isEmpty())
        assertEquals(1, r.engine.active)
    }

    // ------------------------------------------------------- pré-armement

    @Test
    fun `pre-armement - la reserve chargee d avance est reutilisee, sans rechargement`() {
        val r = Rig()
        assertTrue(r.engine.prearm(r.target("b")))
        r.run(5_000)
        assertEquals(listOf("load"), r.decks[1].calls)
        assertSame(r.decks[1].target, r.engine.armedTarget)
        // Redemander la même cible ne recharge rien
        assertTrue(r.engine.prearm(r.target("b")))
        assertEquals(listOf("load"), r.decks[1].calls)

        r.engine.request(r.auto("b"))
        r.run(100)
        assertEquals(listOf("load", "play"), r.decks[1].calls)
        assertEquals(listOf(true), r.host.prearmed)
        // Prête d'avance : l'échange n'a attendu que l'amorçage de la sortie
        assertTrue(r.host.swapAt.single() - 5_000L <= 100L)
    }

    @Test
    fun `geste vers le morceau pre-arme - la reserve est gardee et sert`() {
        val r = Rig()
        assertTrue(r.engine.prearm(r.target("b")))
        r.run(500)
        // Ce que fait l'hôte avant un geste : tout régler, réserve gardée
        r.engine.stop(gentle = true, keepArmed = true)
        assertNotNull(r.engine.armedTarget)
        r.engine.request(r.gesture("b"))
        r.run(200)
        assertEquals(listOf(0 to 1), r.host.swaps)
        assertEquals(listOf(true), r.host.prearmed)
        assertEquals(1, r.decks[1].calls.count { it == "load" })
        // Sans cette option, la réserve est vidée
        val r2 = Rig()
        assertTrue(r2.engine.prearm(r2.target("b")))
        r2.engine.stop(gentle = true)
        assertNull(r2.engine.armedTarget)
        assertEquals("unload", r2.decks[1].calls.last())
    }

    @Test
    fun `pre-armement d une autre cible - rechargee pour la bonne`() {
        val r = Rig()
        r.engine.prearm(r.target("b"))
        r.run(1_000)
        r.engine.request(r.gesture("c", index = 2))
        r.run(400)
        assertEquals(listOf("load", "load", "play"), r.decks[1].calls)
        assertEquals("c", r.decks[1].target?.key)
        assertEquals(listOf(false), r.host.prearmed)
    }

    @Test
    fun `pre-armement refuse pendant une transition, et vide par disarm`() {
        val r = Rig()
        r.engine.request(r.auto())
        assertFalse(r.engine.prearm(r.target("c", 2)))
        r.run(1_000)
        assertTrue(r.engine.fading)
        assertFalse(r.engine.prearm(r.target("c", 2)))
        r.run(11_000)
        // Fondu terminé : la platine 0 est la réserve
        assertTrue(r.engine.prearm(r.target("c", 2)))
        assertEquals("load", r.decks[0].calls.last())
        r.engine.disarm()
        assertEquals("unload", r.decks[0].calls.last())
        assertNull(r.engine.armedTarget)
    }

    @Test
    fun `pre-armement en echec - pas de rechargement en boucle, la demande retente une fois`() {
        val r = Rig()
        r.decks[1].failOnLoad = true
        assertTrue(r.engine.prearm(r.target("b")))
        assertFalse(r.engine.prearm(r.target("b")))
        assertFalse(r.engine.prearm(r.target("b")))
        assertEquals(listOf("load"), r.decks[1].calls)
        r.decks[1].failOnLoad = false
        r.engine.request(r.auto("b"))
        r.run(400)
        assertEquals(listOf("load", "load", "play"), r.decks[1].calls)
        assertEquals(1, r.engine.active)
    }

    // ------------------------------------------------- gestes en plein vol

    @Test
    fun `geste pendant un fondu - le sortant s efface d abord, puis sa platine ressert`() {
        val r = Rig()
        r.engine.request(r.auto(fadeMs = 10_000L))
        r.run(2_160)
        assertTrue(r.engine.fading)
        val outBefore = r.decks[0].lastOutGain
        assertTrue(outBefore > 0.5f)

        // « Suivant » en plein fondu : la platine sortante EST la réserve
        r.engine.request(r.gesture("c", index = 2))
        // Elle n'est pas rechargée tant qu'elle s'entend (la fausse platine
        // lèverait une erreur) : elle s'efface en 150 ms
        val n = r.decks[0].outGains.size
        r.run(200)
        val tailGains = r.decks[0].outGains.drop(n)
        assertTrue(tailGains.zipWithNext().all { (a, b) -> b <= a })
        assertEquals(0f, tailGains.last(), 0f)
        assertEquals(listOf("beginOutgoing", "unload", "load"), r.decks[0].calls)
        // L'actif (le morceau b) est remonté à plein gain entre-temps
        assertEquals(1f, r.engine.mainGain, 0f)

        r.run(400)
        // Second échange : la platine 0 redevient active, sur le morceau c
        assertEquals(listOf(0 to 1, 1 to 0), r.host.swaps)
        assertEquals(0, r.engine.active)
        assertEquals("c", r.decks[0].target?.key)
        r.run(3_000)
        assertFalse(r.engine.busy)
        assertEquals(1f, r.engine.mainGain, 0f)
    }

    @Test
    fun `deux demandes rapprochees - seule la derniere a lieu`() {
        val r = Rig()
        val first = r.gesture("b")
        r.engine.request(first)
        r.run(60)
        assertSame(first, r.engine.pendingRequest)
        r.engine.request(r.gesture("c", index = 2))
        r.run(400)
        assertEquals(listOf(0 to 1), r.host.swaps)
        assertEquals("c", r.decks[1].target?.key)
        assertTrue(r.host.abandoned.isEmpty())
    }

    @Test
    fun `cancelPending rend la demande et vide la reserve`() {
        val r = Rig()
        val req = r.gesture()
        r.engine.request(req)
        r.run(60)
        assertSame(req, r.engine.cancelPending())
        assertNull(r.engine.pendingRequest)
        assertEquals(listOf("load", "unload"), r.decks[1].calls)
        r.run(1_000)
        assertTrue(r.host.swaps.isEmpty())
        assertTrue(r.decks[0].calls.isEmpty())
        assertNull(r.engine.cancelPending())
    }

    // ----------------------------------------------------------- abandons

    @Test
    fun `fichier illisible - abandon, la platine active n a rien vu`() {
        val r = Rig()
        r.decks[1].failOnLoad = true
        val req = r.gesture()
        r.engine.request(req)
        r.run(100)
        assertSame(req, r.host.abandoned.single().first)
        assertEquals(listOf("load", "unload"), r.decks[1].calls)
        assertTrue(r.decks[0].calls.isEmpty())
        assertEquals(0, r.engine.active)
        assertEquals(1f, r.engine.mainGain, 0f)
        assertFalse(r.engine.busy)
    }

    @Test
    fun `fichier trop lent - le garde-fou abandonne a l heure`() {
        val r = Rig()
        r.decks[1].loadDelayMs = 60_000L
        r.engine.request(r.gesture()) // garde-fou : 2,5 s
        r.run(2_500)
        assertTrue(r.host.abandoned.isEmpty())
        r.run(40)
        assertEquals(
            "délai dépassé : le fichier ne s'est pas ouvert à temps",
            r.host.abandoned.single().second
        )
        assertEquals("unload", r.decks[1].calls.last())
        assertTrue(r.decks[0].calls.isEmpty())
    }

    /**
     * LA panne d'une version livrée : sur un téléphone, une platine lancée
     * met du temps à sortir du son (sa piste de sortie doit d'abord se
     * remplir). Le moteur abandonnait au bout de 1,5 s — plus aucun fondu.
     * Ce temps n'est pas une erreur : le moteur attend, et le fondu a lieu.
     */
    @Test
    fun `entrant long a sortir du son - le moteur attend, le fondu a lieu`() {
        val r = Rig()
        r.decks[1].startDelayMs = 2_000L
        r.engine.request(r.auto()) // délai de la demande : 6 s
        // Toute l'attente : rien n'a bougé, la platine active joue, intacte
        r.run(2_080) {
            assertEquals(0, r.engine.active)
            assertEquals(1f, r.engine.mainGain, 0f)
            assertTrue(r.decks[0].calls.isEmpty())
            assertTrue(r.host.abandoned.isEmpty())
        }
        r.run(60)
        assertEquals(listOf(0 to 1), r.host.swaps)
        assertEquals(listOf(10_000L), r.host.fades)
        assertEquals(listOf("load", "play"), r.decks[1].calls)
        // Le temps de démarrage est mesuré, pour le journal
        assertEquals(2_000f, r.host.startLags.single().toFloat(), 40f)
        assertTrue(r.host.abandoned.isEmpty())
    }

    @Test
    fun `geste - un entrant lent a sortir du son a quand meme son fondu`() {
        val r = Rig()
        r.decks[1].startDelayMs = 1_800L
        r.engine.request(r.gesture()) // délai de la demande : 2,5 s
        r.run(2_000)
        assertEquals(listOf(0 to 1), r.host.swaps)
        assertEquals(listOf(2_500L), r.host.fades)
        assertTrue(r.host.abandoned.isEmpty())
    }

    @Test
    fun `entrant qui ne sort jamais de son - abandon au delai de la demande, pas avant`() {
        val r = Rig()
        r.decks[1].startDelayMs = 60_000L
        r.engine.request(r.auto()) // délai de la demande : 6 s
        r.run(6_000) {
            assertTrue(r.host.abandoned.isEmpty())
            assertEquals(0, r.engine.active)
            assertEquals(1f, r.engine.mainGain, 0f)
        }
        r.run(40)
        assertEquals(
            "délai dépassé : l'entrant, lancé, n'a pas sorti de son",
            r.host.abandoned.single().second
        )
        assertEquals(listOf("load", "play", "unload"), r.decks[1].calls)
        assertTrue(r.decks[0].calls.isEmpty())
        assertTrue(r.host.swaps.isEmpty())
        assertEquals(0, r.engine.active)
        assertFalse(r.engine.busy)
    }

    @Test
    fun `transition devenue caduque - rien n est echange`() {
        val r = Rig()
        r.host.confirmResult = false
        r.engine.request(r.auto())
        r.run(400)
        assertEquals("caduque", r.host.abandoned.single().second)
        assertTrue(r.host.swaps.isEmpty())
        assertTrue(r.decks[0].calls.isEmpty())
        assertEquals("unload", r.decks[1].calls.last())
        assertEquals(0, r.engine.active)
    }

    // --------------------------------------------- arrêt, pause, reprise

    @Test
    fun `arret net - le sortant est mis a zero puis vide, plein gain sur l actif`() {
        val r = Rig()
        r.engine.request(r.auto())
        r.run(3_000)
        r.engine.stop(gentle = false)
        assertEquals(0f, r.decks[0].outGains.last(), 0f)
        assertEquals("unload", r.decks[0].calls.last())
        assertEquals(1f, r.engine.mainGain, 0f)
        assertFalse(r.engine.busy)
        assertEquals(0, r.host.bass[0].last())
        assertEquals(0, r.host.bass[1].last())
    }

    @Test
    fun `arret doux - le sortant s efface en 150 ms, sans saut`() {
        val r = Rig()
        r.engine.request(r.auto())
        r.run(3_000)
        val out0 = r.decks[0].lastOutGain
        val in0 = r.engine.mainGain
        val n = r.decks[0].outGains.size
        r.engine.stop(gentle = true)
        // Rien ne saute à l'instant de l'arrêt
        assertEquals(out0, r.decks[0].lastOutGain, 0f)
        assertEquals(in0, r.engine.mainGain, 0f)
        r.run(DeckEngine.SETTLE_MS + 20L)
        val g = r.decks[0].outGains.drop(n)
        assertTrue(g.zipWithNext().all { (a, b) -> b <= a })
        assertEquals(0f, g.last(), 0f)
        assertEquals("unload", r.decks[0].calls.last())
        assertEquals(1f, r.engine.mainGain, 0f)
        assertFalse(r.engine.busy)
    }

    @Test
    fun `arret pendant une transition en attente - la reserve est videe, rien n aura lieu`() {
        val r = Rig()
        r.engine.request(r.auto())
        r.run(120)
        r.engine.stop()
        assertEquals("unload", r.decks[1].calls.last())
        r.run(2_000)
        assertTrue(r.host.swaps.isEmpty())
        assertTrue(r.host.abandoned.isEmpty())
        assertFalse(r.engine.busy)
    }

    @Test
    fun `pause en plein fondu - tout descend, puis la pause, une seule fois`() {
        val r = Rig()
        r.engine.request(r.auto())
        r.run(3_000)
        var paused = 0
        r.engine.fadeOutAll(120L) {
            // À l'instant de la pause, plus rien ne s'entend
            assertEquals(0f, r.engine.mainGain, 0f)
            assertFalse(r.engine.fading)
            paused++
            r.engine.resetMainGain()
        }
        r.engine.fadeOutAll(120L) { fail("la pause en cours ne doit pas être doublée") }
        r.run(100)
        assertEquals(0, paused)
        r.run(40)
        assertEquals(1, paused)
        assertEquals("unload", r.decks[0].calls.last())
        assertEquals(1f, r.engine.mainGain, 0f) // prêt pour la reprise
        assertFalse(r.engine.busy)
    }

    @Test
    fun `pause pendant qu une transition attend - la pause a lieu, rien ne demarre derriere`() {
        val r = Rig()
        r.engine.request(r.auto())
        r.run(120) // réserve chargée et lancée, pas encore audible
        var paused = 0
        r.engine.fadeOutAll(120L) {
            paused++
            r.engine.stop() // l'hôte : une pause arrête tout ce qui est en vol
            r.engine.resetMainGain()
        }
        // L'entrant sonne à t = 160 ms, en pleine descente : sans garde,
        // l'échange aurait lieu et le morceau suivant partirait derrière
        // la pause.
        r.run(2_000)
        assertEquals(1, paused)
        assertTrue(r.host.swaps.isEmpty())
        assertTrue(r.host.abandoned.isEmpty())
        assertEquals(0, r.engine.active)
        assertEquals("unload", r.decks[1].calls.last())
        assertEquals(1f, r.engine.mainGain, 0f)
        assertFalse(r.engine.busy)
    }

    @Test
    fun `pause interrompue par un geste - la pause a lieu quand meme`() {
        val r = Rig()
        var paused = 0
        r.engine.fadeOutAll(120L) { paused++ }
        r.run(40)
        r.engine.stop(gentle = true)
        assertEquals(1, paused)
        r.run(400)
        assertEquals(1, paused)
    }

    @Test
    fun `reprise et saut direct - l actif remonte du silence, sans toucher aux platines`() {
        val r = Rig()
        r.engine.soloFadeIn(150L)
        assertEquals(0f, r.engine.mainGain, 0f)
        var last = 0f
        r.run(160) {
            assertTrue(r.engine.mainGain >= last)
            last = r.engine.mainGain
        }
        assertEquals(1f, r.engine.mainGain, 0f)
        assertFalse(r.engine.busy)
        assertTrue(r.decks[0].calls.isEmpty())
        assertTrue(r.decks[1].calls.isEmpty())
    }

    @Test
    fun `saut direct pendant un fondu - le sortant finit de s effacer, il n est pas coupe`() {
        val r = Rig()
        r.engine.request(r.auto())
        r.run(3_000)
        val n = r.decks[0].outGains.size
        r.engine.soloFadeIn(250L)
        r.run(300)
        val g = r.decks[0].outGains.drop(n)
        assertTrue(g.size >= 3) // une vraie rampe, pas un saut à zéro
        assertTrue(g.zipWithNext().all { (a, b) -> b <= a })
        assertEquals(0f, g.last(), 0f)
        assertEquals("unload", r.decks[0].calls.last())
        assertEquals(1f, r.engine.mainGain, 0f)
        assertFalse(r.engine.busy)
    }

    @Test
    fun `hote qui arrete tout pendant l echange - etat propre`() {
        // Focus audio refusé à la nouvelle platine : l'hôte coupe tout
        val r = Rig()
        r.host.onSwappedHook = { r.engine.stop() }
        r.engine.request(r.auto())
        r.run(400)
        assertEquals(1, r.engine.active)
        assertFalse(r.engine.fading)
        assertEquals("unload", r.decks[0].calls.last())
        assertEquals(1f, r.engine.mainGain, 0f)
        assertTrue(r.host.fades.isEmpty())
        r.run(100)
        assertFalse(r.engine.busy)
    }

    @Test
    fun `enchainements successifs - les platines alternent, toujours le meme invariant`() {
        val r = Rig()
        var expectedActive = 0
        repeat(6) { i ->
            r.engine.request(r.gesture("t$i", index = i + 1, fadeMs = 1_000L))
            r.run(1_600)
            expectedActive = 1 - expectedActive
            assertEquals(expectedActive, r.engine.active)
            assertFalse(r.engine.busy)
            assertEquals(1f, r.engine.mainGain, 0f)
            assertEquals("t$i", r.decks[expectedActive].target?.key)
        }
        assertEquals(6, r.host.swaps.size)
        assertTrue(r.host.abandoned.isEmpty())
    }

    // ---------------------------------------------------------- FadeMath

    @Test
    fun `courbes - puissance constante d un bout a l autre`() {
        assertEquals(0f, FadeMath.inGain(0f), 0f)
        assertEquals(1f, FadeMath.inGain(1f), 1e-6f)
        assertEquals(1f, FadeMath.outGain(0f), 0f)
        assertEquals(0f, FadeMath.outGain(1f), 0f)
        for (i in 0..100) {
            val x = i / 100f
            val a = FadeMath.inGain(x)
            val b = FadeMath.outGain(x)
            assertTrue(a in 0f..1f && b in 0f..1f)
            assertEquals(1f, a * a + b * b, 1e-4f)
        }
        // Hors bornes : saturé, jamais négatif ni supérieur à 1
        assertEquals(1f, FadeMath.inGain(3f), 1e-6f)
        assertEquals(0f, FadeMath.outGain(3f), 0f)
        assertEquals(0f, FadeMath.inGain(-1f), 0f)
    }

    @Test
    fun `echange de basses - rampes du sortant et de l entrant`() {
        assertEquals(0, FadeMath.outBassCutDb(0f))
        assertEquals(0, FadeMath.outBassCutDb(0.25f))
        assertEquals(-15, FadeMath.outBassCutDb(0.55f))
        assertEquals(-15, FadeMath.outBassCutDb(1f))
        assertEquals(-15, FadeMath.inBassCutDb(0f))
        assertEquals(-15, FadeMath.inBassCutDb(0.35f))
        assertEquals(0, FadeMath.inBassCutDb(0.65f))
        assertEquals(0, FadeMath.inBassCutDb(1f))
        // Au milieu, les deux sont creusés : jamais deux lignes de basse pleines
        assertTrue(abs(FadeMath.outBassCutDb(0.5f)) + abs(FadeMath.inBassCutDb(0.5f)) >= 15)
    }

    @Test
    fun `duree effective - bornee par le reste du sortant`() {
        // Largement de quoi fondre : le réglage
        assertEquals(10_000L, FadeMath.effectiveFadeMs(10_000L, 60_000L))
        // Durée inconnue : le réglage
        assertEquals(10_000L, FadeMath.effectiveFadeMs(10_000L, null))
        // Fin proche : le reste moins la marge
        assertEquals(5_000L - FadeMath.END_GUARD_MS, FadeMath.effectiveFadeMs(10_000L, 5_000L))
        // Toute fin de morceau : marge courte
        assertEquals(1_000L - FadeMath.END_GUARD_SHORT_MS, FadeMath.effectiveFadeMs(2_500L, 1_000L))
        // Plus de quoi fondre : arrivée franche
        assertEquals(0L, FadeMath.effectiveFadeMs(2_500L, 300L))
        assertEquals(0L, FadeMath.effectiveFadeMs(2_500L, 0L))
        // Le fondu se termine toujours avant la fin du fichier
        for (rem in 0L..20_000L step 137L) {
            val eff = FadeMath.effectiveFadeMs(10_000L, rem)
            assertTrue(eff == 0L || eff <= rem - FadeMath.END_GUARD_SHORT_MS)
        }
    }
}
