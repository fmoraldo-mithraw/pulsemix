package com.pulsemix.app.ui

import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.AssistChipDefaults
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/** Une action de la barre de sélection multiple. */
class SelectionAction(
    val label: String,
    val icon: ImageVector,
    val destructive: Boolean = false,
    val onClick: () -> Unit
)

/**
 * Barre affichée pendant une sélection multiple (ouverte par un appui
 * long) : nombre d'éléments, « Tout », et les actions possibles.
 */
@Composable
fun SelectionBar(
    count: Int,
    total: Int,
    onClose: () -> Unit,
    onSelectAll: () -> Unit,
    actions: List<SelectionAction>
) {
    ElevatedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(horizontal = 4.dp, vertical = 4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onClose) {
                    Icon(Icons.Rounded.Close, "Annuler la sélection")
                }
                Text(
                    if (count <= 1) "$count sélectionné" else "$count sélectionnés",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.weight(1f)
                )
                TextButton(onClick = onSelectAll, enabled = count < total) {
                    Text("Tout")
                }
            }
            Row(
                Modifier
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                for (a in actions) {
                    val tint = if (a.destructive) MaterialTheme.colorScheme.error
                    else MaterialTheme.colorScheme.onSurface
                    AssistChip(
                        onClick = a.onClick,
                        enabled = count > 0,
                        label = { Text(a.label, color = tint) },
                        leadingIcon = {
                            Icon(
                                a.icon, null,
                                tint = tint,
                                modifier = Modifier.size(AssistChipDefaults.IconSize)
                            )
                        }
                    )
                }
            }
        }
    }
}

/** Case à cocher d'une ligne en mode sélection. */
@Composable
fun SelectionCheck(checked: Boolean, onToggle: () -> Unit) {
    Checkbox(checked = checked, onCheckedChange = { onToggle() })
}

/** Confirmation d'une action destructive sur plusieurs éléments. */
@Composable
fun ConfirmBatchDialog(
    title: String,
    message: String,
    confirmLabel: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { Text(message) },
        confirmButton = {
            Button(
                onClick = onConfirm,
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.error,
                    contentColor = MaterialTheme.colorScheme.onError
                )
            ) { Text(confirmLabel) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Annuler") } }
    )
}

/**
 * Ajout de morceaux à une playlist : une existante (les morceaux sont
 * ajoutés à la fin, sans doublon) ou une nouvelle.
 */
@Composable
fun AddToPlaylistDialog(
    count: Int,
    playlists: List<com.pulsemix.app.data.Playlist>,
    onPick: (String) -> Unit,
    onDismiss: () -> Unit
) {
    var name by remember { mutableStateOf("") }
    // Les sets enregistrés automatiquement (dossier) ne sont pas proposés
    @Suppress("NAME_SHADOWING")
    val playlists = playlists.filter { it.folder == null }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (count <= 1) "Ajouter 1 morceau à…" else "Ajouter $count morceaux à…") },
        text = {
            // Beaucoup de playlists : sans défilement, le bas (dont
            // « Nouvelle playlist ») était coupé
            Column(
                Modifier.verticalScroll(rememberScrollState())
            ) {
                for (p in playlists) {
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        TextButton(
                            onClick = { onPick(p.name) },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text(
                                "${p.name} (${p.uris.size})",
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                    }
                }
                if (playlists.isNotEmpty()) {
                    HorizontalDivider(Modifier.padding(vertical = 6.dp))
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = name,
                        onValueChange = { name = it },
                        label = { Text("Nouvelle playlist") },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                    Spacer(Modifier.width(6.dp))
                    Button(
                        enabled = name.isNotBlank(),
                        onClick = { onPick(name.trim()) }
                    ) { Text("Créer") }
                }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss) { Text("Annuler") } }
    )
}
