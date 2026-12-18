package dev.wonderdesk.packrat

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.text.format.DateUtils
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.documentfile.provider.DocumentFile
import dev.wonderdesk.shared.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

class MainActivity : WonderActivity() {
    @Composable override fun Content() = PackratApp()
    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); setIntent(intent); incoming.value = intent }
    companion object { val incoming = mutableStateOf<Intent?>(null) }
}

private const val ABOUT = "Packrat opens, creates and extracts archives. Browse a ZIP, TAR or TAR.GZ like a folder, preview files without extracting, " +
    "pull out just what you need, test an archive for damage, and pack files or whole folders into a new ZIP."

data class Recent(val uri: String, val name: String, val at: Long)

private fun Context.recents(): List<Recent> = runCatching {
    JSONArray(prefs("packrat").getString("recent", "[]")).let { a -> (0 until a.length()).map { a.getJSONObject(it).let { o -> Recent(o.getString("uri"), o.getString("name"), o.getLong("at")) } } }
}.getOrDefault(emptyList())

private fun Context.addRecent(r: Recent) {
    val list = (listOf(r) + recents().filter { it.uri != r.uri }).take(prefs("packrat").getInt("recentMax", 12))
    prefs("packrat").edit().putString("recent", JSONArray(list.map { JSONObject().put("uri", it.uri).put("name", it.name).put("at", it.at) }).toString()).apply()
}

private fun Context.removeRecent(uri: String) {
    val list = recents().filter { it.uri != uri }
    prefs("packrat").edit().putString("recent", JSONArray(list.map { JSONObject().put("uri", it.uri).put("name", it.name).put("at", it.at) }).toString()).apply()
}

class Opened(val uri: Uri, val name: String, val format: Format, val entries: List<Entry>, val bytes: Long)

