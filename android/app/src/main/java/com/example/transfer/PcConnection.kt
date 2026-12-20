package com.example.transfer

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

sealed interface ConnState {
    data object Idle : ConnState
    data object Connecting : ConnState
    /** The PC is asking its user whether this phone may connect. */
    data object WaitingApproval : ConnState
    data class Connected(val pcName: String) : ConnState
    data class Failed(val reason: String, val attempts: Int = 0) : ConnState
}

/**
 * One WebSocket from the phone to the PC. Either side can ask the other for things over it
 * (list a folder, rename, start a transfer, ...). If the connection drops it reconnects by itself,
 * looking for the PC on the network again if its address changed.
 */
class PcConnection(
    context: Context,
    private val store: PairingStore,
    private val deviceName: String
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val discovery = Discovery(context)
    private val _state = MutableStateFlow<ConnState>(ConnState.Idle)
    val state: StateFlow<ConnState> = _state.asStateFlow()

    @Volatile private var socket: WebSocket? = null
    @Volatile var pairing: Pairing? = null
        private set
    @Volatile var uploadPort: Int = 0
        private set
    @Volatile var client: OkHttpClient? = null
        private set

    /** Answers requests from the PC. Returns the reply fields; throws to report an error. */
    @Volatile var handler: (suspend (String, JSONObject) -> JSONObject)? = null

    private val pending = ConcurrentHashMap<Long, CompletableDeferred<JSONObject>>()
    private val nextId = AtomicLong(1)
    @Volatile private var wanted = false
    @Volatile private var attempts = 0
    private var reconnectJob: Job? = null
    private var openJob: Job? = null

    fun connect(p: Pairing) {
        wanted = true
        attempts = 0
        reconnectJob?.cancel()
        open(p)
    }

    fun disconnect() {
        wanted = false
        reconnectJob?.cancel()
        openJob?.cancel()
        closeSocket()
        _state.value = ConnState.Idle
    }

    private fun open(p: Pairing) {
        closeSocket()
        _state.value = ConnState.Connecting
        pairing = p
        uploadPort = 0
        openJob?.cancel()
        openJob = scope.launch {
            // The PC may have several addresses (Wi-Fi, hotspot, virtual adapters): use the one that answers.
            val hosts = (listOf(p.host) + p.hosts).distinct()
            val (working, errors) = firstReachable(hosts, p.port)
            if (!wanted) return@launch
            if (working == null) {
                connectionLost(
                    "Can't reach the PC. " +
                        hosts.joinToString("; ") { "$it: ${errors[it] ?: "no answer"}" }
                )
                return@launch
            }
            val target = if (working == p.host) p else p.copy(host = working).also { store.save(it) }
            pairing = target
            openSocket(target)
        }
    }

    /** Tries every address at once and returns the first that accepts a TCP connection, or null. */
    private suspend fun firstReachable(hosts: List<String>, port: Int): Pair<String?, Map<String, String>> {
        val winner = CompletableDeferred<String?>()
        val errors = java.util.concurrent.ConcurrentHashMap<String, String>()
        val left = AtomicInteger(hosts.size)
        for (h in hosts) {
            thread(isDaemon = true) {
                val ok = try {
                    Socket().use { it.connect(InetSocketAddress(h, port), 4_000) }
                    true
                } catch (e: Exception) {
                    errors[h] = e.message ?: e.javaClass.simpleName
                    false
                }
                if (ok) winner.complete(h)
                if (left.decrementAndGet() == 0) winner.complete(null)
            }
        }
        return winner.await() to errors
    }

    private fun openSocket(p: Pairing) {
        val tm = PinnedTrustManager(p.fp)
        val http = OkHttpClient.Builder()
            .sslSocketFactory(pinnedSocketFactory(tm), tm)
            .hostnameVerifier { _, _ -> true } // identity is checked by the pinned fingerprint instead
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .pingInterval(20, TimeUnit.SECONDS)
            .build()
        client = http
        val request = Request.Builder().url("wss://${p.host}:${p.port}/").build()
        socket = http.newWebSocket(request, Listener(p))
    }

    private fun closeSocket() {
        socket?.close(1000, null)
        socket = null
        failPending()
    }

    private fun connectionLost(reason: String) {
        socket = null
        failPending()
        if (wanted) {
            attempts++
            _state.value = ConnState.Failed(reason, attempts)
            scheduleReconnect()
        } else {
            _state.value = ConnState.Failed(reason)
        }
    }

    private fun scheduleReconnect() {
        reconnectJob?.cancel()
        reconnectJob = scope.launch {
            delay(minOf(2_000L * attempts, 15_000L))
            if (!wanted) return@launch
            var target = pairing ?: return@launch
            if (attempts >= 2) {
                val found = discovery.find(target.fp.take(16))
                if (found != null && (found.first != target.host || found.second != target.port)) {
                    target = target.copy(
                        host = found.first,
                        port = found.second,
                        hosts = (listOf(found.first) + target.hosts).distinct()
                    )
                    store.save(target)
                }
            }
            if (wanted) open(target)
        }
    }

    /** Send a request to the PC and wait for its answer. */
    suspend fun call(op: String, fill: JSONObject.() -> Unit = {}): JSONObject {
        val ws = socket
        if (ws == null || _state.value !is ConnState.Connected) throw IOException("Not connected to the PC")
        val id = nextId.getAndIncrement()
        val waiter = CompletableDeferred<JSONObject>()
        pending[id] = waiter
        try {
            ws.send(JSONObject().apply(fill).put("t", "req").put("id", id).put("op", op).toString())
            val res = try {
                withTimeout(30_000) { waiter.await() }
            } catch (e: TimeoutCancellationException) {
                throw IOException("The PC did not respond")
            }
            if (!res.optBoolean("ok")) throw IOException(res.optString("error", "Request failed"))
            return res
        } finally {
            pending.remove(id)
        }
    }

    suspend fun listPc(path: String): Listing = call("list") { put("path", path) }.toListing()

    /** Tell the PC a file is coming. Returns how many bytes of it the PC already holds. */
    suspend fun beginUpload(uploadId: String, name: String, size: Long, dest: String): Long =
        call("begin_upload") {
            put("upload_id", uploadId)
            put("name", name)
            put("size", size)
            put("dest", dest)
        }.getLong("offset")

    /** Let the PC window show the same queue the phone shows. */
    fun sendTransfers(items: List<TransferItem>) {
        if (_state.value !is ConnState.Connected) return
        val arr = JSONArray()
        for (t in items) {
            arr.put(
                JSONObject().put("id", t.id).put("name", t.name).put("dir", t.dir.name)
                    .put("size", t.size).put("sent", t.sent).put("status", t.status.name)
                    .put("error", t.error ?: JSONObject.NULL).put("speed", t.speed).put("eta", t.eta)
            )
        }
        socket?.send(JSONObject().put("t", "evt").put("kind", "transfers").put("items", arr).toString())
    }

    private fun failPending() {
        for (w in pending.values) w.completeExceptionally(IOException("Disconnected"))
        pending.clear()
    }

    private inner class Listener(private val start: Pairing) : WebSocketListener() {
        private fun current(ws: WebSocket) = ws === socket

        override fun onOpen(webSocket: WebSocket, response: Response) {
            webSocket.send(
                JSONObject().put("t", "hello").put("key", start.key)
                    .put("device_id", store.deviceId).put("device", deviceName).toString()
            )
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            if (!current(webSocket)) return
            val msg = try { JSONObject(text) } catch (e: Exception) { return }
            when (msg.optString("t")) {
                "hello_pending" -> _state.value = ConnState.WaitingApproval
                "hello_ok" -> {
                    uploadPort = msg.optInt("upload_port", 0)
                    val token = msg.optString("token")
                    if (token.isNotEmpty()) {
                        store.updateKey(token)
                        pairing = pairing?.copy(key = token)
                    }
                    attempts = 0
                    _state.value = ConnState.Connected(msg.optString("pc", start.name))
                }
                "hello_err" -> {
                    // Wrong key, denied, or removed on the PC: retrying would not help.
                    wanted = false
                    socket = null
                    _state.value = ConnState.Failed(msg.optString("reason", "The PC rejected this phone"))
                    webSocket.close(1000, null)
                }
                "res" -> pending.remove(msg.optLong("id"))?.complete(msg)
                "req" -> scope.launch { answer(webSocket, msg) }
            }
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            if (current(webSocket)) connectionLost("Connection closed")
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            if (current(webSocket)) connectionLost(t.message ?: "Could not reach the PC")
        }
    }

    private suspend fun answer(ws: WebSocket, msg: JSONObject) {
        val id = msg.optLong("id")
        val reply = try {
            val h = handler ?: throw IOException("The phone is not ready")
            h(msg.optString("op"), msg).put("t", "res").put("id", id).put("ok", true)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            errorJson(id, e.message ?: "Request failed")
        }
        ws.send(reply.toString())
    }
}
