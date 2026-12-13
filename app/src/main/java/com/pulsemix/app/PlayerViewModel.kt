package com.pulsemix.app

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.pulsemix.app.data.Track
import com.pulsemix.app.library.AnalysisService
import com.pulsemix.app.library.LibraryScanner
import com.pulsemix.app.mix.MixEngine
import com.pulsemix.app.player.PlayerCore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class PlayerViewModel(app: Application) : AndroidViewModel(app) {

    private val store = Graph.store

    val tracks = store.tracks
    val folders = store.folders
    val scanProgress = LibraryScanner.progress

    val mode = PlayerCore.mode
    val currentTrack = PlayerCore.currentTrack
    val nextTrack = PlayerCore.nextTrack
    val launchMessage = PlayerCore.launchMessage
    val isPlaying = PlayerCore.isPlaying
    val progress = PlayerCore.progress
    val shuffle = PlayerCore.shuffle
    val planName = PlayerCore.planName
    val phaseNames = PlayerCore.phaseNames
    val currentPhase = PlayerCore.currentPhase
    val skipIntros = PlayerCore.skipIntros
    val normalizeVolume = PlayerCore.normalizeVolume
    val eqBands = PlayerCore.eqBands
    val sleepRemainingMs = PlayerCore.sleepRemainingMs
    val queue = PlayerCore.queue

    /** Rang du morceau en cours dans la file (-1 si inconnu). */
    val currentIndex = PlayerCore.currentIndex

    // ------------------------------------------------------------ réveils
    private val alarmClock = com.pulsemix.app.player.AlarmClock
    private val calendarAlarms = com.pulsemix.app.player.CalendarAlarms

    val alarms = alarmClock.alarms
    val alarmRamp = alarmClock.rampMinutes
    val alarmProgressive = alarmClock.progressive
    /** État de l'armement des réveils (prochaine sonnerie, anomalie). */
    val alarmArmedInfo = alarmClock.armedInfo

    /** Nouveau réveil ; rend son id (l'écran l'ouvre déplié). */
    fun addAlarm(): Int = alarmClock.addAlarm(getApplication())
    fun updateAlarm(alarm: com.pulsemix.app.player.Alarm) =
        alarmClock.updateAlarm(getApplication(), alarm)
    fun deleteAlarm(id: Int) = alarmClock.deleteAlarm(getApplication(), id)
    fun duplicateAlarm(id: Int): Int? = alarmClock.duplicateAlarm(getApplication(), id)
    fun restoreAlarm(alarm: com.pulsemix.app.player.Alarm, index: Int) =
        alarmClock.restoreAlarm(getApplication(), alarm, index)
    fun toggleSkipNext(id: Int) = alarmClock.toggleSkipNext(getApplication(), id)
    fun setAlarmRamp(minutes: Int) = alarmClock.setRamp(getApplication(), minutes)

    /** Réveil progressif : la file du réveil part du calme vers l'énergique. */
    fun setAlarmProgressive(enabled: Boolean) =
        alarmClock.setProgressive(getApplication(), enabled)

    // Agenda
    val calendarEnabled = calendarAlarms.enabled
    val calendarConfigs = calendarAlarms.configs
    val calendarNext = calendarAlarms.next

    fun calendarPermission(): Boolean = calendarAlarms.hasPermission(getApplication())

    suspend fun listCalendars(): List<com.pulsemix.app.player.CalendarAlarms.CalendarInfo> =
        withContext(Dispatchers.IO) { calendarAlarms.listCalendars(getApplication()) }

    fun setCalendarEnabled(on: Boolean) {
        calendarAlarms.setEnabled(getApplication(), on)
        alarmClock.schedule(getApplication())
    }

    fun setCalendarConfig(cfg: com.pulsemix.app.player.CalendarConfig) {
        calendarAlarms.setConfig(getApplication(), cfg)
        alarmClock.schedule(getApplication())
    }

    /** Permission d'agenda tout juste accordée : suivi + ré-armement. */
    fun onCalendarPermissionGranted() {
        calendarAlarms.observe(getApplication())
        alarmClock.schedule(getApplication())
    }

    /**
     * Analyse automatique des nouveaux morceaux (démarrage, dossier ajouté,
     * import…). Désactivée, ces scans ne font qu'indexer : l'analyse se lance
     * au bouton de la bibliothèque ou morceau par morceau.
     * Déclarée AVANT init : le scan de démarrage la lit, parfois tout de
     * suite (Main.immediate, bibliothèque déjà chargée).
     */
    val autoAnalysis = kotlinx.coroutines.flow.MutableStateFlow(
        app.getSharedPreferences("settings", android.content.Context.MODE_PRIVATE)
            .getBoolean("autoAnalysis", true)
    )

    fun setAutoAnalysis(enabled: Boolean) {
        autoAnalysis.value = enabled
        getApplication<Application>()
            .getSharedPreferences("settings", android.content.Context.MODE_PRIVATE)
            .edit().putBoolean("autoAnalysis", enabled).apply()
    }

    init {
        // Playlists intelligentes : chargement des règles persistées
        // (idempotent, le ViewModel peut être recréé à la rotation).
        com.pulsemix.app.data.SmartPlaylists.init(getApplication())
        // Scan automatique au démarrage : rafraîchit la bibliothèque, restaure
        // les sauvegardes des dossiers si besoin et les maintient à jour.
        viewModelScope.launch {
            store.loaded.first { it }
            if (folders.value.isNotEmpty()) rescan()
        }
    }

    fun onFolderPicked(uri: Uri) {
        store.addFolder(uri.toString())
        viewModelScope.launch(Dispatchers.IO) { store.save() }
        rescan()
    }

    fun removeFolder(uri: String) {
        store.removeFolder(uri)
        // Accès au dossier rendu au système : il n'est plus utilisé
        try {
            getApplication<Application>().contentResolver.releasePersistableUriPermission(
                Uri.parse(uri),
                android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
        } catch (_: Exception) {
        }
        // Dernier dossier retiré : le scan (qui purge les morceaux hors
        // dossiers) ne tourne pas sans dossier — ses morceaux restaient
        // tous dans la bibliothèque. Re-choisir le dossier restaure les
        // analyses depuis sa sauvegarde.
        if (store.folders.value.isEmpty()) store.retainOnly(emptySet())
        viewModelScope.launch(Dispatchers.IO) { store.save() }
        rescan()
    }

    /** Scan déclenché tout seul : analyse seulement si l'option est active. */
    fun rescan() = rescan(analyze = autoAnalysis.value)

    fun rescan(analyze: Boolean) {
        if (folders.value.isEmpty()) return
        // Service en avant-plan : l'analyse continue appli quittée/écran éteint
        AnalysisService.start(getApplication(), analyze = analyze)
    }

    /** Analyse (ou réanalyse) ce seul morceau, sans toucher au reste. */
    fun analyzeTrack(track: Track) {
        AnalysisService.analyzeTracks(getApplication(), listOf(track.uri))
    }

    /** Arrêt propre de l'analyse en cours (reprise possible plus tard). */
    fun stopScan() = LibraryScanner.requestStop()

    /** Efface les données d'analyse puis relance tout depuis le début. */
    fun rescanFromScratch() {
        if (folders.value.isEmpty()) return
        AnalysisService.start(getApplication(), fromScratch = true)
    }

    /** Lit un fichier audio ouvert depuis une autre appli (lecteur par défaut). */
    fun playExternal(uri: Uri) {
        viewModelScope.launch(Dispatchers.IO) {
            val app = getApplication<Application>()
            val playUri = uri
            // WMA ouvert depuis une autre appli : lu par le décodeur natif,
            // tags compris (MediaMetadataRetriever ne lit pas l'ASF)
            if (com.pulsemix.app.audio.WmaFiles.available &&
                com.pulsemix.app.audio.WmaFiles.isWma(app, uri)
            ) {
                val m = com.pulsemix.app.audio.WmaFiles.meta(app, uri)
                val t = Track(
                    uri = uri.toString(),
                    title = m?.title ?: (uri.lastPathSegment?.substringAfterLast('/') ?: "Titre"),
                    artist = m?.artist ?: "",
                    durationMs = m?.durationMs ?: 0L
                )
                withContext(Dispatchers.Main) { PlayerCore.playNormal(listOf(t), 0) }
                return@launch
            }
            val mmr = android.media.MediaMetadataRetriever()
            val track = try {
                mmr.setDataSource(app, playUri)
                Track(
                    uri = playUri.toString(),
                    title = mmr.extractMetadata(
                        android.media.MediaMetadataRetriever.METADATA_KEY_TITLE
                    )?.takeIf { it.isNotBlank() }
                        ?: (uri.lastPathSegment?.substringAfterLast('/') ?: "Titre"),
                    artist = mmr.extractMetadata(
                        android.media.MediaMetadataRetriever.METADATA_KEY_ARTIST
                    ) ?: "",
                    durationMs = mmr.extractMetadata(
                        android.media.MediaMetadataRetriever.METADATA_KEY_DURATION
                    )?.toLongOrNull() ?: 0L
                )
            } catch (_: Exception) {
                Track(
                    uri = playUri.toString(),
                    title = uri.lastPathSegment?.substringAfterLast('/') ?: "Titre",
                    artist = "",
                    durationMs = 0L
                )
            } finally {
                try {
                    mmr.release()
                } catch (_: Exception) {
                }
            }
            withContext(Dispatchers.Main) {
                PlayerCore.playNormal(listOf(track), 0)
            }
        }
    }

    /**
     * Lance [track] ; la file déroule [order] à partir de lui (la liste
     * telle qu'affichée : tri, sens et filtres de la bibliothèque), sinon
     * la bibliothèque dans son ordre brut.
     */
    fun playTrack(track: Track, order: List<Track>? = null) {
        val list = order ?: tracks.value
        val idx = list.indexOfFirst { it.uri == track.uri }
        // Absent de la bibliothèque (fichier externe, morceau supprimé,
        // liste filtrée) : le jouer seul. Retomber sur l'index 0 lançait
        // le premier morceau de la bibliothèque à la place du bon.
        if (idx < 0) PlayerCore.playNormal(listOf(track), 0)
        else PlayerCore.playNormal(list, idx)
    }

    fun playAll() {
        PlayerCore.playNormal(tracks.value, 0)
    }

    fun playDouce(softness: Float) {
        PlayerCore.playDouce(tracks.value, softness)
    }

    /**
     * Calcul lourd (enchaînements O(n²) sur toute la bibliothèque) : toujours
     * hors du thread UI, sinon l'interface gèle (ANR) quand l'analyse tourne.
     */
    suspend fun proposeMixes(
        dj: Boolean,
        targetMinutes: Int?,
        genre: String? = null
    ): List<MixEngine.MixPlan> =
        withContext(Dispatchers.Default) {
            MixEngine.proposeMixes(tracks.value, dj, targetMinutes, genre)
        }

    /** Lance un mix « comme ce morceau » (même style/énergie). */
    fun startSimilar(seed: Track, djMode: Boolean) {
        // Le morceau-graine est CELUI qui joue (hors DJ, position ExoPlayer
        // fiable) : le mix/set similaire reprend là où la lecture en était
        // au lieu de recommencer le morceau. Position lue ICI, sur le main
        // thread, avant de partir en calcul.
        val resumeMs = if (
            PlayerCore.mode.value != com.pulsemix.app.player.PlayerMode.DJ &&
            PlayerCore.currentTrack.value?.uri == seed.uri &&
            PlayerCore.isPlaying.value
        ) {
            try {
                PlayerCore.exo.currentPosition
            } catch (_: Exception) {
                0L
            }
        } else 0L
        viewModelScope.launch(Dispatchers.Default) {
            val plan = MixEngine.similarPlan(tracks.value, seed, dj = djMode)
            // Mémorisé AVEC le morceau-graine : en fin de mix,
            // l'enchaînement automatique en régénère un de la même veine.
            if (plan != null) {
                PlayerCore.setMixSpec(
                    PlayerCore.MixSpec(
                        plan.id, djMode, null, null, seedUri = seed.uri
                    )
                )
            }
            withContext(Dispatchers.Main) {
                when {
                    // Rien ne se passait en silence : dire pourquoi.
                    plan == null && seed.bpm <= 0f ->
                        PlayerCore.launchMessage.value =
                            "« ${seed.title} » n'est pas encore analysé : " +
                                "lance l'analyse dans Bibliothèque, puis réessaie."
                    plan == null ->
                        PlayerCore.launchMessage.value =
                            "Aucun autre morceau analysé : impossible de " +
                                "construire un mix similaire."
                    djMode -> PlayerCore.startDj(
                        plan, firstSeekMs = resumeMs.takeIf { it > 3_000L }
                    )
                    else -> PlayerCore.startMix(
                        plan, startPositionMs = if (resumeMs > 3_000L) resumeMs else 0L
                    )
                }
            }
        }
    }

    /** Pré-écoute du meilleur passage. */
    fun preview(track: Track) = PlayerCore.playPreview(track)

    /** Nombre de lectures du morceau (compteur persistant). */
    fun playCount(track: Track): Int =
        com.pulsemix.app.data.PlayHistory.count(track.uri)

    /**
     * Lance 50 morceaux jamais joués, mélangés (bouton « Écouter les
     * oubliés » des statistiques). Mélange AVANT la coupe : sinon ce
     * seraient toujours les 50 mêmes, dans l'ordre de la bibliothèque.
     */
    fun playForgotten() {
        val forgotten = tracks.value
            .filter { com.pulsemix.app.data.PlayHistory.count(it.uri) == 0 }
            .shuffled()
            .take(50)
        if (forgotten.isNotEmpty()) PlayerCore.playNormal(forgotten, 0)
    }

    /** Message d'état du dernier export de passage (chemin créé, ou erreur). */
    val segmentExportMessage = com.pulsemix.app.library.SegmentExporter.message

    /**
     * Exporte le meilleur passage du morceau en M4A dans le dossier
     * Extraits de l'appli (découpe ffmpeg, l'original n'est pas modifié).
     */
    fun exportBestSegment(track: Track) {
        viewModelScope.launch(Dispatchers.IO) {
            com.pulsemix.app.library.SegmentExporter.export(getApplication(), track)
        }
    }

    // ------------------------------------------------------------- mashup

    /** État du rendu de mashup (modale du menu d'un morceau). */
    val mashupState = com.pulsemix.app.library.MashupRenderer.state

    /** Partenaires compatibles pour un mashup avec [track] (tempo à ±8 %,
     *  tonalités voisines, matière suffisante), du meilleur au moins bon. */
    fun mashupCandidates(track: Track): List<com.pulsemix.app.mix.MashupEngine.Candidate> =
        com.pulsemix.app.mix.MashupEngine.candidates(track, tracks.value)

    /**
     * Rend le mashup [base] × [cand] (ffmpeg, en arrière-plan) et le range
     * dans le premier dossier scanné, puis relance le scan pour qu'il soit
     * analysé et jouable. Sans dossier : dossier Extraits de l'appli.
     */
    fun generateMashup(base: Track, cand: com.pulsemix.app.mix.MashupEngine.Candidate) {
        val folder = folders.value.firstOrNull()
        viewModelScope.launch(Dispatchers.IO) {
            val plan = com.pulsemix.app.mix.MashupEngine.plan(base, cand)
            val inLibrary = com.pulsemix.app.library.MashupRenderer.render(
                getApplication(), plan, folder
            )
            if (inLibrary) rescan()
        }
    }

    fun stopMashup() = com.pulsemix.app.library.MashupRenderer.requestStop()
    fun resetMashup() = com.pulsemix.app.library.MashupRenderer.reset()

    /** Résultat du dernier export de la liste des titres. */
    val exportMessage = kotlinx.coroutines.flow.MutableStateFlow<String?>(null)

    /**
     * Exporte la liste « Artiste - Titre » de toute la bibliothèque en
     * fichier texte vers la destination choisie par l'utilisateur
     * (sélecteur système « Enregistrer sous »).
     */
    fun exportTitleList(dest: android.net.Uri) {
        viewModelScope.launch(Dispatchers.IO) {
            exportMessage.value = try {
                val lines = tracks.value
                    .map { t ->
                        if (t.artist.isBlank()) t.title
                        else "${t.artist} - ${t.title}"
                    }
                    .sortedBy { it.lowercase() }
                val out = getApplication<android.app.Application>().contentResolver
                    .openOutputStream(dest, "wt")
                if (out == null) {
                    "Export impossible : destination inaccessible."
                } else {
                    out.use { it.write(lines.joinToString("\n").toByteArray()) }
                    "${lines.size} titres exportés."
                }
            } catch (e: Exception) {
                "Export impossible : ${e.message ?: e::class.java.simpleName}"
            }
        }
    }

    /**
     * Exporte le journal de diagnostic (transitions, service média, moteur
     * DJ) vers un fichier choisi par l'utilisateur : le dossier
     * Android/data de l'appli est inaccessible depuis la plupart des
     * gestionnaires de fichiers modernes — sans export, le journal
     * n'existait que pour ceux qui branchent un câble USB.
     */
    fun exportDiagLog(dest: android.net.Uri) {
        viewModelScope.launch(Dispatchers.IO) {
            exportMessage.value = try {
                val app = getApplication<android.app.Application>()
                val sources = listOf(
                    "service_log.txt", "dj_log.txt", "crash_log.txt", "exit_log.txt"
                ).flatMap { name ->
                    listOfNotNull(app.filesDir, app.getExternalFilesDir(null))
                        .map { java.io.File(it, name) }
                }.filter { it.exists() && it.length() > 0 }
                    // Interne et externe portent le même contenu : ne garder
                    // qu'un exemplaire par nom (le plus gros, au cas où)
                    .groupBy { it.name }
                    .map { (_, files) -> files.maxBy { it.length() } }
                if (sources.isEmpty()) {
                    "Journal vide : rien à exporter pour l'instant."
                } else {
                    val out = app.contentResolver.openOutputStream(dest, "wt")
                    if (out == null) {
                        "Export impossible : destination inaccessible."
                    } else {
                        out.bufferedWriter().use { w ->
                            for (f in sources) {
                                w.write("===== ${f.name} =====\n")
                                w.write(f.readText())
                                w.write("\n")
                            }
                        }
                        "Journal exporté (${sources.joinToString { it.name }})."
                    }
                }
            } catch (e: Exception) {
                "Export impossible : ${e.message ?: e::class.java.simpleName}"
            }
        }
    }

    fun toggleFavorite(track: Track) = updateTrack(track.uri) {
        it.copy(favorite = !it.favorite)
    }

    fun toggleExcluded(track: Track) = updateTrack(track.uri) {
        it.copy(excluded = !it.excluded)
    }

    /** Écarte (ou réautorise) ce morceau du mix Épique et de sa référence. */
    fun toggleNotEpic(track: Track) = updateTrack(track.uri) {
        it.copy(notEpic = !it.notEpic)
    }

    /** Corrige le BPM à la main (verrouillé contre la réanalyse). */
    fun setManualBpm(track: Track, bpm: Float) = updateTrack(track.uri) {
        it.copy(bpm = bpm, bpmLocked = true, analyzed = true)
    }

    fun unlockBpm(track: Track) = updateTrack(track.uri) { it.copy(bpmLocked = false) }

    /** Change le type de musique à la main (le fichier audio n'est pas modifié). */
    fun setManualGenre(track: Track, genre: String) {
        val g = MixEngine.normalizeGenre(genre)
        if (g.isBlank()) return
        updateTrack(track.uri) { it.copy(genre = g, genreLocked = true) }
    }

    fun unlockGenre(track: Track) = updateTrack(track.uri) {
        it.copy(genreLocked = false, genre = "")
    }

    private fun updateTrack(uri: String, transform: (Track) -> Track) {
        store.update(uri, transform)
        viewModelScope.launch(Dispatchers.IO) { store.save() }
    }

    fun setNormalizeVolume(enabled: Boolean) = PlayerCore.setNormalizeVolume(enabled)
    fun setEq(bass: Float, mid: Float, treble: Float) = PlayerCore.setEq(bass, mid, treble)
    fun setSleepTimer(minutes: Int?) = PlayerCore.setSleepTimer(minutes)
    fun removeFromQueue(index: Int) = PlayerCore.removeFromQueue(index)
    fun removeFromQueue(indices: Collection<Int>) = PlayerCore.removeFromQueue(indices)
    fun clearQueue() = PlayerCore.clearQueue()

    // ------------------------------------------------- sélection multiple

    /** Favori pour tous (si l'un n'est pas favori), sinon retire le favori. */
    fun setFavorite(list: List<Track>, on: Boolean) {
        for (t in list) store.update(t.uri) { it.copy(favorite = on) }
        viewModelScope.launch(Dispatchers.IO) { store.save() }
    }

    fun setExcluded(list: List<Track>, on: Boolean) {
        for (t in list) store.update(t.uri) { it.copy(excluded = on) }
        viewModelScope.launch(Dispatchers.IO) { store.save() }
    }

    /** Programme les morceaux juste après celui en cours, dans l'ordre. */
    fun playNext(list: List<Track>) = PlayerCore.playNext(list)

    /** Ajoute des morceaux à la fin d'une playlist (créée au besoin),
     *  sans doublon. */
    fun addToPlaylist(name: String, list: List<Track>) {
        val existing = com.pulsemix.app.data.PlaylistStore.playlists.value
            .firstOrNull { it.name == name }?.uris.orEmpty()
        val seen = existing.toHashSet()
        val added = list.map { it.uri }.filter { seen.add(it) }
        // Playlist existante : complétée SUR PLACE (save la renvoyait en bas
        // de la liste)
        if (com.pulsemix.app.data.PlaylistStore.playlists.value.any { it.name == name }) {
            com.pulsemix.app.data.PlaylistStore.replace(name, existing + added)
        } else {
            com.pulsemix.app.data.PlaylistStore.save(name, existing + added)
        }
    }

    /** Supprime définitivement plusieurs morceaux (disque + bibliothèque). */
    fun deleteTracks(list: List<Track>) {
        for (t in list) PlayerCore.onTrackDeleted(t.uri)
        viewModelScope.launch(Dispatchers.IO) {
            for (t in list) {
                try {
                    android.provider.DocumentsContract.deleteDocument(
                        getApplication<Application>().contentResolver,
                        Uri.parse(t.uri)
                    )
                } catch (_: Exception) {
                }
                store.remove(t.uri)
            }
            store.save()
        }
    }

    /** Lit plusieurs playlists à la suite, comme une seule file. */
    fun playPlaylists(list: List<com.pulsemix.app.data.Playlist>) {
        if (list.size == 1) return playPlaylist(list[0])
        playPlaylist(
            com.pulsemix.app.data.Playlist(
                list.joinToString(" + ") { it.name }, list.flatMap { it.uris }
            )
        )
    }

    /** Fusionne plusieurs playlists en une nouvelle (sans doublon). */
    fun mergePlaylists(name: String, list: List<com.pulsemix.app.data.Playlist>) =
        com.pulsemix.app.data.PlaylistStore.save(name, list.flatMap { it.uris }.distinct())

    /** Nouveau contenu d'une playlist (retraits, réordonnancement). */
    fun setPlaylistUris(name: String, uris: List<String>) =
        com.pulsemix.app.data.PlaylistStore.replace(name, uris)

    /** Renomme une playlist ; les réveils (et l'agenda) qui la jouaient
     *  suivent le nouveau nom — sinon ils retombaient en aléatoire. */
    fun renamePlaylist(old: String, new: String): Boolean {
        val ok = com.pulsemix.app.data.PlaylistStore.rename(old, new)
        if (ok) alarmClock.renamePlaylistSource(getApplication(), old, new)
        return ok
    }

    fun deletePlaylists(names: Collection<String>) =
        com.pulsemix.app.data.PlaylistStore.deleteAll(names)

    /** Export M3U de plusieurs playlists, avec un seul bilan. */
    fun exportPlaylists(list: List<com.pulsemix.app.data.Playlist>) =
        com.pulsemix.app.data.PlaylistStore.exportM3uAll(
            getApplication(), list, tracks.value.associate { it.uri to it.title }
        )
    fun playQueueItem(index: Int) = PlayerCore.playQueueItem(index)
    fun moveQueueItem(from: Int, to: Int) = PlayerCore.moveQueueItem(from, to)
    /** Ordre de lecture en aléatoire (rangs de la file), vide sinon. */
    val playOrder = PlayerCore.playOrder
    /** Déplace une ligne de la file affichée (ordre de lecture). */
    fun moveQueueRow(from: Int, to: Int) = PlayerCore.moveQueueRow(from, to)

    // ------------------------------------------------------------ v1.3
    val djRecording = PlayerCore.djRecording
    val playlists = com.pulsemix.app.data.PlaylistStore.playlists

    fun toggleDjRecording() = PlayerCore.toggleDjRecording()
    fun markBadTransition() = PlayerCore.markBadTransition()
    val bassLevel = PlayerCore.bassLevel
    val speedLevel = PlayerCore.speedLevel
    fun toggleBassBoost() = PlayerCore.toggleBassBoost()
    fun toggleSpeedBoost() = PlayerCore.toggleSpeedBoost()
    fun setBassLevel(level: Int) = PlayerCore.setBassLevel(level)
    fun setSpeedLevel(level: Int) = PlayerCore.setSpeedLevel(level)

    // Panneau « Effets »
    val trebleLevel = PlayerCore.trebleLevel
    val filterLevel = PlayerCore.filterLevel
    val echoLevel = PlayerCore.echoLevel
    val panLevel = PlayerCore.panLevel
    val gateLevel = PlayerCore.gateLevel
    val liveLoop = PlayerCore.liveLoop
    val liveLoopBeats = PlayerCore.liveLoopBeats
    fun toggleLiveLoopSize() = PlayerCore.toggleLiveLoopSize()
    fun setTrebleLevel(level: Int) = PlayerCore.setTrebleLevel(level)
    fun setFilterLevel(level: Int) = PlayerCore.setFilterLevel(level)
    fun setEchoLevel(level: Int) = PlayerCore.setEchoLevel(level)
    fun setPanLevel(level: Int) = PlayerCore.setPanLevel(level)
    fun setGateLevel(level: Int) = PlayerCore.setGateLevel(level)
    fun setLiveLoop(active: Boolean) = PlayerCore.setLiveLoop(active)
    fun resetEffects() = PlayerCore.resetEffects()

    // Panneau « Performance » (contrôles DJ manuels)
    val djTransition = PlayerCore.djTransition
    val manualFadeOn = PlayerCore.manualFadeOn
    val bassKillA = PlayerCore.bassKillA
    val bassKillB = PlayerCore.bassKillB
    val exitLoopBeats = PlayerCore.exitLoopBeats
    fun setManualFade(pos: Float?) = PlayerCore.setManualFade(pos)
    fun setBassKill(deckA: Boolean, on: Boolean) = PlayerCore.setBassKill(deckA, on)
    fun setExitLoop(beats: Int) = PlayerCore.setExitLoop(beats)
    fun nudgeTempo(delta: Float) = PlayerCore.nudgeTempo(delta)
    fun mixNow() = PlayerCore.mixNow()
    fun rehearseTransitions(plan: MixEngine.MixPlan) =
        PlayerCore.rehearseTransitions(plan)

    fun genres(): List<Pair<String, Int>> = MixEngine.genresOf(tracks.value)

    fun savePlaylistFromQueue(name: String) =
        com.pulsemix.app.data.PlaylistStore.save(name, queue.value.map { it.uri })

    /** Lit une liste arbitraire (résultat de recherche) comme file de lecture. */
    fun playTracks(list: List<Track>, startIndex: Int = 0) {
        if (list.isNotEmpty()) PlayerCore.playNormal(list, startIndex.coerceIn(0, list.size - 1))
    }

    /** Sauvegarde une liste arbitraire comme playlist (interface, sans fichier). */
    fun saveTracksAsPlaylist(name: String, list: List<Track>) =
        com.pulsemix.app.data.PlaylistStore.save(name, list.map { it.uri })

    // -------------------------------------------------- tags en ligne
    val tagPending = com.pulsemix.app.library.TagFixer.pending
    val tagProgress = com.pulsemix.app.library.TagFixer.progress
    val tagError = com.pulsemix.app.library.TagFixer.lastError
    val tagApplied = com.pulsemix.app.library.TagFixer.applied

    fun clearTagApplied() = com.pulsemix.app.library.TagFixer.clearApplied()

    // Option : reporter les corrections dans les fichiers audio eux-mêmes
    val writeTagsToFiles = com.pulsemix.app.library.TagFixer.writeToFiles

    fun setWriteTagsToFiles(enabled: Boolean) =
        com.pulsemix.app.library.TagFixer.setWriteToFiles(enabled)

    /** Résultat de la dernière écriture en masse (message à afficher). */
    val tagWriteMessage = com.pulsemix.app.library.TagFixer.writeMessage

    /** Avancement du report bibliothèque → fichiers : (faits, total). */
    val tagWriteProgress = com.pulsemix.app.library.TagFixer.writeProgress

    /**
     * Reporte les tags de la bibliothèque dans tous les fichiers qui en
     * diffèrent. Service en avant-plan : continue appli fermée.
     */
    fun writeAllTagsToFiles() =
        com.pulsemix.app.library.TagFixService.start(
            getApplication(), writeAll = true
        )

    /** Nombre de morceaux déjà examinés par la recherche de tags. */
    val tagChecked = com.pulsemix.app.library.TagFixer.checkedCount

    /**
     * Cherche les tags corrects de toute la bibliothèque. Service en
     * avant-plan : le passage continue appli quittée ou écran éteint —
     * dans le ViewModel, quitter l'appli l'arrêtait net, gênant pour un
     * travail limité à ~1 morceau/s par politesse envers les services.
     */
    fun fetchTagsAll() =
        com.pulsemix.app.library.TagFixService.start(getApplication())

    /** Vrai pendant une remise à zéro de la base de tags. */
    val tagResetting = com.pulsemix.app.library.TagFixer.resetting

    /** Message affiché à la fin d'une remise à zéro. */
    val tagResetMessage = kotlinx.coroutines.flow.MutableStateFlow<String?>(null)

    fun clearTagResetMessage() {
        tagResetMessage.value = null
    }

    /**
     * Efface toutes les corrections de tags, automatiques comme manuelles :
     * chaque morceau retrouve le titre et l'artiste de son fichier.
     */
    fun resetAllTags() {
        viewModelScope.launch {
            val n = com.pulsemix.app.library.TagFixer.resetAll(store)
            tagResetMessage.value = when {
                // -1 : refus (analyse ou autre passe en cours) — surtout ne
                // pas annoncer un faux « rien à faire »
                n < 0 -> "Impossible pour l'instant : une analyse ou une " +
                    "autre passe est en cours — réessaie après."
                n > 0 -> "$n morceaux remis aux tags de leurs fichiers."
                else -> "Aucun tag à remettre : la bibliothèque suit déjà les fichiers."
            }
        }
    }

    /** Reprend la vérification depuis zéro, y compris les morceaux déjà vus. */
    fun recheckAllTags() =
        com.pulsemix.app.library.TagFixService.start(getApplication(), force = true)

    // ------------------------------------------------------------ jaquettes
    val coverProgress = com.pulsemix.app.library.TagFixer.coverProgress
    val coverMessage = com.pulsemix.app.library.TagFixer.coverMessage

    /** Récupère les jaquettes manquantes de toute la bibliothèque (fond). */
    fun fetchAllCovers() =
        com.pulsemix.app.library.TagFixService.start(getApplication(), covers = true)

    fun clearCoverMessage() {
        coverMessage.value = null
    }

    /** Message du bouton « chercher la jaquette » du dialogue manuel. */
    val manualCoverMessage = kotlinx.coroutines.flow.MutableStateFlow<String?>(null)
    val manualCoverBusy = kotlinx.coroutines.flow.MutableStateFlow(false)

    /**
     * Jaquettes possibles trouvées, RATTACHÉES au morceau qui les a
     * demandées (uri → choix) : une recherche lancée pour un morceau puis
     * aboutissant après fermeture du dialogue ne doit jamais proposer —
     * ni appliquer — ses pochettes à un autre morceau.
     */
    val manualCoverChoices = kotlinx.coroutines.flow.MutableStateFlow<
        Pair<String, List<com.pulsemix.app.library.TagFixer.CoverChoice>>?>(null)

    /**
     * Cherche la jaquette du morceau (titre/artiste saisis). Un seul album
     * trouvé : appliqué directement. Plusieurs : l'écran de choix s'ouvre.
     */
    fun manualCoverSearch(track: Track, title: String, artist: String) {
        if (title.isBlank() || manualCoverBusy.value) return
        viewModelScope.launch(Dispatchers.IO) {
            manualCoverBusy.value = true
            manualCoverMessage.value = null
            manualCoverChoices.value = null
            val (choices, message) =
                com.pulsemix.app.library.TagFixer.searchCoverChoices(
                    track, title, artist
                )
            when {
                choices.isEmpty() -> manualCoverMessage.value = message
                choices.size == 1 -> applyCoverNow(track.uri, choices[0])
                else -> manualCoverChoices.value = track.uri to choices
            }
            manualCoverBusy.value = false
        }
    }

    /** L'utilisateur a touché une pochette dans l'écran de choix. */
    fun applyCoverChoice(
        uri: String,
        c: com.pulsemix.app.library.TagFixer.CoverChoice
    ) {
        manualCoverChoices.value = null
        viewModelScope.launch(Dispatchers.IO) {
            manualCoverBusy.value = true
            applyCoverNow(uri, c)
            manualCoverBusy.value = false
        }
    }

    private suspend fun applyCoverNow(
        uri: String,
        c: com.pulsemix.app.library.TagFixer.CoverChoice
    ) {
        manualCoverMessage.value =
            if (com.pulsemix.app.library.TagFixer.applyCover(
                    uri, c.releaseGroupId
                )
            ) "Jaquette récupérée."
            else "Impossible de récupérer cette jaquette."
    }

    fun dismissCoverChoices() {
        manualCoverChoices.value = null
    }

    fun resetManualCoverSearch() {
        manualCoverMessage.value = null
        manualCoverChoices.value = null
    }

    /** Programme le morceau juste après celui en cours (normal et mix). */
    fun playNext(track: Track) = PlayerCore.playNext(track)

    fun stopTagFetch() = com.pulsemix.app.library.TagFixer.requestStop()

    fun acceptTag(s: com.pulsemix.app.library.TagFixer.Suggestion) {
        com.pulsemix.app.library.TagFixer.accept(store, s)
        viewModelScope.launch(Dispatchers.IO) { store.save() }
    }

    fun rejectTag(s: com.pulsemix.app.library.TagFixer.Suggestion) =
        com.pulsemix.app.library.TagFixer.reject(s)

    // ------------------------------------------- recherche manuelle de tags
    val manualTagResults =
        kotlinx.coroutines.flow.MutableStateFlow<
            List<com.pulsemix.app.library.TagFixer.Candidate>>(emptyList())
    val manualTagSearching = kotlinx.coroutines.flow.MutableStateFlow(false)
    val manualTagError = kotlinx.coroutines.flow.MutableStateFlow<String?>(null)

    /** Pré-remplissage (titre nettoyé, artiste déduit) du formulaire. */
    fun manualTagPrefill(track: Track): Pair<String, String> =
        com.pulsemix.app.library.TagFixer.prefill(track)

    /** Recherche en cours (une à la fois) et sa génération : un dialogue
     *  fermé puis rouvert sur un AUTRE morceau ne doit ni recevoir les
     *  résultats de l'ancienne recherche (ils s'appliquaient au mauvais
     *  morceau), ni rester bloqué sur « recherche en cours ». */
    private var manualTagJob: kotlinx.coroutines.Job? = null
    @Volatile private var manualTagGen = 0

    private fun runManualTag(
        block: suspend () -> List<com.pulsemix.app.library.TagFixer.Candidate>,
        emptyMessage: () -> String
    ) {
        if (manualTagSearching.value) return
        val g = ++manualTagGen
        manualTagSearching.value = true
        manualTagError.value = null
        manualTagResults.value = emptyList()
        manualTagJob = viewModelScope.launch(Dispatchers.IO) {
            try {
                val res = block()
                if (g != manualTagGen) return@launch
                manualTagResults.value = res
                if (res.isEmpty()) manualTagError.value = emptyMessage()
            } finally {
                if (g == manualTagGen) manualTagSearching.value = false
            }
        }
    }

    /** Recherche MusicBrainz avec les infos saisies par l'utilisateur. */
    fun manualTagSearch(title: String, artist: String) {
        if (title.isBlank()) return
        runManualTag({
            com.pulsemix.app.library.TagFixer.searchCandidates(title, artist)
        }) {
            com.pulsemix.app.library.TagFixer.lastError.value
                ?: "Aucun résultat. Essaie d'autres mots (sans remix, " +
                "feat., etc.)."
        }
    }

    fun resetManualTagSearch() {
        manualTagGen++
        manualTagJob?.cancel()
        manualTagJob = null
        manualTagSearching.value = false
        manualTagResults.value = emptyList()
        manualTagError.value = null
    }

    /** Identification par empreinte sonore (AcoustID) du morceau. */
    fun manualTagIdentify(track: Track) {
        runManualTag({
            com.pulsemix.app.library.TagFixer.searchCandidatesBySound(track)
        }) {
            // Dire précisément ce qui a manqué : empreinte inconnue,
            // clé refusée, quota, ou reconnue sans titre rattaché.
            com.pulsemix.app.library.TagFixer.lastError.value
                ?: com.pulsemix.app.library.AcoustId.lastFailureExplanation()
                ?: "Aucune correspondance sonore : ce morceau n'est " +
                "sans doute pas dans la base AcoustID."
        }
    }

    /** Applique le candidat choisi par l'utilisateur. */
    fun applyManualTag(track: Track, c: com.pulsemix.app.library.TagFixer.Candidate) {
        com.pulsemix.app.library.TagFixer.applyManual(store, track, c)
        viewModelScope.launch(Dispatchers.IO) { store.save() }
    }

    fun saveTagsDirect(track: Track, title: String, artist: String) {
        com.pulsemix.app.library.TagFixer.saveDirect(store, track, title, artist)
        viewModelScope.launch(Dispatchers.IO) { store.save() }
    }

    fun revertTag(s: com.pulsemix.app.library.TagFixer.Suggestion) {
        com.pulsemix.app.library.TagFixer.revert(store, s)
        viewModelScope.launch(Dispatchers.IO) { store.save() }
    }

    // -------------------------------------------------- import depuis URL
    val importState = com.pulsemix.app.library.UrlImporter.state

    /** Importe l'audio d'une URL dans le premier dossier scanné, puis analyse. */
    fun importFromUrl(url: String) {
        val folder = folders.value.firstOrNull() ?: return
        viewModelScope.launch {
            com.pulsemix.app.library.UrlImporter.import(getApplication(), url, folder)
            // Nouveau(x) fichier(s) dans le dossier : relancer le scan
            rescan()
        }
    }

    fun stopImport() = com.pulsemix.app.library.UrlImporter.requestStop()
    fun resetImport() = com.pulsemix.app.library.UrlImporter.reset()

    /** Met à jour le binaire yt-dlp embarqué (extracteurs YouTube & co). */
    fun updateImportEngine() {
        viewModelScope.launch {
            com.pulsemix.app.library.UrlImporter.updateEngine(getApplication())
        }
    }

    // ------------------------------------------------- recherche YouTube
    val ytResults =
        kotlinx.coroutines.flow.MutableStateFlow<
            List<com.pulsemix.app.library.StreamImporter.SearchResult>>(emptyList())
    val ytSearching = kotlinx.coroutines.flow.MutableStateFlow(false)
    val ytSearchError = kotlinx.coroutines.flow.MutableStateFlow<String?>(null)

    /** Recherche sur YouTube (via yt-dlp, sans clé API). */
    fun searchYoutube(query: String) {
        if (query.isBlank() || ytSearching.value) return
        viewModelScope.launch(Dispatchers.IO) {
            ytSearching.value = true
            ytSearchError.value = null
            try {
                ytResults.value =
                    com.pulsemix.app.library.StreamImporter.search(
                        getApplication(), query
                    )
                if (ytResults.value.isEmpty()) {
                    ytSearchError.value = "Aucun résultat."
                }
            } catch (e: Exception) {
                ytResults.value = emptyList()
                ytSearchError.value = "Recherche impossible : " +
                    (e.message ?: e::class.java.simpleName).take(160)
            } finally {
                ytSearching.value = false
            }
        }
    }

    fun cancelYoutubeSearch() =
        com.pulsemix.app.library.StreamImporter.cancelSearch()
    fun hasFolder(): Boolean = folders.value.isNotEmpty()

    // --------------------------------------- reconnaissance « à la Shazam »
    val songRecState = com.pulsemix.app.library.SongRecognizer.state

    /** Écoute le micro et identifie le morceau qui joue (permission acquise). */
    fun startSongRecognition() {
        viewModelScope.launch {
            com.pulsemix.app.library.SongRecognizer.listenAndRecognize()
        }
    }

    fun stopSongRecognition() = com.pulsemix.app.library.SongRecognizer.stop()
    fun resetSongRecognition() = com.pulsemix.app.library.SongRecognizer.reset()

    fun playPlaylist(p: com.pulsemix.app.data.Playlist) {
        val byUri = tracks.value.associateBy { it.uri }
        val list = p.uris.mapNotNull { byUri[it] }
        if (list.isNotEmpty()) PlayerCore.playNormal(list, 0)
        // Fichiers supprimés ou dossier re-choisi (les URI SAF changent) :
        // sans message, le tap fermait l'écran sans jouer quoi que ce soit.
        else PlayerCore.launchMessage.value =
            "« ${p.name} » : aucun de ses morceaux n'est encore dans la " +
                "bibliothèque (fichiers déplacés ou supprimés ?)."
    }

    fun deletePlaylist(name: String) = com.pulsemix.app.data.PlaylistStore.delete(name)

    fun exportPlaylist(p: com.pulsemix.app.data.Playlist) =
        com.pulsemix.app.data.PlaylistStore.exportM3u(
            getApplication(), p, tracks.value.associate { it.uri to it.title }
        )

    /** Résultat réel du dernier export M3U (chemin créé, ou erreur). */
    val playlistExportMessage = com.pulsemix.app.data.PlaylistStore.exportMessage

    /** Définit le meilleur passage à la main (verrouillé contre la réanalyse). */
    fun setManualSegment(track: Track, startMs: Long, durMs: Long) =
        updateTrack(track.uri) {
            it.copy(
                bestStartMs = startMs,
                segmentMs = durMs,
                firstBeatMs = startMs,
                segmentLocked = true
            )
        }

    fun unlockSegment(track: Track) = updateTrack(track.uri) {
        it.copy(segmentLocked = false)
    }

    /** Refuse (ou ré-autorise) un rôle de passage pour ce morceau en mode
     *  DJ : un rôle refusé n'est plus choisi, le passage fort reste. */
    fun setPassageRefused(
        track: Track,
        role: com.pulsemix.app.mix.Passages.Role,
        refused: Boolean
    ) = updateTrack(track.uri) {
        val set = com.pulsemix.app.mix.Passages.refused(it).toMutableSet()
        if (refused) set.add(role) else set.remove(role)
        it.copy(passageRefused = com.pulsemix.app.mix.Passages.encodeRefused(set))
    }

    /** Pré-écoute d'un passage arbitraire (réglage du segment manuel). */
    fun previewSegment(track: Track, startMs: Long, durMs: Long) =
        PlayerCore.playPreview(track.copy(bestStartMs = startMs, segmentMs = durMs))

    /** Décompte avant l'enchaînement automatique en fin de mix (3, 2, 1). */
    val autoNextIn = PlayerCore.autoNextIn

    fun cancelAutoNext() = PlayerCore.cancelAutoNext()

    /**
     * @param targetMinutes et [genre] : les critères qui ont produit ce
     * plan. Mémorisés pour pouvoir en régénérer un semblable quand celui-ci
     * arrive au bout.
     */
    fun startMix(
        plan: MixEngine.MixPlan,
        djMode: Boolean,
        targetMinutes: Int? = null,
        genre: String? = null
    ) {
        if (djMode) PlayerCore.startDj(plan) else PlayerCore.startMix(plan)
        PlayerCore.setMixSpec(
            PlayerCore.MixSpec(plan.id, djMode, targetMinutes, genre)
        )
    }

    fun setSkipIntros(enabled: Boolean) = PlayerCore.setSkipIntros(enabled)

    /** Fondu croisé entre morceaux (hors DJ). */
    val crossfade = PlayerCore.crossfade

    fun setCrossfade(enabled: Boolean) = PlayerCore.setCrossfade(enabled)

    /** Durée du fondu croisé, en secondes. */
    val crossfadeSeconds = PlayerCore.crossfadeSeconds

    fun setCrossfadeSeconds(seconds: Int) = PlayerCore.setCrossfadeSeconds(seconds)

    /** Transitions pro du mode DJ (loop roll, reverb wash, brake, spinback, normale ×2). */
    val proTransitions = PlayerCore.proTransitions

    fun setProTransitions(on: Boolean) = PlayerCore.setProTransitions(on)

    /** Supprime définitivement un morceau du disque et de la bibliothèque. */
    fun deleteTrack(track: Track) {
        PlayerCore.onTrackDeleted(track.uri)
        viewModelScope.launch(Dispatchers.IO) {
            try {
                android.provider.DocumentsContract.deleteDocument(
                    getApplication<Application>().contentResolver,
                    Uri.parse(track.uri)
                )
            } catch (_: Exception) {
                // permission en écriture absente (ancien choix de dossier) ou
                // fichier déjà disparu : on retire quand même de la
                // bibliothèque ; re-choisir le dossier accordera l'écriture.
            }
            store.remove(track.uri)
            store.save()
        }
    }

    fun togglePlayPause() = PlayerCore.togglePlayPause()
    fun next() = PlayerCore.next()
    fun previous() = PlayerCore.previous()
    fun setShuffle(enabled: Boolean) = PlayerCore.setShuffle(enabled)
    val repeatMode = PlayerCore.repeatMode
    fun cycleRepeat() = PlayerCore.cycleRepeat()

    /** Déplacement validé (doigt relâché) : rejoint le point en fondu. */
    fun seekToSmooth(fraction: Float) = PlayerCore.seekToFractionSmooth(fraction)

    /** Nombre de morceaux « doux » pour un seuil de douceur donné (aperçu du dialogue). */
    fun softCount(softness: Float): Int =
        MixEngine.softSelection(tracks.value, softness).size

    // ------------------------------------------------------ mémoire de set

    /** Message « set sauvegardé » (playlist + tracklist) après un set DJ. */
    val lastSetSavedMessage = PlayerCore.lastSetSavedMessage

    fun clearLastSetSavedMessage() {
        PlayerCore.lastSetSavedMessage.value = null
    }

    // --------------------------------------------- playlists intelligentes

    val smartPlaylists = com.pulsemix.app.data.SmartPlaylists.playlists

    fun addSmartPlaylist(name: String, rule: com.pulsemix.app.data.Rule) =
        com.pulsemix.app.data.SmartPlaylists.add(name, rule)

    fun removeSmartPlaylist(name: String) =
        com.pulsemix.app.data.SmartPlaylists.remove(name)

    /**
     * Évalue la règle sur la bibliothèque du moment et lance la sélection.
     * Hors du thread UI : la bibliothèque peut être grande.
     */
    fun playSmartPlaylist(name: String) {
        val sp = smartPlaylists.value.firstOrNull { it.name == name } ?: return
        viewModelScope.launch(Dispatchers.Default) {
            val list = com.pulsemix.app.data.SmartPlaylists.evaluate(
                sp.rule, tracks.value, System.currentTimeMillis()
            ) { uri -> com.pulsemix.app.data.PlayHistory.lastPlayed(uri) }
            withContext(Dispatchers.Main) {
                if (list.isEmpty()) {
                    PlayerCore.launchMessage.value =
                        "« $name » : aucun morceau ne remplit la règle."
                } else {
                    PlayerCore.playNormal(list, 0)
                }
            }
        }
    }

    // ------------------------------------------------------ « et ensuite ? »

    /**
     * Les 5 morceaux qui enchaîneraient le mieux après [current] : score
     * harmonique + tempo + énergie, moins la sur-écoute (PlayHistory), et
     * jamais une paire marquée ratée (TransitionFeedback).
     */
    suspend fun suggestionsFor(current: Track): List<Track> =
        withContext(Dispatchers.Default) {
            MixEngine.suggestNext(
                current, tracks.value,
                penalize = { uri ->
                    // Sur-écoute + lecture récente : les suggestions
                    // doivent faire découvrir, pas resservir les tops
                    (com.pulsemix.app.data.PlayHistory.overplayPenalty(uri) +
                        0.5f * com.pulsemix.app.data.PlayHistory.penalty(uri))
                        .coerceAtMost(1.5f)
                },
                isBadPair = { from, to ->
                    com.pulsemix.app.data.TransitionFeedback.isBad(from, to)
                }
            )
        }

    // ------------------------------------------------------------- paroles

    /** État des paroles du morceau demandé (Idle/Loading/Loaded/None). */
    val lyricsState = com.pulsemix.app.library.Lyrics.state

    /** Charge les paroles (.lrc local, cache, puis lrclib.net). */
    fun loadLyrics(track: Track) {
        viewModelScope.launch(Dispatchers.IO) {
            com.pulsemix.app.library.Lyrics.load(getApplication(), track)
        }
    }

    fun clearLyrics() = com.pulsemix.app.library.Lyrics.clear()
}