@Composable
fun PackratApp() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var opened by remember { mutableStateOf<Opened?>(null) }
    var loading by remember { mutableStateOf<String?>(null) }
    var creating by rememberSaveable { mutableStateOf(false) }
    val toast = remember { mutableStateOf<(String) -> Unit>({}) }
    var askPassword by remember { mutableStateOf<Pair<Uri, Boolean>?>(null) }
    var recentsShown by remember { mutableIntStateOf(0) }
    fun open(uri: Uri, recent: Recent? = null) {
        loading = context.displayName(uri)
        scope.launch {
            val r = withContext(Dispatchers.IO) {
                runCatching {
                    val name = context.displayName(uri)
                    val head = context.contentResolver.openInputStream(uri)!!.use { s -> ByteArray(512).also { var o = 0; while (o < 512) { val n = s.read(it, o, 512 - o); if (n < 0) break; o += n } } }
                    val fmt = Archives.detect(name, head) ?: throw ArchiveError("Packrat can open ZIP, 7Z, RAR, JAR, APK, TAR, TAR.GZ and GZ files. ${name.substringAfterLast('.', "This").uppercase()} isn't supported yet.")
                    val size = runCatching { context.contentResolver.openFileDescriptor(uri, "r")!!.use { it.statSize } }.getOrDefault(-1L)
                    Opened(uri, name, fmt, Archives.list(context, uri, fmt, name), size)
                }
            }
            loading = null
            r.onSuccess { opened = it; runCatching { context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }; context.addRecent(Recent(uri.toString(), it.name, System.currentTimeMillis())) }
                .onFailure { e ->
                    when {
                        e is PasswordNeeded -> askPassword = uri to e.wrong
                        // A recent archive that is gone, or was only shared with Packrat for one visit: say so plainly and drop it from the list.
                        recent != null && (e is SecurityException || e is java.io.FileNotFoundException || e is IllegalArgumentException || e is NullPointerException) -> {
                            context.removeRecent(recent.uri); recentsShown++
                            toast.value("${recent.name} can't be opened any more. It was moved or deleted, or it was only shared with Packrat once. Open it again to get it back here.")
                        }
                        else -> toast.value(e.message ?: "Couldn't open that archive")
                    }
                }
        }
    }
    askPassword?.let { (u, wrong) ->
        InputDialog(if (wrong) "Wrong password, try again" else "This archive is locked", "Password", confirm = "Open", onDismiss = { askPassword = null; Archives.password = null }) { pw ->
            askPassword = null; Archives.password = pw; open(u)
        }
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { it?.let { u -> Archives.password = null; open(u) } }
    val incoming by MainActivity.incoming
    LaunchedEffect(incoming) {
        val i = incoming ?: (context as ComponentActivity).intent
        MainActivity.incoming.value = null; (context as ComponentActivity).intent = Intent()
        val uri = i?.data ?: if (i?.action == Intent.ACTION_SEND) @Suppress("DEPRECATION") i.getParcelableExtra(Intent.EXTRA_STREAM) as? Uri else null
        if (uri != null) open(uri)
    }
    val o = opened
    when {
        creating -> CreateScreen(onClose = { creating = false })
        o != null -> ArchiveScreen(o, onClose = { opened = null })
        else -> WonderApp(appName = "Packrat", about = ABOUT, actions = {
            ToolbarButton(WonderIcons.FolderOpen, "Open archive", { picker.launch(arrayOf("*/*")) })
        }, settings = {
            val pk = remember { context.prefs("packrat") }
            Panel(title = "Archives") {
                var rm by remember { mutableIntStateOf(pk.getInt("recentMax", 12)) }
                Column(Modifier.padding(16.dp, 10.dp)) { Text("Remember recent archives", style = MaterialTheme.typography.labelLarge)
                    Row(Modifier.scrollRow(), horizontalArrangement = Arrangement.spacedBy(8.dp)) { listOf(0 to "None", 6 to "6", 12 to "12", 30 to "30").forEach { (v, n) -> Chip(n, rm == v, { rm = v; pk.edit().putInt("recentMax", v).apply(); if (v == 0) pk.edit().remove("recent").apply() }) } } }
                PanelDivider()
                var sb by remember { mutableIntStateOf(pk.getInt("sortBy", 0)) }
                Column(Modifier.padding(16.dp, 10.dp)) { Text("Sort files inside an archive by", style = MaterialTheme.typography.labelLarge)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) { listOf("Name", "Largest", "Newest").forEachIndexed { i, n -> Chip(n, sb == i, { sb = i; pk.edit().putInt("sortBy", i).apply() }) } } }
                PanelDivider()
                var ff by remember { mutableStateOf(pk.getBoolean("foldersFirst", true)) }
                SwitchRow("Folders before files", ff, { ff = it; pk.edit().putBoolean("foldersFirst", it).apply() }, icon = WonderIcons.Folder, tint = Color(0xFFE39A12), help = "Inside an archive, folders are listed first and files after them, like most file managers do.")
                PanelDivider()
                var dl by remember { mutableIntStateOf(pk.getInt("defLevel", 1)) }
                Column(Modifier.padding(16.dp, 10.dp)) { Text("New archives start with", style = MaterialTheme.typography.labelLarge)
                    Row(Modifier.scrollRow(), horizontalArrangement = Arrangement.spacedBy(8.dp)) { listOf("None", "Fastest", "Normal", "Smallest").forEachIndexed { i, n -> Chip(n, dl == i, { dl = i; pk.edit().putInt("defLevel", i).apply() }) } } }
            }
        }) {
            toast.value = LocalToast.current
            Home(onOpen = { picker.launch(arrayOf("application/zip", "application/x-tar", "application/gzip", "application/java-archive", "application/vnd.android.package-archive", "application/octet-stream", "*/*")) },
                onCreate = { creating = true }, onRecent = { open(Uri.parse(it.uri), it) }, refresh = recentsShown)
            loading?.let { n -> WorkDialog("Opening $n", "Reading the list of files inside") }
        }
    }
}

