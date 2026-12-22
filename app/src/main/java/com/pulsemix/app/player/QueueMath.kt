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
}
