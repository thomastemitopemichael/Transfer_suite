package com.example.transfer

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.PowerManager
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val app = application as TransferApp
        setContent {
            TransferTheme {
                Surface(Modifier.fillMaxSize()) { AppScreen(app) }
            }
        }
    }
}

private val Accent = Color(0xFF3F6FE0)

@Composable
fun TransferTheme(content: @Composable () -> Unit) {
    val scheme: ColorScheme = if (isSystemInDarkTheme()) {
        darkColorScheme(primary = Color(0xFF7C9CF0))
    } else {
        lightColorScheme(primary = Accent)
    }
    MaterialTheme(colorScheme = scheme, content = content)
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

private fun ignoringBatteryOptimizations(context: Context): Boolean =
    (context.getSystemService(Context.POWER_SERVICE) as PowerManager).isIgnoringBatteryOptimizations(context.packageName)

@Composable
fun AppScreen(app: TransferApp) {
    val ctx = LocalContext.current
    val conn = app.connection
    val state by conn.state.collectAsStateWithLifecycle()
    val items by app.transfers.items.collectAsStateWithLifecycle()

    var pairing by remember { mutableStateOf(app.store.load()) }
    var hasAccess by remember { mutableStateOf(FileOps.hasAccess(ctx)) }
    var batteryOk by remember { mutableStateOf(ignoringBatteryOptimizations(ctx)) }
    var batteryDismissed by remember { mutableStateOf(app.store.batteryPromptDismissed) }
    var simple by remember { mutableStateOf(app.store.simpleMode) }
    var tab by remember { mutableIntStateOf(0) }
    var fullScreen by remember { mutableStateOf(false) }
    var showSettings by remember { mutableStateOf(false) }
    var showExit by remember { mutableStateOf(false) }
    // Shown once, right after the first time the app is opened, before anything asks for permission.
    var storageIntro by remember { mutableStateOf(!app.store.askedStorage && !FileOps.hasAccess(ctx)) }
    var notifyReady by remember { mutableStateOf(!storageIntro) }
    val phone = remember { BrowserState() }
    val pc = remember { BrowserState() }
    val localFs = remember { LocalFs(ctx) }
    val pcFs = remember { PcFs(conn) }

    val version = remember {
        runCatching { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName }.getOrNull().orEmpty()
    }
    var lastDone by remember { mutableIntStateOf(0) }
    val doneCount = items.count { it.status == TStatus.Done }
    val activeCount = items.count { it.status == TStatus.Queued || it.status == TStatus.Sending }
    // When a transfer finishes, folders on screen may have changed.
    LaunchedEffect(doneCount) {
        if (doneCount > lastDone) Toast.makeText(ctx, "Transfer finished", Toast.LENGTH_SHORT).show()
        lastDone = doneCount
        if (doneCount > 0) {
            phone.reload()
            pc.reload()
        }
    }

    LifecycleResumeEffect(Unit) {
        hasAccess = FileOps.hasAccess(ctx)
        batteryOk = ignoringBatteryOptimizations(ctx)
        if (!storageIntro) notifyReady = true
        onPauseOrDispose { }
    }

    val scan = rememberLauncherForActivityResult(ScanContract()) { result ->
        val text = result.contents ?: return@rememberLauncherForActivityResult
        val p = Pairing.parse(text)
        if (p == null) {
            Toast.makeText(ctx, "That is not a pairing code from the PC app", Toast.LENGTH_LONG).show()
        } else {
            app.store.save(p)
            pairing = p
            pc.reset("")
            conn.connect(p)
        }
    }
    val legacyStorage = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        hasAccess = FileOps.hasAccess(ctx)
    }
    val notifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }

    LaunchedEffect(notifyReady) {
        if (notifyReady && Build.VERSION.SDK_INT >= 33 && !app.store.askedNotifications) {
            app.store.askedNotifications = true
            val granted = ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
            if (!granted) notifications.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    fun startScan() {
        scan.launch(
            ScanOptions()
                .setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                .setPrompt("Scan the code shown in the PC app")
                .setBeepEnabled(false)
                .setOrientationLocked(false)
        )
    }

    fun requestStorage() {
        if (Build.VERSION.SDK_INT >= 30) {
            ctx.startActivity(
                Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:${ctx.packageName}"))
            )
        } else {
            legacyStorage.launch(
                arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE)
            )
        }
    }

    fun requestBackground() {
        runCatching {
            ctx.startActivity(
                Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${ctx.packageName}"))
            )
        }.onFailure {
            ctx.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }
    }

    fun paste(clip: Clip, dest: String, toPc: Boolean) {
        if (toPc) app.transfers.enqueueUpload(clip.paths, dest) else app.transfers.enqueueDownload(clip.paths, dest)
        val n = clip.paths.size
        Toast.makeText(ctx, "Sending $n item${if (n == 1) "" else "s"}", Toast.LENGTH_SHORT).show()
        tab = 2
    }

    // The browser tab on screen, if any: Back should walk through its folders before leaving the app.
    val phoneMin = Environment.getExternalStorageDirectory().path
    val active: BrowserState? = when {
        simple || pairing == null -> null
        tab == 0 -> if (hasAccess) phone else null
        tab == 1 -> pc
        else -> null
    }
    BackHandler {
        when {
            showSettings -> showSettings = false
            storageIntro -> {}
            active?.handleBack(if (tab == 0) phoneMin else null) == true -> {}
            fullScreen -> fullScreen = false
            AppPrefs.confirmClose -> showExit = true
            else -> ctx.findActivity()?.finish()
        }
    }

    // Full screen hides the system bars as well as the app's own header and tabs.
    val view = LocalView.current
    DisposableEffect(fullScreen) {
        val window = ctx.findActivity()?.window
        if (window != null) {
            val bars = WindowCompat.getInsetsController(window, view)
            if (fullScreen) {
                bars.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                bars.hide(WindowInsetsCompat.Type.systemBars())
            } else {
                bars.show(WindowInsetsCompat.Type.systemBars())
            }
        }
        onDispose { }
    }
    val chrome = !(fullScreen && !simple && pairing != null && tab <= 1)

    Box(Modifier.fillMaxSize()) {
    Column(Modifier.fillMaxSize().safeDrawingPadding()) {
        if (chrome) Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text("Transfer", style = MaterialTheme.typography.headlineSmall)
            if (pairing == null) TextButton(onClick = { showSettings = true }) { Text("Settings") }
            StatusChip(state, paired = pairing != null)
        }

        if (pairing == null) {
            EmptyState(
                title = "Pair with your PC",
                body = "Open the Transfer app on your PC, then scan the QR code it shows. You only need to do this once.",
                action = "Scan QR code",
                onAction = ::startScan
            )
            return@Column
        }

        if (chrome) Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            FilterChip(selected = simple, onClick = { simple = true; app.store.simpleMode = true }, label = { Text("Simple") })
            FilterChip(selected = !simple, onClick = { simple = false; app.store.simpleMode = false }, label = { Text("Pro") })
            Spacer(Modifier.weight(1f))
            TextButton(onClick = { showSettings = true }) { Text("Settings") }
            TextButton(onClick = ::startScan) { Text("Re-pair") }
        }

        if (chrome) when (val s = state) {
            ConnState.WaitingApproval -> InfoCard(
                "Waiting for your PC",
                "A window on the PC is asking whether to allow this phone. Click Allow there."
            )
            is ConnState.Failed -> Card(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Not connected", style = MaterialTheme.typography.titleMedium)
                    Text(AppPrefs.display(s.reason, "Can't reach your PC."), color = MaterialTheme.colorScheme.error)
                    Text(
                        if (s.attempts >= 3) {
                            "Still looking for your PC. Check that the PC app is open and both devices are on the same Wi-Fi. " +
                                "Some routers stop devices from seeing each other; if so, turn on your phone's hotspot and connect the PC to it."
                        } else {
                            "Make sure the PC app is open and both devices are on the same Wi-Fi. This phone keeps trying by itself."
                        },
                        style = MaterialTheme.typography.bodySmall
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { pairing?.let(conn::connect) }) { Text("Try now") }
                        OutlinedButton(onClick = ::startScan) { Text("Scan again") }
                    }
                }
            }
            else -> {}
        }

        if (chrome && activeCount > 0 && !batteryOk && !batteryDismissed) {
            Card(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Keep big transfers running", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "Some phones stop apps when the screen is off. Allow Transfer to run in the background so large files finish.",
                        style = MaterialTheme.typography.bodySmall
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = ::requestBackground) { Text("Allow") }
                        TextButton(onClick = { batteryDismissed = true; app.store.batteryPromptDismissed = true }) { Text("Not now") }
                    }
                }
            }
        }

        if (simple) {
            SimpleHome(app)
        } else {
            if (chrome) TabRow(selectedTabIndex = tab) {
                Tab(selected = tab == 0, onClick = { tab = 0 }, text = { Text("This phone") })
                Tab(selected = tab == 1, onClick = { tab = 1 }, text = { Text("My PC") })
                Tab(
                    selected = tab == 2, onClick = { tab = 2 },
                    text = { Text(if (activeCount > 0) "Transfers ($activeCount)" else "Transfers") }
                )
            }
            when (tab) {
                0 -> if (!hasAccess) {
                    EmptyState(
                        title = "Allow file access",
                        body = "Transfer needs permission to see your files so you can browse this phone and send folders.",
                        action = "Allow access",
                        onAction = ::requestStorage
                    )
                } else {
                    FileBrowser(
                        state = phone, fs = localFs, remote = false, enabled = true, waitingText = "",
                        thumbs = true, app = app,
                        minPath = Environment.getExternalStorageDirectory().path,
                        fullScreen = fullScreen, onToggleFullScreen = { fullScreen = !fullScreen },
                        onPaste = { clip, dest -> paste(clip, dest, toPc = false) }
                    )
                }
                1 -> FileBrowser(
                    state = pc, fs = pcFs, remote = true, enabled = state is ConnState.Connected,
                    waitingText = "Waiting for the PC. Open the Transfer app on your PC.",
                    thumbs = false, app = app, minPath = null,
                    fullScreen = fullScreen, onToggleFullScreen = { fullScreen = !fullScreen },
                    onPaste = { clip, dest -> paste(clip, dest, toPc = true) }
                )
                else -> Column(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
                    if (items.any { it.status == TStatus.Done || it.status == TStatus.Canceled }) {
                        TextButton(onClick = { app.transfers.clearFinished() }) { Text("Clear finished") }
                    }
                    TransferList(items, app.transfers, modifier = Modifier.weight(1f))
                }
            }
        }
    }

    if (showSettings) {
        Surface(Modifier.fillMaxSize()) {
            Box(Modifier.safeDrawingPadding()) {
                SettingsScreen(
                    hasAccess = hasAccess, version = version,
                    onAllowAccess = ::requestStorage, onClose = { showSettings = false }
                )
            }
        }
    }
    }

    if (storageIntro) {
        AlertDialog(
            onDismissRequest = {},
            title = { Text("Allow access to your files") },
            text = {
                Text(
                    "Transfer needs permission to see the files on this phone, so you can browse them and send them to your PC. " +
                        "On the next screen, switch the permission on for Transfer, then come back."
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    app.store.askedStorage = true
                    storageIntro = false
                    requestStorage()
                }) { Text("Continue") }
            },
            dismissButton = {
                TextButton(onClick = {
                    app.store.askedStorage = true
                    storageIntro = false
                    notifyReady = true
                }) { Text("Not now") }
            }
        )
    }

    if (showExit) {
        AlertDialog(
            onDismissRequest = { showExit = false },
            title = { Text("Close Transfer?") },
            text = {
                Text(
                    if (activeCount > 0) {
                        "$activeCount ${if (activeCount == 1) "transfer is" else "transfers are"} still running and will keep going in the background."
                    } else {
                        "You can open it again any time."
                    }
                )
            },
            confirmButton = { TextButton(onClick = { showExit = false; ctx.findActivity()?.finish() }) { Text("Close") } },
            dismissButton = { TextButton(onClick = { showExit = false }) { Text("Stay") } }
        )
    }
}

