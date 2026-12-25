package com.pulsemix.app.player

/**
 * Arithmétique pure de la file de lecture, extraite de [PlayerCore] pour
 * être testable en JVM : PlayerCore est un objet à l'initialisation
 * lourde (ExoPlayer, Handler…) impossible à charger hors Android, alors
 * que ces formules-là décident silencieusement de l'affichage des phases.
 */
object QueueMath {

    /**
     * Bornes des phases d'un mix après déplacement d'un morceau [from] →
     * [to] : les débuts de phase entre les deux glissent d'un cran. Sans
     * ça, l'affichage de la phase en cours dérivait à chaque réordonnement.
     *
     * Chaque borne est ramenée dans [0, queueSize - 1] : déplacer l'unique
     * morceau d'une dernière phase la laisserait commencer APRÈS la fin de
     * la file — « suivant » viserait un index inexistant, que le lecteur
     * ignore en silence (bouton mort).
     */
    fun shiftPhaseStartsForMove(
        starts: List<Int>,
        from: Int,
        to: Int,
        queueSize: Int
    ): List<Int> {
        if (starts.isEmpty()) return starts
        val last = (queueSize - 1).coerceAtLeast(0)
        return starts.map { s ->
            when {
                from < s && s <= to -> s - 1
                to < s && s <= from -> s + 1
                else -> s
            }.coerceIn(0, last)
        }
    }

    /**
     * Ordre de lecture aléatoire après « lire ensuite » : les morceaux
     * programmés suivent celui en cours, tous les autres gardent leur
     * ordre relatif — un morceau programmé juste avant passe donc derrière
     * le nouveau, au lieu d'être rebrassé avec le reste.
     *
     * [oldOrder], [cur] et [removed] (occurrences retirées pour être
     * réinsérées) sont des rangs d'AVANT la modification ; [target] est le
     * rang d'insertion une fois les retraits faits, [count] le nombre de
     * morceaux insérés.
     */
    fun playNextOrder(
        oldOrder: List<Int>,
        cur: Int,
        removed: Set<Int>,
        target: Int,
        count: Int
    ): List<Int> {
        val inserted = (target until target + count).toList()
        return oldOrder.filter { it !in removed }.flatMap { old ->
            val kept = old - removed.count { it < old }
            val now = if (kept >= target) kept + count else kept
            if (old == cur) listOf(now) + inserted else listOf(now)
        }
    }

    /**
     * [list] déroulée à partir du rang [start], ce qui précédait étant
     * reporté à la fin : le morceau lancé est le n° 1 de la file. Garder
     * la liste telle quelle le numérotait à son rang dans la bibliothèque
     * (« 694e » dès le premier titre), derrière des centaines de morceaux
     * estompés comme « déjà joués » et jamais entendus.
     */
    fun <T> startingFrom(list: List<T>, start: Int): List<T> =
        if (start !in 1 until list.size) list else list.drop(start) + list.take(start)

    /**
     * Ordre aléatoire tout neuf pour une file de [size] morceaux : [cur]
     * (celui qui joue) en tête, le reste brassé. Laisser le lecteur tirer
     * l'ordre seul plaçait [cur] n'importe où — la file annonçait « 1623e »
     * et estompait comme « déjà joués » des morceaux jamais entendus.
     */
    fun freshShuffle(
        size: Int, cur: Int, random: kotlin.random.Random = kotlin.random.Random
    ): List<Int> = listOf(cur) + (0 until size).filter { it != cur }.shuffled(random)

    /** [order] contient-il exactement une fois chaque rang de 0 à [size] - 1 ? */
    fun isPermutation(order: List<Int>, size: Int): Boolean =
        order.size == size && order.all { it in 0 until size } && order.toSet().size == size

    /**
     * Rangs de la file dans l'ordre où les AFFICHER : l'ordre de lecture
     * aléatoire s'il correspond bien à la file, sinon la file telle quelle.
     */
    fun displayRows(size: Int, playOrder: List<Int>): List<Int> =
        if (isPermutation(playOrder, size)) playOrder else (0 until size).toList()

    /**
     * Ordre aléatoire sauvegardé, transposé sur la file restaurée : [kept]
     * donne, pour chaque morceau encore présent, son rang dans la file
     * d'AVANT (des morceaux ont pu quitter la bibliothèque entre-temps).
     * Null si l'ordre sauvegardé est absent ou ne couvre pas la file.
     */
    fun restoreOrder(savedOrder: List<Int>, kept: List<Int>): List<Int>? {
        val newRank = HashMap<Int, Int>()
        kept.forEachIndexed { now, old -> newRank[old] = now }
        return savedOrder.mapNotNull { newRank[it] }
            .takeIf { it.isNotEmpty() && isPermutation(it, kept.size) }
    }
}