@Composable
private fun Home(onOpen: () -> Unit, onCreate: () -> Unit, onRecent: (Recent) -> Unit, refresh: Int = 0) {
    val context = LocalContext.current
    val p = wonderPalette()
    var recents by remember(refresh) { mutableStateOf(context.recents()) }
    Page {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            BigAction("Open archive", "Browse and extract", WonderIcons.Unarchive, Color(0xFFE67E22), Modifier.weight(1f), onOpen)
            BigAction("Create archive", "ZIP, 7Z, TAR.GZ and more", WonderIcons.Archive, Color(0xFF1E7FE8), Modifier.weight(1f), onCreate)
        }
        if (recents.isNotEmpty()) Panel(title = "Recent archives", trailing = { TextButton(onClick = { context.prefs("packrat").edit().remove("recent").apply(); recents = emptyList() }) { Text("Clear") } }) {
            recents.forEachIndexed { i, r ->
                if (i > 0) PanelDivider()
                ListRow(r.name, subtitle = "Opened " + relativeTime(r.at), icon = WonderIcons.FolderZip, tint = Color(0xFFE67E22), chevron = true, onClick = { onRecent(r) })
            }
        } else Panel { EmptyState("No archives yet", "Open a ZIP from here, or tap one in Wayfinder.", modifier = Modifier.padding(0.dp)) }
        Panel(title = "Works with Wayfinder") {
            ListRow("Browse files in Wayfinder", subtitle = "Tap any archive there to open it here", icon = WonderIcons.FolderOpen, tint = Color(0xFF4A90E2), chevron = true, onClick = {
                context.packageManager.getLaunchIntentForPackage("dev.wonderdesk.wayfinder")?.let { context.launchSafely(it) {} }
                    ?: context.launchSafely(Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/thoroftroy/Wayfinder/releases"))) {}
            })
        }
        Text("Supports ZIP, JAR, APK, TAR, TAR.GZ and GZ. Extraction blocks unsafe paths, never fills the phone, stops on archives that expand suspiciously, and only replaces an existing file once the new one is complete.", style = MaterialTheme.typography.bodySmall, color = p.secondaryText)
    }
}

@Composable
private fun BigAction(title: String, sub: String, icon: ImageVector, tint: Color, modifier: Modifier, onClick: () -> Unit) {
    val p = wonderPalette()
    val shape = RoundedCornerShape(p.panelRadius + 4.dp)
    Column(modifier.clip(shape).background(androidx.compose.ui.graphics.Brush.verticalGradient(listOf(tint.lighten(.2f), tint, tint.darken(.12f)))).clickable(onClick = onClick).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Icon(icon, null, tint = Color.White, modifier = Modifier.size(36.dp))
        Column {
            Text(title, color = Color.White, style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold))
            Text(sub, color = Color.White.copy(alpha = .85f), style = MaterialTheme.typography.bodySmall)
        }
    }
}

/* ------------------------------------------------- archive view ---------------------------------------------- */