@Composable
private fun InfoCard(title: String, body: String) {
    Card(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text(body, style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun StatusChip(state: ConnState, paired: Boolean) {
    val (text, color) = when (state) {
        is ConnState.Connected -> "Connected to ${state.pcName}" to Color(0xFF1F9D55)
        ConnState.Connecting -> "Connecting\u2026" to Color(0xFFE0A020)
        ConnState.WaitingApproval -> "Waiting for PC to allow" to Color(0xFFE0A020)
        is ConnState.Failed -> "Not connected" to MaterialTheme.colorScheme.error
        ConnState.Idle -> (if (paired) "Not connected" else "Not paired") to MaterialTheme.colorScheme.outline
    }
    AssistChip(
        onClick = {},
        label = { Text(text, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        leadingIcon = { Box(Modifier.size(10.dp).background(color, CircleShape)) }
    )
}

@Composable
private fun EmptyState(title: String, body: String, action: String, onAction: () -> Unit) {
    Column(
        Modifier.fillMaxSize().padding(32.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(title, style = MaterialTheme.typography.titleLarge)
        Spacer(Modifier.size(8.dp))
        Text(body, style = MaterialTheme.typography.bodyMedium)
        Spacer(Modifier.size(20.dp))
        Button(onClick = onAction) { Text(action) }
    }
}
