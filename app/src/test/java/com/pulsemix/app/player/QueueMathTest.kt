package com.pulsemix.app.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tests du glissement des bornes de phases quand un morceau est déplacé
 * dans la file (QueueMath, extrait de PlayerCore). Une borne fausse ne
 * plante rien : elle décale silencieusement l'affichage de la phase en
 * cours, ou laisse une phase commencer hors de la file (bouton mort).
 */
class QueueMathTest {

    @Test
    fun `deplacement vers l avant - les bornes traversees reculent d un cran`() {
        // Phases [0..2], [3..5], [6..] ; le morceau 1 part en position 4 :
        // la borne 3 (traversée) glisse à 2, la borne 6 (au-delà) ne bouge pas
        assertEquals(
            listOf(0, 2, 6),
            QueueMath.shiftPhaseStartsForMove(listOf(0, 3, 6), from = 1, to = 4, queueSize = 9)
        )
    }

    @Test
    fun `deplacement vers l arriere - les bornes traversees avancent d un cran`() {
        // Le morceau 4 remonte en position 1 : la borne 3 glisse à 4
        assertEquals(
            listOf(0, 4, 6),
            QueueMath.shiftPhaseStartsForMove(listOf(0, 3, 6), from = 4, to = 1, queueSize = 9)
        )
    }

    @Test
    fun `deplacement local - aucune borne traversee, rien ne bouge`() {
        assertEquals(
            listOf(0, 3, 6),
            QueueMath.shiftPhaseStartsForMove(listOf(0, 3, 6), from = 4, to = 5, queueSize = 9)
        )
    }

    @Test
    fun `la borne ne sort jamais de la file`() {
        // Dernière phase réduite à son unique morceau (index 5, file de 6) :
        // le remonter ferait passer sa borne à 6, hors de la file — elle
        // doit rester bornée au dernier index valide.
        val shifted = QueueMath.shiftPhaseStartsForMove(
            listOf(0, 5), from = 5, to = 1, queueSize = 6
        )
        assertEquals(2, shifted.size)
        assertTrue(shifted.all { it in 0..5 })
    }

    @Test
    fun `sans phases - liste vide inchangee`() {
        assertEquals(
            emptyList<Int>(),
            QueueMath.shiftPhaseStartsForMove(emptyList(), from = 0, to = 3, queueSize = 5)
        )
    }

    @Test
    fun `aller-retour - revenir a la position d origine restaure les bornes`() {
        val starts = listOf(0, 3, 6)
        val once = QueueMath.shiftPhaseStartsForMove(starts, from = 1, to = 7, queueSize = 9)
        val back = QueueMath.shiftPhaseStartsForMove(once, from = 7, to = 1, queueSize = 9)
        assertEquals(starts, back)
    }

    /** Joue « lire ensuite » sur une file nommée ; rend (file, ordre). */
    private fun playNext(
        queue: List<String>, order: List<Int>, cur: String, vararg added: String
    ): Pair<List<String>, List<Int>> {
        val removed = queue.indices.filter { queue[it] in added }.toSet()
        val kept = queue.filter { it !in added }
        val target = kept.indexOf(cur) + 1
        val newQueue = kept.take(target) + added + kept.drop(target)
        return newQueue to QueueMath.playNextOrder(
            order, queue.indexOf(cur), removed, target, added.size
        )
    }

    private fun Pair<List<String>, List<Int>>.played() = second.map { first[it] }

    @Test
    fun `lire ensuite deux fois en aleatoire - le premier passe derriere le second`() {
        // Lecture : c (déjà joué), a (en cours), d, b
        val one = playNext(listOf("a", "b", "c", "d"), listOf(2, 0, 3, 1), "a", "x")
        assertEquals(listOf("c", "a", "x", "d", "b"), one.played())
        val two = playNext(one.first, one.second, "a", "y")
        assertEquals(listOf("c", "a", "y", "x", "d", "b"), two.played())
    }

    @Test
    fun `lire ensuite en aleatoire - morceaux deja dans la file deplaces`() {
        val queue = listOf("a", "b", "c", "d")
        val one = playNext(queue, listOf(3, 2, 0, 1), "c", "b")
        assertEquals(listOf("d", "c", "b", "a"), one.played())
        // Le bloc remonte aussi un morceau déjà joué, placé avant ou après
        val two = playNext(one.first, one.second, "c", "d", "a")
        assertEquals(listOf("c", "d", "a", "b"), two.played())
    }

    @Test
    fun `aleatoire neuf - le morceau lance est toujours le premier`() {
        for (cur in listOf(0, 1623, 1999)) {
            val order = QueueMath.freshShuffle(2000, cur)
            assertEquals(cur, order.first())
            assertEquals((0 until 2000).toList(), order.sorted())
        }
        assertEquals(listOf(0), QueueMath.freshShuffle(1, 0))
    }

    @Test
    fun `reprise - l'ordre aleatoire sauvegarde est rendu tel quel`() {
        val saved = listOf(3, 0, 2, 1)
        assertEquals(saved, QueueMath.restoreOrder(saved, listOf(0, 1, 2, 3)))
    }

    @Test
    fun `reprise - un morceau disparu ne derange pas l'ordre des autres`() {
        // File a b c d, lue d a c b ; b a quitté la bibliothèque
        val order = QueueMath.restoreOrder(listOf(3, 0, 2, 1), listOf(0, 2, 3))
        assertEquals(listOf(2, 0, 1), order)
    }

    @Test
    fun `reprise - ordre absent ou incoherent refuse`() {
        assertEquals(null, QueueMath.restoreOrder(emptyList(), listOf(0, 1)))
        assertEquals(null, QueueMath.restoreOrder(listOf(0), listOf(0, 1)))
        assertEquals(null, QueueMath.restoreOrder(listOf(0, 0), listOf(0, 1)))
    }

    @Test
    fun `affichage - ordre de lecture s'il colle a la file, sinon la file`() {
        assertEquals(listOf(2, 0, 1), QueueMath.displayRows(3, listOf(2, 0, 1)))
        assertEquals(listOf(0, 1, 2), QueueMath.displayRows(3, emptyList()))
        assertEquals(listOf(0, 1, 2), QueueMath.displayRows(3, listOf(1, 0)))
    }

    @Test
    fun `lancement - le morceau choisi est le n° 1, rien n'est perdu`() {
        val list = listOf("a", "b", "c", "d")
        assertEquals(listOf("c", "d", "a", "b"), QueueMath.startingFrom(list, 2))
        assertEquals(listOf("d", "a", "b", "c"), QueueMath.startingFrom(list, 3))
        assertEquals(list, QueueMath.startingFrom(list, 0))
        assertEquals(list, QueueMath.startingFrom(list, 9))
        assertEquals(emptyList<String>(), QueueMath.startingFrom(emptyList<String>(), 0))
    }
}
