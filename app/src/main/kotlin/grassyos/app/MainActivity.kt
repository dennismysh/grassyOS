package grassyos.app

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.KeyEvent as AndroidKeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

private val Screen = Color(0xFF10200F)
private val Phosphor = Color(0xFFB8F0A8)
private val KeyFace = Color(0xFF24401F)

class MainActivity : ComponentActivity() {
    private lateinit var host: KernelHost

    /** A disk from another app, waiting for the person to say yes. */
    private var offered by mutableStateOf<Uri?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        // One kernel per process, so it keeps running when the screen rotates.
        host = running ?: KernelHost(applicationContext).also { running = it }
        host.start()
        if (savedInstanceState == null) offered = DiskSharing.taken(intent)
        setContent {
            GrassyScreen(host)
            offered?.let { uri ->
                InsertDiskDialog(
                    onInsert = {
                        offered = null
                        host.importDisk { contentResolver.openInputStream(uri) }
                    },
                    onDismiss = { offered = null },
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        DiskSharing.taken(intent)?.let { offered = it }
    }

    override fun onPause() {
        super.onPause()
        // Like 86-DOS's disk reset: get everything onto the disk image, in
        // case Android closes the app in the background.
        host.flush()
    }

    override fun onDestroy() {
        super.onDestroy()
        if (isFinishing) {
            host.stop()
            running = null
        }
    }

    companion object {
        private var running: KernelHost? = null
    }
}

/** ESC sequences for the 86-DOS template-editing keys. */
private val editKeys = listOf(
    "Copy 1" to "S",
    "Copy to" to "T",
    "Copy all" to "U",
    "Skip 1" to "V",
    "Skip to" to "W",
    "Kill" to "H",
    "Template" to "M",
)

@Composable
fun GrassyScreen(host: KernelHost) {
    val terminal = host.terminal
    val listState = rememberLazyListState()
    val focus = remember { FocusRequester() }
    var insert by remember { mutableStateOf(false) }
    var menuOpen by remember { mutableStateOf(false) }

    // The text field holds one space, so a backspace on the soft keyboard
    // always has something to delete and reaches us.
    var field by remember { mutableStateOf(TextFieldValue(" ", TextRange(1))) }

    LaunchedEffect(terminal.version.value) {
        if (terminal.lines.isNotEmpty()) listState.scrollToItem(terminal.lines.lastIndex)
    }
    LaunchedEffect(Unit) { focus.requestFocus() }

    Column(
        Modifier
            .fillMaxSize()
            .background(Screen)
            .safeDrawingPadding()
            .imePadding(),
    ) {
        Box(Modifier.weight(1f).fillMaxWidth().clickable { focus.requestFocus() }) {
            LazyColumn(state = listState, modifier = Modifier.fillMaxSize().padding(8.dp)) {
                itemsIndexed(terminal.lines) { i, line ->
                    val shown = if (i == terminal.lines.lastIndex) {
                        val col = terminal.cursorColumn
                        line.take(col).padEnd(col) + "\u2588" + line.drop(col + 1)
                    } else {
                        line
                    }
                    Text(shown, color = Phosphor, fontFamily = FontFamily.Monospace, fontSize = 13.sp)
                }
            }
        }

        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(4.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            KeyButton("Ctrl-C") { host.ctrlC() }
            for ((label, letter) in editKeys) {
                KeyButton(label) { host.keys(byteArrayOf(27, letter[0].code.toByte())) }
            }
            KeyButton(if (insert) "Ins on" else "Ins off") {
                insert = !insert
                host.keys(byteArrayOf(27, (if (insert) 'P' else 'Q').code.toByte()))
            }
            Box {
                KeyButton("Disk") { menuOpen = true }
                DiskMenu(host, menuOpen) { menuOpen = false }
            }
        }

        BasicTextField(
            value = field,
            onValueChange = { new ->
                val typed = new.text
                when {
                    typed.isEmpty() -> host.key(8)
                    typed.length > 1 -> host.keys(typed.drop(1).replace('\n', '\r').toByteArray(Charsets.UTF_8))
                }
                field = TextFieldValue(" ", TextRange(1))
            },
            modifier = Modifier
                .fillMaxWidth()
                .height(1.dp)
                .focusRequester(focus)
                .onPreviewKeyEvent { e ->
                    if (e.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                    when (e.key) {
                        Key.Enter, Key.NumPadEnter -> { host.key(13); true }
                        Key.Backspace -> { host.key(8); true }
                        Key.Escape -> { host.key(27); true }
                        else -> {
                            val native = e.nativeKeyEvent
                            if (native.isCtrlPressed && native.keyCode == AndroidKeyEvent.KEYCODE_C) {
                                host.ctrlC()
                                true
                            } else {
                                false
                            }
                        }
                    }
                },
            textStyle = TextStyle(color = Color.Transparent),
            cursorBrush = SolidColor(Color.Transparent),
            keyboardOptions = KeyboardOptions(
                capitalization = KeyboardCapitalization.None,
                autoCorrectEnabled = false,
                keyboardType = KeyboardType.Ascii,
                imeAction = ImeAction.Send,
            ),
            keyboardActions = KeyboardActions(onSend = { host.key(13) }),
            singleLine = true,
        )
    }
}

@Composable
private fun KeyButton(label: String, onClick: () -> Unit) {
    Box(
        Modifier
            .background(KeyFace)
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 8.dp),
    ) {
        Text(label, color = Phosphor, fontFamily = FontFamily.Monospace, fontSize = 12.sp)
    }
}

@Composable
private fun InsertDiskDialog(onInsert: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Insert this disk?") },
        text = { Text("It replaces the disk in grassyOS now, and stops any running program. BACK UNDO brings your disk back.") },
        confirmButton = { TextButton(onClick = onInsert) { Text("Insert") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun DiskMenu(host: KernelHost, open: Boolean, onDismiss: () -> Unit) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val exporter = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        if (uri != null) context.contentResolver.openOutputStream(uri)?.use { host.exportDisk(it) }
    }
    val importer = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) host.importDisk { context.contentResolver.openInputStream(uri) }
    }
    DropdownMenu(expanded = open, onDismissRequest = onDismiss) {
        DropdownMenuItem(text = { Text("Give disk to a friend") }, onClick = {
            onDismiss()
            host.giveDisk()
        })
        DropdownMenuItem(text = { Text("Save disk image") }, onClick = {
            onDismiss()
            exporter.launch("grassy.img")
        })
        DropdownMenuItem(text = { Text("Open disk image") }, onClick = {
            onDismiss()
            importer.launch(arrayOf("*/*"))
        })
        DropdownMenuItem(text = { Text("Reset disk") }, onClick = {
            onDismiss()
            host.resetDisk()
        })
    }
}
