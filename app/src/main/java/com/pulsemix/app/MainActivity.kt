package com.pulsemix.app

import android.Manifest
import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Alarm
import androidx.compose.material.icons.rounded.LibraryMusic
import androidx.compose.material.icons.rounded.PlayCircle
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.lifecycle.viewmodel.compose.viewModel
import com.pulsemix.app.ui.AlarmsScreen
import com.pulsemix.app.ui.LibraryScreen
import com.pulsemix.app.ui.PlayerScreen
import com.pulsemix.app.ui.SettingsScreen

private val PulseColors = darkColorScheme(
    primary = Color(0xFFB497FF),
    onPrimary = Color(0xFF1B1730),
    secondary = Color(0xFF8AE0C8),
    background = Color(0xFF14111F),
    surface = Color(0xFF1D1930),
    surfaceVariant = Color(0xFF2A2442),
    onBackground = Color(0xFFEDE9F7),
    onSurface = Color(0xFFEDE9F7)
)

class MainActivity : ComponentActivity() {

    // Fichier audio ouvert depuis une autre appli (lecteur par défaut)
    private val externalUri = mutableStateOf<android.net.Uri?>(null)

    // Écran des réveils demandé (Assistant : « montre mes alarmes »)
    private val openAlarms = mutableStateOf(false)

    private fun handleViewIntent(intent: Intent?) {
        if (intent?.action == Intent.ACTION_VIEW && intent.data != null) {
            externalUri.value = intent.data
        }
        if (intent?.getBooleanExtra(EXTRA_OPEN_ALARMS, false) == true) {
            intent.removeExtra(EXTRA_OPEN_ALARMS)
            openAlarms.value = true
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleViewIntent(intent)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Filet : processus démarré avant le premier déverrouillage (réveil
        // de secours) — l'initialisation attendait le déverrouillage ; elle
        // est faite au plus tard ici (sans effet si déjà faite).
        com.pulsemix.app.Graph.init(applicationContext)
        // Seulement au vrai lancement : recréée (rotation, mode sombre),
        // l'activité retrouve son intent d'origine — le fichier ouvert
        // depuis une autre appli repartait de zéro à chaque rotation.
        if (savedInstanceState == null) handleViewIntent(intent)

        if (Build.VERSION.SDK_INT >= 33) {
            registerForActivityResult(
                ActivityResultContracts.RequestPermission()
            ) { }.launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        setContent {
            MaterialTheme(colorScheme = PulseColors) {
                val vm: PlayerViewModel = viewModel()
                // rememberSaveable : l'onglet courant survit à la rotation
                // (remember seul repartait sur le lecteur à chaque pivot)
                var screen by rememberSaveable { mutableStateOf(0) }

                val toPlay by externalUri
                LaunchedEffect(toPlay) {
                    toPlay?.let {
                        vm.playExternal(it)
                        externalUri.value = null
                        screen = 0
                    }
                }

                val wantAlarms by openAlarms
                LaunchedEffect(wantAlarms) {
                    if (wantAlarms) {
                        screen = 2
                        openAlarms.value = false
                    }
                }

                val folderPicker = rememberLauncherForActivityResult(
                    ActivityResultContracts.OpenDocumentTree()
                ) { uri ->
                    if (uri != null) {
                        // Lecture + écriture : l'écriture permet la
                        // suppression de morceaux depuis l'appli
                        contentResolver.takePersistableUriPermission(
                            uri,
                            Intent.FLAG_GRANT_READ_URI_PERMISSION or
                                Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                        )
                        vm.onFolderPicked(uri)
                    }
                }

                Scaffold(
                    containerColor = MaterialTheme.colorScheme.background,
                    bottomBar = {
                        NavigationBar {
                            NavigationBarItem(
                                selected = screen == 0,
                                onClick = { screen = 0 },
                                icon = { Icon(Icons.Rounded.PlayCircle, null) },
                                label = { Text("Lecteur") }
                            )
                            NavigationBarItem(
                                selected = screen == 1,
                                onClick = { screen = 1 },
                                icon = { Icon(Icons.Rounded.LibraryMusic, null) },
                                label = { Text("Bibliothèque") }
                            )
                            NavigationBarItem(
                                selected = screen == 2,
                                onClick = { screen = 2 },
                                icon = { Icon(Icons.Rounded.Alarm, null) },
                                label = { Text("Réveils") }
                            )
                            NavigationBarItem(
                                selected = screen == 3,
                                onClick = { screen = 3 },
                                icon = { Icon(Icons.Rounded.Settings, null) },
                                label = { Text("Réglages") }
                            )
                        }
                    }
                ) { padding ->
                    val mod = Modifier.padding(padding)
                    when (screen) {
                        0 -> PlayerScreen(vm, mod, onGoLibrary = { screen = 1 })
                        1 -> LibraryScreen(vm, mod, onPickFolder = {
                            folderPicker.launch(null)
                        })
                        2 -> AlarmsScreen(vm, mod)
                        else -> SettingsScreen(vm, mod)
                    }
                }
            }
        }
    }

    companion object {
        const val EXTRA_OPEN_ALARMS = "com.pulsemix.app.OPEN_ALARMS"
    }
}
