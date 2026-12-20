package com.example.transfer

import android.app.Application
import android.os.Build
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.launch

/** Items copied in the file manager, waiting to be pasted into the other tab. */
data class Clip(val fromRemote: Boolean, val paths: List<String>)

class TransferApp : Application() {
    lateinit var store: PairingStore
        private set
    lateinit var connection: PcConnection
        private set
    lateinit var transfers: TransferManager
        private set

    /** The clipboard shared by the This phone and My PC tabs. */
    var clip by mutableStateOf<Clip?>(null)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    override fun onCreate() {
        super.onCreate()
        store = PairingStore(this)
        connection = PcConnection(this, store, Build.MODEL ?: "Android phone")
        transfers = TransferManager(this, connection)
        connection.handler = RemoteHandler(this, transfers)::handle

        // Keep the PC window's transfer list in step with the phone's queue.
        scope.launch {
            transfers.items.conflate().collect { items ->
                connection.sendTransfers(items)
                delay(500)
            }
        }
        scope.launch {
            connection.state.collect { s ->
                if (s is ConnState.Connected) connection.sendTransfers(transfers.items.value)
            }
        }

        store.load()?.let(connection::connect)
    }
}