private fun treeToPath(uri: Uri): String? = runCatching {
    val id = DocumentsContract.getTreeDocumentId(uri)
    if (id.startsWith("primary:")) "/storage/emulated/0/" + id.removePrefix("primary:") else null
}.getOrNull()

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ArchiveScreen(a: Opened, onClose: () -> Unit) {
    val context = LocalContext.current
    val p = wonderPalette()
    val scope = rememberCoroutineScope()
    var dir by rememberSaveable { mutableStateOf("") }
    var selected by remember { mutableStateOf(setOf<String>()) }
    var progress by remember { mutableStateOf<String?>(null) }
    var part by remember { mutableStateOf<Float?>(null) }
    var done by remember { mutableStateOf<Pair<Int, Uri>?>(null) }
    var info by remember { mutableStateOf(false) }
    // Unpacking: a box for each thing in the archive (up to 14) and a stack that builds up as the files come out; then a burst.
    var outCount by remember { mutableIntStateOf(0) }
    val fileCount = remember(a) { a.entries.count { !it.dir } }
    SceneFeedScope()
    SideEffect { SceneFeed.count = fileCount.coerceAtMost(14); SceneFeed.active = progress != null }
    SceneMoodEffect(if (progress != null) SceneMood(energy = 2.4f, glyphs = listOf("▤", "▥", "▦", "↓"), level = if (fileCount > 0) (outCount.toFloat() / fileCount).coerceIn(0f, 1f) else null) else SceneMood())
    LaunchedEffect(done) { if (done != null) WonderMood.celebrate(listOf("▦", "✓", "✦")) }
    val toastRef = remember { mutableStateOf<(String) -> Unit>({}) }
    // Build the folder view: direct children of [dir], including folders implied by deeper paths.
    val children = remember(a, dir) {
        val prefix = if (dir.isEmpty()) "" else "$dir/"
        val map = LinkedHashMap<String, Entry>()
        a.entries.forEach { e ->
            val p0 = e.path.trimEnd('/')
            if (!p0.startsWith(prefix) || p0 == dir) return@forEach
            val rest = p0.removePrefix(prefix)
            val first = rest.substringBefore('/')
            val isDir = rest.contains('/') || e.dir
            val key = prefix + first
            if (isDir) { val old = map[key]; map[key] = Entry("$key/", (old?.size ?: 0) + if (e.dir) 0 else e.size, 0, maxOf(old?.time ?: 0, e.time), true) }
            else map[key] = e
        }
        val pk = context.prefs("packrat")
        val by: Comparator<Entry> = when (pk.getInt("sortBy", 0)) { 1 -> compareByDescending<Entry> { it.size }; 2 -> compareByDescending<Entry> { it.time }; else -> compareBy<Entry> { it.name.lowercase() } }
        if (pk.getBoolean("foldersFirst", true)) map.values.sortedWith(compareByDescending<Entry> { it.dir }.then(by)) else map.values.sortedWith(by)
    }
    var pendingOnly by remember { mutableStateOf<Set<String>?>(null) }
    val destPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { tree ->
        if (tree == null) return@rememberLauncherForActivityResult
        runCatching { context.contentResolver.takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION) }
        context.prefs("packrat").edit().putString("lastDest", tree.toString()).apply()
        val only = pendingOnly
        val count = a.entries.count { e -> !e.dir && (only == null || only.any { e.path == it || e.path.startsWith("$it/") }) }
        progress = "Extracting ${a.name} · Looking at what is in the folder you chose"; part = null
        scope.launch {
            val r = withContext(Dispatchers.IO) {
                runCatching {
                    val root = DocumentFile.fromTreeUri(context, tree)!!
                    val folderName = a.name.substringBeforeLast(".tar").substringBeforeLast('.')
                    val existed = only != null || root.findFile(folderName)?.isDirectory == true
                    val target = if (only == null) (root.findFile(folderName)?.takeIf { it.isDirectory } ?: root.createDirectory(folderName) ?: root) else root
                    try {
                        // Keeps going while you use other apps (Android would otherwise pause it).
                        WonderBusy.run(context.applicationContext, "Extracting ${a.name}") {
                            Archives.extract(context, a.uri, a.format, a.name, target, only) { n, path -> WonderBusy.update(context.applicationContext, "$n files"); scope.launch { progress = "Extracting ${a.name} · File $n" + (if (n <= count) " of $count" else "") + ": ${path.substringAfterLast('/')}"; part = if (n <= count) n.toFloat() / count else null; outCount = n } } to tree
                        }
                    } catch (t: Throwable) {
                        // Don't leave behind an empty folder made just for this extract.
                        if (!existed && target != root && target.listFiles().isEmpty()) target.delete()
                        throw t
                    }
                }
            }
            progress = null; selected = emptySet()
            r.onSuccess { done = it }.onFailure { toastRef.value(it.message ?: "Extraction failed") }
        }
    }
    fun preview(e: Entry) {
        progress = "Opening ${e.name} · Unpacking ${formatBytes(e.size)} to look at it"; part = null
        scope.launch {
            val f = withContext(Dispatchers.IO) {
                runCatching {
                    val dirF = File(context.cacheDir, "preview").apply { deleteRecursively(); mkdirs() }
                    val out = File(dirF, e.name)
                    out.outputStream().use { Archives.readOne(context, a.uri, a.format, a.name, e.path, it) }
                    out
                }
            }
            progress = null
            f.onSuccess { file ->
                val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", file)
                val mime = android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(file.extension.lowercase()) ?: "*/*"
                context.launchSafely(Intent.createChooser(Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), "Open ${e.name}")) { toastRef.value(it) }
            }.onFailure { toastRef.value(it.message ?: "Couldn't open that file") }
        }
    }
    val files = a.entries.filter { !it.dir }
    val total = files.sumOf { it.size.coerceAtLeast(0) }
    WonderApp(appName = "Packrat", about = ABOUT, title = if (selected.isNotEmpty()) "${selected.size} selected" else a.name, subtitle = if (selected.isEmpty()) "${a.format.label} · ${files.size} files · ${formatBytes(total)}" else null,
        onBack = { if (selected.isNotEmpty()) selected = emptySet() else if (dir.isNotEmpty()) dir = dir.substringBeforeLast('/', "") else onClose() },
        actions = {
            ToolbarButton(WonderIcons.Unarchive, if (selected.isEmpty()) "Extract all" else "Extract selected", { pendingOnly = selected.takeIf { it.isNotEmpty() }; destPicker.launch(null) })
            ToolbarButton(WonderIcons.Info, "Archive info", { info = true })
        },
        menu = listOf(
            WonderMenuItem("Test archive", WonderIcons.Verified) {
                progress = "Testing ${a.name} · Reading every file inside"; part = null
                scope.launch {
                    val r = withContext(Dispatchers.IO) { runCatching { Archives.test(context, a.uri, a.format, a.name) { n -> scope.launch { progress = "Testing ${a.name} · Read $n of ${a.entries.size} without errors"; part = n.toFloat() / a.entries.size.coerceAtLeast(1) } } } }
                    progress = null
                    toastRef.value(r.fold({ "All $it entries read without errors" }, { "Problem found: ${it.message}" }))
                }
            },
            WonderMenuItem("Share archive", WonderIcons.Share) { context.share(a.uri, "application/octet-stream") { toastRef.value(it) } },
            WonderMenuItem("Select everything here", WonderIcons.SelectAll) { selected = children.map { it.path.trimEnd('/') }.toSet() },
        )
    ) {
        toastRef.value = LocalToast.current
        Column(Modifier.fillMaxSize()) {
            if (dir.isNotEmpty()) Row(Modifier.fillMaxWidth().scrollRow().padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                val parts = listOf("") + dir.split('/').runningReduce { acc, s -> "$acc/$s" }
                parts.forEachIndexed { i, path ->
                    if (i > 0) Icon(WonderIcons.ChevronRight, null, tint = p.secondaryText, modifier = Modifier.size(18.dp))
                    Text(if (path.isEmpty()) a.name.substringBeforeLast('.') else path.substringAfterLast('/'), Modifier.clip(RoundedCornerShape(8.dp))
                        .background(if (path == dir) p.accent.copy(alpha = .14f) else Color.Transparent).clickable { dir = path }.padding(horizontal = 10.dp, vertical = 6.dp),
                        color = if (path == dir) p.accent else p.text, style = MaterialTheme.typography.labelLarge)
                }
            }
            LazyColumn(Modifier.fillMaxSize(), state = rememberTabTopList(), contentPadding = PaddingValues(16.dp)) {
                itemsIndexed(children, key = { j, e -> "${e.path}#$j" }) { i, e ->
                    val key = e.path.trimEnd('/')
                    val sel = key in selected
                    val (icon, tint) = when {
                        e.dir -> WonderIcons.Folder to Color(0xFF4A90E2)
                        e.name.substringAfterLast('.').lowercase() in setOf("jpg", "jpeg", "png", "gif", "webp") -> WonderIcons.Image to Color(0xFF2E9E44)
                        e.name.substringAfterLast('.').lowercase() in setOf("mp4", "mkv", "webm", "mov") -> WonderIcons.Movie to Color(0xFFE5483C)
                        e.name.substringAfterLast('.').lowercase() in setOf("mp3", "flac", "ogg", "m4a", "wav") -> WonderIcons.MusicNote to Color(0xFF8E44AD)
                        e.name.endsWith(".pdf", true) -> WonderIcons.PictureAsPdf to Color(0xFFD63031)
                        e.name.substringAfterLast('.').lowercase() in setOf("txt", "md", "json", "xml", "kt", "py", "html", "csv") -> WonderIcons.TextSnippet to Color(0xFF7A7F87)
                        else -> WonderIcons.InsertDriveFile to Color(0xFF95A5A6)
                    }
                    ListRow(e.name, Modifier.panelItem(i, children.size), selected = sel, icon = icon, tint = tint,
                        subtitle = if (e.dir) "Folder · ${formatBytes(e.size)}" else formatBytes(e.size) + (if (e.compressed in 1 until e.size) " → ${formatBytes(e.compressed)}" else "") +
                            (if (e.time > 0) " · " + DateUtils.formatDateTime(context, e.time, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_YEAR) else ""),
                        trailing = if (selected.isNotEmpty()) ({ Checkbox(sel, { on -> selected = if (on) selected + key else selected - key }) }) else null,
                        onLongClick = { selected = selected + key },
                        onClick = { when { selected.isNotEmpty() -> selected = if (sel) selected - key else selected + key; e.dir -> dir = key; else -> preview(e) } })
                }
            }
        }
    }
    progress?.let { msg -> WorkDialog(msg.substringBefore(" · "), msg.substringAfter(" · ", ""), part) }
    done?.let { (n, tree) ->
        WonderDialog(onDismissRequest = { done = null }, title = { Text("Extracted $n file${if (n == 1) "" else "s"}") }, text = { Text("Everything is in the folder you chose.") }, confirmButton = {
            val path = treeToPath(tree)
            TextButton(onClick = {
                done = null
                val i = Intent("dev.wonderdesk.wayfinder.SHOW").setPackage("dev.wonderdesk.wayfinder").putExtra("path", path ?: "/storage/emulated/0")
                context.launchSafely(i) { toastRef.value("Install Wayfinder to browse the files") }
            }) { Text("Show in Wayfinder") }
        }, dismissButton = { TextButton(onClick = { done = null }) { Text("Done") } })
    }
    if (info) WonderDialog(onDismissRequest = { info = false }, title = { Text(a.name) }, text = {
        val ratio = if (total > 0 && a.bytes > 0) 100 - (a.bytes * 100 / total) else 0
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf("Format" to a.format.label, "Files" to "%,d".format(files.size), "Folders" to "%,d".format(a.entries.count { it.dir }.coerceAtLeast(children.count { it.dir })),
                "Archive size" to if (a.bytes > 0) formatBytes(a.bytes) else "Unknown", "Unpacked size" to formatBytes(total), "Space saved" to if (ratio > 0) "$ratio%" else "n/a",
                "Largest file" to (files.maxByOrNull { it.size }?.let { "${it.name} (${formatBytes(it.size)})" } ?: "n/a")).forEach { (k, v) ->
                Row { Text(k, Modifier.width(120.dp), color = p.secondaryText); Text(v) }
            }
        }
    }, confirmButton = { TextButton(onClick = { info = false }) { Text("Done") } })
}

