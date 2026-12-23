package com.rm.whelk.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp

/** Shown in place of the app while the vault can't be opened. */
@Composable
fun VaultFailedScreen(trying: Boolean, onRetry: () -> Unit, onStartEmpty: () -> Unit) {
    var confirming by remember { mutableStateOf(false) }
    Column(
        Modifier.fillMaxSize().padding(32.dp),
        verticalArrangement = Arrangement.spacedBy(24.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        CursorTitle("couldn't open")
        Text(
            "Your saved connections and keys couldn't be opened. The file hasn't been changed. Try again, or restart the phone.",
            textAlign = TextAlign.Center,
        )
        Button(shape = MaterialTheme.shapes.small, onClick = onRetry, enabled = !trying) { Text(if (trying) "Trying…" else "Try again") }
        OutlinedButton(shape = MaterialTheme.shapes.small, onClick = { confirming = true }, enabled = !trying) { Text("Start empty") }
    }
    if (confirming) {
        AlertDialog(
            onDismissRequest = { confirming = false },
            title = { Text("Start with nothing saved?") },
            text = { Text("Whelk will open without your connections and keys, and sync may need setting up again. The old file is kept, and what's in it comes back if it opens on a later start.") },
            confirmButton = { TextButton(onClick = { confirming = false; onStartEmpty() }) { Text("Start empty") } },
            dismissButton = { TextButton(onClick = { confirming = false }) { Text("Cancel") } },
        )
    }
}

/** Tells the user once that a vault file was set aside. */
@Composable
fun SetAsideDialog(onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Saved data couldn't be read") },
        text = {
            Text("A file with connections and keys was damaged, or the phone lost the key for it. It's been set aside and is tried again each time Whelk starts. If you have a backup, you can restore it in Settings.")
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("OK") } },
    )
}
