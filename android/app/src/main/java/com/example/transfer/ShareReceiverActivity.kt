package com.example.transfer

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle

/** Target of Android's Share sheet: Gallery or Files, Share, Transfer. */
class ShareReceiverActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val app = application as TransferApp

        if (app.store.load() == null) {
            Toast.makeText(this, "Pair with your PC first", Toast.LENGTH_LONG).show()
            startActivity(Intent(this, MainActivity::class.java))
            finish()
            return
        }
        if (savedInstanceState == null) {
            val uris = sharedUris(intent)
            if (uris.isEmpty()) {
                finish()
                return
            }
            app.transfers.enqueueUris(uris)
        }

        setContent {
            TransferTheme {
                Surface(Modifier.fillMaxSize()) {
                    val items by app.transfers.items.collectAsStateWithLifecycle()
                    val state by app.connection.state.collectAsStateWithLifecycle()
                    val busy = items.any { it.status == TStatus.Queued || it.status == TStatus.Sending }
                    Column(
                        Modifier.fillMaxSize().safeDrawingPadding().padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Text("Sending to PC", style = MaterialTheme.typography.headlineSmall)
                        when (val st = state) {
                            is ConnState.Connected -> Text("Connected to ${st.pcName}", style = MaterialTheme.typography.bodySmall)
                            ConnState.WaitingApproval -> Text(
                                "Approve this phone on your PC to continue.",
                                style = MaterialTheme.typography.bodySmall
                            )
                            else -> {}
                        }
                        if (busy) {
                            Text(
                                "Keep this screen open until the files are sent.",
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                        TransferList(items, app.transfers, modifier = Modifier.weight(1f))
                        Button(onClick = { finish() }, modifier = Modifier.fillMaxWidth()) {
                            Text(if (busy) "Cancel and close" else "Done")
                        }
                    }
                }
            }
        }
    }

    private fun sharedUris(i: Intent): List<Uri> = when (i.action) {
        Intent.ACTION_SEND -> listOfNotNull(singleUri(i))
        Intent.ACTION_SEND_MULTIPLE -> multiUri(i)
        else -> emptyList()
    }

    private fun singleUri(i: Intent): Uri? =
        if (Build.VERSION.SDK_INT >= 33) {
            i.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
        } else {
            @Suppress("DEPRECATION")
            i.getParcelableExtra(Intent.EXTRA_STREAM)
        }

    private fun multiUri(i: Intent): List<Uri> =
        if (Build.VERSION.SDK_INT >= 33) {
            i.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java).orEmpty()
        } else {
            @Suppress("DEPRECATION")
            i.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM).orEmpty()
        }
}
