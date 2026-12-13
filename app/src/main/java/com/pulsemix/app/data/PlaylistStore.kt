package com.pulsemix.app.data

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** [folder] : dossier de rangement (null = liste principale). */
data class Playlist(val name: String, val uris: List<String>, val folder: String? = null)

/** Playlists nommées, persistées dans playlists.json. */
object PlaylistStore {

    /** Dossier des sets DJ enregistrés automatiquement (« Set du … ») :
     *  rangés à part, ils n'inondent plus la liste principale. */
    const val SETS_FOLDER = "Sets enregistrés"

    private val AUTO_SET_NAME =
        Regex("""Set du \d{2}/\d{2}/\d{4} \d{2}:\d{2}(:\d{2})?""")

    /** Vrai pour un nom donné automatiquement à un set enregistré. */
    fun isAutoSetName(name: String): Boolean = AUTO_SET_NAME.matches(name)

    /** Range dans le dossier des sets les playlists au nom automatique
     *  restées dans la liste principale (enregistrées avant le dossier). */
    internal fun tidyAutoSets(list: List<Playlist>): List<Playlist> = list.map {
        if (it.folder == null && isAutoSetName(it.name)) it.copy(folder = SETS_FOLDER)
        else it
    }

    private val _playlists = MutableStateFlow<List<Playlist>>(emptyList())
    val playlists: StateFlow<List<Playlist>> = _playlists

    /** Vrai une fois playlists.json lu (le réveil attend ce signal dans
     *  un processus tout neuf). */
    val loaded = MutableStateFlow(false)

    private var file: File? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Une seule écriture à la fois, et toujours de l'état LE PLUS RÉCENT :
     *  des écritures parallèles (suppression multiple, glisser pour
     *  réordonner) pouvaient finir dans le désordre — une vieille version
     *  gagnait, les playlists supprimées revenaient au redémarrage. */
    private val writeLock = Mutex()

