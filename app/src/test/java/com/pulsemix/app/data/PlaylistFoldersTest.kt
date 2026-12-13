package com.pulsemix.app.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Rangement des sets enregistrés automatiquement dans leur dossier. */
class PlaylistFoldersTest {

    @Test
    fun `nom automatique reconnu avec ou sans secondes`() {
        assertTrue(PlaylistStore.isAutoSetName("Set du 13/12/2026 21:04:55"))
        assertTrue(PlaylistStore.isAutoSetName("Set du 13/12/2026 21:04"))
        assertFalse(PlaylistStore.isAutoSetName("Set du samedi"))
        assertFalse(PlaylistStore.isAutoSetName("Mon Set du 13/12/2026 21:04:55"))
    }

    @Test
    fun `nettoyage - seuls les sets automatiques sont deplaces`() {
        val tidy = PlaylistStore.tidyAutoSets(
            listOf(
                Playlist("Chill", listOf("a")),
                Playlist("Set du 01/02/2026 10:11:12", listOf("b")),
                Playlist("Set du 03/02/2026 10:11:12", listOf("c"), "Autre")
            )
        )
        assertNull(tidy[0].folder)
        assertEquals(PlaylistStore.SETS_FOLDER, tidy[1].folder)
        assertEquals("Autre", tidy[2].folder)
    }
}