/* ---------------------------------------------------- create ------------------------------------------------- */

private fun kinds0(k: String) = when (k) { "7z" -> "7Z"; "tgz" -> "TAR.GZ"; "txz" -> "TAR.XZ"; "tar" -> "TAR"; else -> "ZIP" }

@Composable
private fun CreateScreen(onClose: () -> Unit) {
    val context = LocalContext.current
    val p = wonderPalette()
    val scope = rememberCoroutineScope()
    val sources = remember { mutableStateListOf<DocumentFile>() }
    val ctxLevel = LocalContext.current
    var level by rememberSaveable { mutableIntStateOf(ctxLevel.prefs("packrat").getInt("defLevel", 1)) }
    var kind by rememberSaveable { mutableStateOf("zip") }
    var password by rememberSaveable { mutableStateOf("") }
    var name by rememberSaveable { mutableStateOf("Archive") }
    var progress by remember { mutableStateOf<String?>(null) }
    // Packing: a box drifts in the scene for each thing you add, and they hurry while the archive is written, flashing with each file packed.
    SceneMoodEffect(if (progress != null) SceneMood(energy = 2.4f, glyphs = listOf("▦", "+", "▤", "↑")) else SceneMood(glyphs = listOf("▦", "+", "•")))
    SceneFeedScope()
    SideEffect { SceneFeed.count = sources.size.coerceAtMost(14); SceneFeed.active = progress != null }
    val toastRef = remember { mutableStateOf<(String) -> Unit>({}) }
    val files = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { list -> list.mapNotNull { DocumentFile.fromSingleUri(context, it) }.forEach { if (sources.none { s -> s.uri == it.uri }) sources += it } }
    val folder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { t -> t?.let { DocumentFile.fromTreeUri(context, it) }?.let { sources += it; if (name == "Archive") name = it.name ?: name } }
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { out ->
        if (out == null) return@rememberLauncherForActivityResult
        progress = "Making ${context.displayName(out)} · Looking through the folders you added"
        scope.launch {
            val r = withContext(Dispatchers.IO) { runCatching { WonderBusy.run(context.applicationContext, "Making ${context.displayName(out)}") { Archives.createAs(context, sources.toList(), out, Archives.Spec(kind, if (kind == "zip") listOf(0, 1, 6, 9)[level] else listOf(1, 1, 6, 9)[level], if (kind == "zip") password else "")) { n, path -> SceneFeed.beat(); WonderBusy.update(context.applicationContext, "$n files packed"); scope.launch { progress = "Making ${context.displayName(out)} · File $n: ${path.substringAfterLast('/')}" } } } } }
            progress = null
            r.onSuccess { toastRef.value("Archive saved"); context.addRecent(Recent(out.toString(), context.displayName(out), System.currentTimeMillis())); onClose() }
                .onFailure { android.util.Log.e("PackratCreate", "create failed", it); toastRef.value(it.message ?: "Couldn't create the archive") }
        }
    }
    WonderApp(appName = "Packrat", about = ABOUT, title = "Create archive", onBack = onClose) {
        toastRef.value = LocalToast.current
        Page {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                WButton("Add files", { files.launch(arrayOf("*/*")) }, Modifier.weight(1f), icon = WonderIcons.NoteAdd)
                WButton("Add folder", { folder.launch(null) }, Modifier.weight(1f), icon = WonderIcons.CreateNewFolder)
            }
            if (sources.isEmpty()) Panel { EmptyState("Nothing added yet", "Add files or a whole folder to pack them into one ZIP.", icon = WonderIcons.Archive) }
            else Panel(title = "${sources.size} item${if (sources.size == 1) "" else "s"}") {
                sources.forEachIndexed { i, d ->
                    if (i > 0) PanelDivider()
                    ListRow(d.name ?: "Item", subtitle = if (d.isDirectory) "Folder" else formatBytes(d.length()), icon = if (d.isDirectory) WonderIcons.Folder else WonderIcons.InsertDriveFile,
                        tint = if (d.isDirectory) Color(0xFF4A90E2) else Color(0xFF95A5A6), trailing = { IconButton(onClick = { sources.removeAt(i) }) { Icon(WonderIcons.Close, "Remove", tint = p.secondaryText) } })
                }
            }
            Panel(title = "Options") {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Field(name, { name = it }, "Archive name")
                    Text("Format", style = MaterialTheme.typography.titleSmall)
                    val kinds = listOf("zip" to "ZIP", "7z" to "7Z", "tgz" to "TAR.GZ", "txz" to "TAR.XZ", "tar" to "TAR")
                    Segmented(kinds.map { it.second }, kinds.indexOfFirst { it.first == kind }.coerceAtLeast(0)) { kind = kinds[it].first; if (kind != "zip") password = "" }
                    Text(when (kind) {
                        "7z" -> "7Z: the smallest result for most files, using LZMA2. Opens everywhere with 7-Zip; slower to pack."
                        "tgz" -> "TAR.GZ: the standard on Linux and servers. Good size, very fast, and keeps file permissions and long names."
                        "txz" -> "TAR.XZ: like TAR.GZ but smaller, because it uses LZMA. Slower to pack, great for backups."
                        "tar" -> "TAR: just bundles files together without shrinking them. Pick it for files that are already compressed."
                        else -> "ZIP: opens on every phone and computer without extra software. Can be protected with a password."
                    }, style = MaterialTheme.typography.bodySmall, color = p.secondaryText)
                    Text("Compression", style = MaterialTheme.typography.titleSmall)
                    if (kind == "zip") Segmented(listOf("None", "Fastest", "Normal", "Smallest"), level) { level = it } else Segmented(listOf("Fastest", "Fast", "Normal", "Smallest"), level) { level = it }
                    if (kind == "zip") Field(password, { password = it }, "Password (optional, AES-256)")
                }
            }
            WButton("Create ${kinds0(kind)}", { save.launch(name.removeSuffix(".zip").removeSuffix(".7z").removeSuffix(".tar.gz").removeSuffix(".tar.xz").removeSuffix(".tar") + Archives.Spec(kind, 0).ext) }, Modifier.fillMaxWidth(), icon = WonderIcons.Archive, kind = ButtonKind.Primary, enabled = sources.isNotEmpty())
        }
    }
    progress?.let { msg -> WorkDialog(msg.substringBefore(" · "), msg.substringAfter(" · ", "")) }
}