    private fun parse(text: String): List<Playlist> {
        val arr = JSONArray(text)
        val list = ArrayList<Playlist>()
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            val uris = ArrayList<String>()
            val ua = o.optJSONArray("uris") ?: JSONArray()
            for (j in 0 until ua.length()) uris.add(ua.getString(j))
            val folder = o.optString("folder").takeIf { it.isNotEmpty() }
            list.add(Playlist(o.getString("name"), uris, folder))
        }
        return list
    }

    fun init(context: Context) {
        val f = File(context.filesDir, "playlists.json")
        file = f
        scope.launch {
            try {
                // Fichier coupé en deux (processus tué en pleine écriture) :
                // la version précédente (.bak) prend le relais au lieu de
                // tout perdre.
                val text = SafeFile.readWithFallback(f, File(f.path + ".bak")) {
                    try {
                        parse(it)
                        true
                    } catch (_: Exception) {
                        false
                    }
                }
                if (text != null) {
                    val disk = parse(text)
                    // Créées avant la fin du chargement : gardées, pas écrasées
                    val early = _playlists.value
                    val merged = disk.filter { d -> early.none { it.name == d.name } } + early
                    // Nettoyage au démarrage : les anciens « Set du … »
                    // quittent la liste principale pour leur dossier.
                    val tidy = tidyAutoSets(merged)
                    _playlists.value = tidy
                    if (tidy != merged) persist()
                }
            } catch (_: Exception) {
            } finally {
                loaded.value = true
            }
        }
    }

    fun save(name: String, uris: List<String>, folder: String? = null) {
        if (name.isBlank() || uris.isEmpty()) return
        _playlists.value = _playlists.value.filter { it.name != name } +
            Playlist(name, uris, folder)
        persist()
    }

    /** Remplace le contenu d'une playlist SANS la déplacer dans la liste
     *  (édition depuis son écran). Vide : elle est conservée, vide. */
    fun replace(name: String, uris: List<String>) {
        val list = _playlists.value
        if (list.none { it.name == name }) return
        _playlists.value = list.map { if (it.name == name) it.copy(uris = uris) else it }
        persist()
    }

    /** Renomme une playlist (à sa place). Faux si le nom est pris. Un set
     *  enregistré qui reçoit un vrai nom sort de son dossier : le nommer,
     *  c'est vouloir le garder parmi ses playlists. */
    fun rename(old: String, new: String): Boolean {
        val list = _playlists.value
        if (new.isBlank() || list.any { it.name == new }) return false
        _playlists.value = list.map {
            if (it.name != old) it
            else it.copy(
                name = new,
                folder = if (it.folder == SETS_FOLDER && !isAutoSetName(new)) null
                else it.folder
            )
        }
        persist()
        return true
    }

    fun delete(name: String) {
        _playlists.value = _playlists.value.filter { it.name != name }
        persist()
    }

    private fun persist() {
        scope.launch {
            // Jamais avant le chargement : on écraserait le fichier avec la
            // seule playlist créée entre-temps.
            loaded.first { it }
            writeLock.withLock {
                try {
                    val f = file ?: return@withLock
                    val arr = JSONArray()
                    for (p in _playlists.value) {
                        val o = JSONObject()
                        o.put("name", p.name)
                        o.put("uris", JSONArray(p.uris))
                        if (p.folder != null) o.put("folder", p.folder)
                        arr.put(o)
                    }
                    // Écriture atomique : jamais de fichier à moitié écrit
                    SafeFile.writeAtomic(
                        f, File(f.path + ".tmp"), File(f.path + ".bak"),
                        arr.toString().toByteArray()
                    )
                } catch (_: Exception) {
                }
            }
        }
    }

    /** Supprime plusieurs playlists en UNE écriture. */
    fun deleteAll(names: Collection<String>) {
        val set = names.toSet()
        _playlists.value = _playlists.value.filter { it.name !in set }
        persist()
    }

    /** Nom de fichier d'export : lettres (accents compris), chiffres,
     *  espaces ; un nom retouché reçoit une empreinte, pour que « Chill ☀ »
     *  et « Chill ❄ » ne s'écrasent pas. */
    private fun exportName(name: String): String {
        val safe = name.replace(Regex("[^\\p{L}\\p{N} _-]"), "_").trim().ifBlank { "playlist" }
        return if (safe == name) safe
        else safe + "-" + Integer.toHexString(name.hashCode()).takeLast(6)
    }

    private fun writeM3u(dir: File, playlist: Playlist, titles: Map<String, String>): File {
        val out = File(dir, exportName(playlist.name) + ".m3u8")
        out.writeText(buildString {
            append("#EXTM3U\n")
            for (uri in playlist.uris) {
                append("#EXTINF:-1,").append(titles[uri] ?: uri).append('\n')
                append(uri).append('\n')
            }
        })
        return out
    }

    /** Export de plusieurs playlists, à la suite, avec UN bilan. */
    fun exportM3uAll(context: Context, playlists: List<Playlist>, titles: Map<String, String>) {
        if (playlists.size == 1) return exportM3u(context, playlists[0], titles)
        scope.launch {
            val dir = context.getExternalFilesDir("Playlists")
            if (dir == null) {
                exportMessage.value = "Export impossible : stockage indisponible."
                return@launch
            }
            val failed = ArrayList<String>()
            for (p in playlists) {
                try {
                    writeM3u(dir, p, titles)
                } catch (_: Exception) {
                    failed.add(p.name)
                }
            }
            exportMessage.value = if (failed.isEmpty())
                "${playlists.size} playlists exportées dans ${dir.absolutePath}"
            else "Export M3U échoué pour : ${failed.joinToString()}"
        }
    }

    /** Résultat du dernier export M3U (chemin créé, ou erreur) : l'écran
     *  affichait avant une confirmation générique, mensongère quand
     *  l'écriture échouait en silence (stockage indisponible). */
    val exportMessage = MutableStateFlow<String?>(null)

    /** Export M3U8 dans le dossier de fichiers externes de l'appli. */
    fun exportM3u(context: Context, playlist: Playlist, titles: Map<String, String>) {
        scope.launch {
            try {
                val dir = context.getExternalFilesDir("Playlists")
                if (dir == null) {
                    exportMessage.value = "Export impossible : stockage indisponible."
                    return@launch
                }
                val out = writeM3u(dir, playlist, titles)
                exportMessage.value =
                    "« ${playlist.name} » exportée : ${out.absolutePath}"
            } catch (e: Exception) {
                exportMessage.value =
                    "Export M3U échoué : ${e.message ?: e::class.java.simpleName}"
            }
        }
    }
}
