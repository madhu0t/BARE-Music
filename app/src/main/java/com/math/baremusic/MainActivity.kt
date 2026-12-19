package com.math.baremusic

import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    private lateinit var store: Store
    private var controllerFuture: ListenableFuture<MediaController>? = null

    private var controller by mutableStateOf<MediaController?>(null)
    private var playlists by mutableStateOf(listOf<Playlist>())
    private var currentId by mutableStateOf(0L)
    private var playingId by mutableStateOf(-1L)
    private var isPlaying by mutableStateOf(false)
    private var playingIndex by mutableStateOf(-1)
    private var nowTitle by mutableStateOf("")
    private var repeatMode by mutableStateOf(Player.REPEAT_MODE_OFF)

    private val pickFiles =
        registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
            if (uris.isNotEmpty()) addFiles(uris)
        }
    private val pickFolder =
        registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
            if (uri != null) addFolder(uri)
        }

    private val listener = object : Player.Listener {
        override fun onEvents(player: Player, events: Player.Events) = syncFrom(player)
        override fun onPlayerError(error: PlaybackException) {
            toast("Can't play this song. The file may have been moved or deleted.")
        }
    }

    // ---------- lifecycle ----------

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        store = Store(this)
        playlists = store.loadPlaylists()
        if (playlists.isEmpty()) {
            playlists = listOf(Playlist(System.currentTimeMillis(), "My Songs", emptyList()))
            store.savePlaylists(playlists)
        }
        currentId = store.currentId.takeIf { id -> playlists.any { it.id == id } } ?: playlists.first().id
        playingId = store.playingId
        repeatMode = store.repeatMode
        setContent { AppTheme { App() } }
    }

    override fun onStart() {
        super.onStart()
        val token = SessionToken(this, ComponentName(this, PlaybackService::class.java))
        val future = MediaController.Builder(this, token).buildAsync()
        controllerFuture = future
        future.addListener({
            val c = (try { future.get() } catch (e: Exception) { null }) ?: return@addListener
            c.addListener(listener)
            c.repeatMode = repeatMode
            if (c.mediaItemCount == 0) setPlaying(-1L)
            controller = c
            syncFrom(c)
        }, ContextCompat.getMainExecutor(this))
    }

    override fun onStop() {
        controller?.removeListener(listener)
        controllerFuture?.let { MediaController.releaseFuture(it) }
        controllerFuture = null
        controller = null
        super.onStop()
    }

    private fun syncFrom(p: Player) {
        isPlaying = p.isPlaying
        playingIndex = if (p.mediaItemCount > 0) p.currentMediaItemIndex else -1
        nowTitle = p.mediaMetadata.title?.toString() ?: ""
    }

    // ---------- playlist data ----------

    private val current: Playlist
        get() = playlists.firstOrNull { it.id == currentId } ?: playlists.first()

    private val currentIsPlaying get() = playingId == current.id && (controller?.mediaItemCount ?: 0) > 0

    private fun setPlaying(id: Long) {
        playingId = id
        store.playingId = id
    }

    private fun updateCurrent(transform: (List<Song>) -> List<Song>) {
        val id = current.id
        playlists = playlists.map { if (it.id == id) it.copy(songs = transform(it.songs)) else it }
        store.savePlaylists(playlists)
    }

    private fun toItem(s: Song): MediaItem = MediaItem.Builder()
        .setMediaId(s.uri)
        .setUri(s.uri)
        .setRequestMetadata(MediaItem.RequestMetadata.Builder().setMediaUri(Uri.parse(s.uri)).build())
        .setMediaMetadata(MediaMetadata.Builder().setTitle(s.title).build())
        .build()

    private fun appendSongs(songs: List<Song>) {
        if (songs.isEmpty()) return
        val wasPlayingHere = currentIsPlaying
        updateCurrent { it + songs }
        if (wasPlayingHere) controller?.addMediaItems(songs.map(::toItem))
        toast(if (songs.size == 1) "Added 1 song" else "Added ${songs.size} songs")
    }

    private fun keepAccess(uri: Uri) {
        try {
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (_: Exception) { }
    }

    private fun addFiles(uris: List<Uri>) {
        uris.forEach(::keepAccess)
        appendSongs(uris.map { Song(it.toString(), nameOf(it)) })
    }

    private fun addFolder(tree: Uri) {
        keepAccess(tree)
        Thread {
            val found = mutableListOf<Song>()
            try {
                walk(tree, DocumentsContract.getTreeDocumentId(tree), 0, found)
            } catch (_: Exception) { }
            found.sortBy { it.title.lowercase() }
            runOnUiThread {
                if (found.isEmpty()) toast("No music files found in that folder")
                else appendSongs(found)
            }
        }.start()
    }

    private fun walk(tree: Uri, docId: String, depth: Int, out: MutableList<Song>) {
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, docId)
        val cols = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE
        )
        contentResolver.query(children, cols, null, null, null)?.use { c ->
            while (c.moveToNext()) {
                val id = c.getString(0) ?: continue
                val name = c.getString(1) ?: ""
                val mime = c.getString(2) ?: ""
                if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                    if (depth < 4) walk(tree, id, depth + 1, out)
                } else if (mime.startsWith("audio/") || name.lowercase().endsWith(".mp3")) {
                    out += Song(DocumentsContract.buildDocumentUriUsingTree(tree, id).toString(), cleanName(name))
                }
            }
        }
    }

    private fun nameOf(uri: Uri): String {
        var name: String? = null
        try {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                if (it.moveToFirst()) name = it.getString(0)
            }
        } catch (_: Exception) { }
        return cleanName(name ?: uri.lastPathSegment ?: "Song")
    }

    private fun cleanName(n: String) = n.substringAfterLast('/').substringBeforeLast('.')

    private fun move(i: Int, dir: Int) {
        val j = i + dir
        val size = current.songs.size
        if (j < 0 || j >= size) return
        val wasPlayingHere = currentIsPlaying
        updateCurrent { list -> list.toMutableList().also { val t = it[i]; it[i] = it[j]; it[j] = t } }
        if (wasPlayingHere) controller?.moveMediaItem(i, j)
    }

    private fun removeAt(i: Int): Song? {
        val song = current.songs.getOrNull(i) ?: return null
        val wasPlayingHere = currentIsPlaying
        updateCurrent { list -> list.toMutableList().also { it.removeAt(i) } }
        if (wasPlayingHere) controller?.removeMediaItem(i)
        return song
    }

    private fun insertAt(i: Int, song: Song) {
        val wasPlayingHere = currentIsPlaying
        val at = i.coerceIn(0, current.songs.size)
        updateCurrent { list -> list.toMutableList().also { it.add(at, song) } }
        if (wasPlayingHere) controller?.addMediaItem(at, toItem(song))
    }

    // ---------- playback ----------

    private fun playAt(i: Int) {
        val c = controller ?: return
        val songs = current.songs
        if (i !in songs.indices) return
        c.setMediaItems(songs.map(::toItem), i, 0L)
        c.prepare()
        c.play()
        setPlaying(current.id)
    }

    private fun playPause() {
        val c = controller ?: return
        when {
            c.mediaItemCount == 0 -> if (current.songs.isNotEmpty()) playAt(0)
            c.isPlaying -> c.pause()
            else -> {
                if (c.playbackState == Player.STATE_ENDED) c.seekToDefaultPosition(0)
                if (c.playbackState == Player.STATE_IDLE) c.prepare()
                c.play()
            }
        }
    }

    private fun cycleRepeat() {
        val next = when (repeatMode) {
            Player.REPEAT_MODE_OFF -> Player.REPEAT_MODE_ALL
            Player.REPEAT_MODE_ALL -> Player.REPEAT_MODE_ONE
            else -> Player.REPEAT_MODE_OFF
        }
        repeatMode = next
        store.repeatMode = next
        controller?.repeatMode = next
        toast(
            when (next) {
                Player.REPEAT_MODE_ALL -> "Repeat whole playlist"
                Player.REPEAT_MODE_ONE -> "Repeat this song"
                else -> "Repeat off"
            }
        )
    }

    // ---------- playlists ----------

    private fun newPlaylist(name: String) {
        val p = Playlist(System.currentTimeMillis(), name, emptyList())
        playlists = playlists + p
        store.savePlaylists(playlists)
        switchTo(p.id)
    }

    private fun renameCurrent(name: String) {
        val id = current.id
        playlists = playlists.map { if (it.id == id) it.copy(name = name) else it }
        store.savePlaylists(playlists)
    }

    private fun deleteCurrent() {
        if (playlists.size <= 1) return
        val id = current.id
        if (playingId == id) {
            controller?.stop()
            controller?.clearMediaItems()
            setPlaying(-1L)
        }
        playlists = playlists.filter { it.id != id }
        store.savePlaylists(playlists)
        switchTo(playlists.first().id)
    }

    private fun switchTo(id: Long) {
        currentId = id
        store.currentId = id
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    // ---------- UI ----------

    @Composable
    private fun App() {
        val snackbar = remember { SnackbarHostState() }
        val scope = rememberCoroutineScope()
        var showLists by remember { mutableStateOf(false) }
        var nameDialog by remember { mutableStateOf<String?>(null) } // "new" or "rename"
        var confirmDelete by remember { mutableStateOf(false) }
        val pl = current
        val showHighlight = playingId == pl.id

        Scaffold(snackbarHost = { SnackbarHost(snackbar) }) { pad ->
            Column(Modifier.fillMaxSize().padding(pad)) {

                // Playlist name (tap to switch / create / rename)
                Surface(
                    onClick = { showLists = true },
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    shape = MaterialTheme.shapes.large,
                    modifier = Modifier.fillMaxWidth().padding(12.dp, 8.dp)
                ) {
                    Row(Modifier.padding(16.dp, 12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("Playlist", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Text(pl.name, fontSize = 22.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        Text("${pl.songs.size} songs", fontSize = 14.sp)
                        Icon(Icons.Default.ArrowDropDown, contentDescription = "Change playlist", Modifier.size(36.dp))
                    }
                }

                // Add buttons
                Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = { pickFiles.launch(arrayOf("audio/*")) },
                        modifier = Modifier.weight(1f).height(56.dp)
                    ) {
                        Icon(Icons.Default.Add, null)
                        Spacer(Modifier.width(6.dp))
                        Text("Add songs", fontSize = 17.sp)
                    }
                    OutlinedButton(
                        onClick = { pickFolder.launch(null) },
                        modifier = Modifier.weight(1f).height(56.dp)
                    ) {
                        Icon(PlayerIcons.Folder, null)
                        Spacer(Modifier.width(6.dp))
                        Text("Add folder", fontSize = 17.sp)
                    }
                }

                Spacer(Modifier.height(8.dp))

                // Song list
                if (pl.songs.isEmpty()) {
                    Box(Modifier.weight(1f).fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) {
                        Text(
                            "No songs yet.\n\nTap \"Add songs\" to pick MP3 files,\nor \"Add folder\" to add a whole folder.",
                            textAlign = TextAlign.Center, fontSize = 18.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                } else {
                    val listState = rememberLazyListState()
                    LazyColumn(Modifier.weight(1f), state = listState) {
                        itemsIndexed(pl.songs) { i, song ->
                            SongRow(
                                index = i,
                                song = song,
                                active = showHighlight && i == playingIndex,
                                isFirst = i == 0,
                                isLast = i == pl.songs.lastIndex,
                                onPlay = { playAt(i) },
                                onUp = { move(i, -1) },
                                onDown = { move(i, 1) },
                                onRemove = {
                                    val listId = pl.id
                                    val removed = removeAt(i)
                                    if (removed != null) scope.launch {
                                        snackbar.currentSnackbarData?.dismiss()
                                        val r = snackbar.showSnackbar("Removed \"${removed.title}\"", "Undo", duration = SnackbarDuration.Short)
                                        if (r == SnackbarResult.ActionPerformed && currentId == listId) insertAt(i, removed)
                                    }
                                }
                            )
                            HorizontalDivider()
                        }
                    }
                }

                PlayerBar()
            }
        }

        if (showLists) {
            AlertDialog(
                onDismissRequest = { showLists = false },
                title = { Text("Playlists") },
                text = {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        playlists.forEach { p ->
                            val selected = p.id == pl.id
                            Row(
                                Modifier.fillMaxWidth()
                                    .clickable { switchTo(p.id); showLists = false }
                                    .padding(vertical = 14.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    p.name, Modifier.weight(1f), fontSize = 18.sp,
                                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal
                                )
                                Text("${p.songs.size}", fontSize = 14.sp)
                                if (selected) Icon(Icons.Default.Check, null, Modifier.padding(start = 8.dp))
                            }
                            HorizontalDivider()
                        }
                        Spacer(Modifier.height(12.dp))
                        TextButton(onClick = { showLists = false; nameDialog = "new" }) {
                            Icon(Icons.Default.Add, null); Spacer(Modifier.width(8.dp)); Text("New playlist", fontSize = 16.sp)
                        }
                        TextButton(onClick = { showLists = false; nameDialog = "rename" }) {
                            Icon(Icons.Default.Edit, null); Spacer(Modifier.width(8.dp)); Text("Rename \"${pl.name}\"", fontSize = 16.sp)
                        }
                        if (playlists.size > 1) {
                            TextButton(onClick = { showLists = false; confirmDelete = true }) {
                                Icon(Icons.Default.Delete, null); Spacer(Modifier.width(8.dp)); Text("Delete \"${pl.name}\"", fontSize = 16.sp)
                            }
                        }
                    }
                },
                confirmButton = { TextButton(onClick = { showLists = false }) { Text("Close") } }
            )
        }

        nameDialog?.let { mode ->
            var text by remember(mode) { mutableStateOf(if (mode == "rename") pl.name else "") }
            AlertDialog(
                onDismissRequest = { nameDialog = null },
                title = { Text(if (mode == "new") "New playlist" else "Rename playlist") },
                text = {
                    OutlinedTextField(
                        value = text, onValueChange = { text = it },
                        singleLine = true, label = { Text("Name") }
                    )
                },
                confirmButton = {
                    TextButton(onClick = {
                        val n = text.trim().ifEmpty { "Playlist ${playlists.size + 1}" }
                        if (mode == "new") newPlaylist(n) else renameCurrent(n)
                        nameDialog = null
                    }) { Text("OK") }
                },
                dismissButton = { TextButton(onClick = { nameDialog = null }) { Text("Cancel") } }
            )
        }

        if (confirmDelete) {
            AlertDialog(
                onDismissRequest = { confirmDelete = false },
                title = { Text("Delete \"${pl.name}\"?") },
                text = { Text("Only the playlist is deleted. Your music files stay on the phone.") },
                confirmButton = { TextButton(onClick = { deleteCurrent(); confirmDelete = false }) { Text("Delete") } },
                dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("Cancel") } }
            )
        }
    }

    @Composable
    private fun SongRow(
        index: Int, song: Song, active: Boolean, isFirst: Boolean, isLast: Boolean,
        onPlay: () -> Unit, onUp: () -> Unit, onDown: () -> Unit, onRemove: () -> Unit
    ) {
        val bg = if (active) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface
        Row(
            Modifier.fillMaxWidth().background(bg).clickable(onClick = onPlay).padding(start = 12.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (active) Icon(Icons.Default.PlayArrow, null, Modifier.width(32.dp), tint = MaterialTheme.colorScheme.primary)
            else Text("${index + 1}", Modifier.width(32.dp), fontSize = 14.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(
                song.title, Modifier.weight(1f), fontSize = 17.sp, maxLines = 2, overflow = TextOverflow.Ellipsis,
                fontWeight = if (active) FontWeight.Bold else FontWeight.Normal
            )
            IconButton(onClick = onUp, enabled = !isFirst) { Icon(Icons.Default.KeyboardArrowUp, "Move up") }
            IconButton(onClick = onDown, enabled = !isLast) { Icon(Icons.Default.KeyboardArrowDown, "Move down") }
            IconButton(onClick = onRemove) { Icon(Icons.Default.Close, "Remove from playlist") }
        }
    }

    @Composable
    private fun PlayerBar() {
        var pos by remember { mutableStateOf(0L) }
        var dur by remember { mutableStateOf(0L) }
        var dragging by remember { mutableStateOf<Float?>(null) }
        LaunchedEffect(Unit) {
            while (true) {
                val c = controller
                pos = c?.currentPosition ?: 0L
                dur = c?.duration?.takeIf { it > 0 } ?: 0L
                delay(400)
            }
        }
        Surface(tonalElevation = 4.dp, shadowElevation = 8.dp) {
            Column(Modifier.fillMaxWidth().padding(16.dp, 10.dp)) {
                Text(
                    nowTitle.ifEmpty { "Tap a song to play" }, fontSize = 17.sp, fontWeight = FontWeight.SemiBold,
                    maxLines = 1, overflow = TextOverflow.Ellipsis
                )
                Slider(
                    value = (dragging ?: pos.toFloat()).coerceIn(0f, maxOf(dur.toFloat(), 1f)),
                    onValueChange = { dragging = it },
                    onValueChangeFinished = {
                        dragging?.let { controller?.seekTo(it.toLong()) }
                        dragging = null
                    },
                    valueRange = 0f..maxOf(dur.toFloat(), 1f),
                    enabled = dur > 0
                )
                Row(Modifier.fillMaxWidth()) {
                    Text(fmt(dragging?.toLong() ?: pos), fontSize = 12.sp)
                    Spacer(Modifier.weight(1f))
                    Text(fmt(dur), fontSize = 12.sp)
                }
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceEvenly,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    RepeatButton()
                    BigIcon(PlayerIcons.Prev, "Previous", 56) { controller?.seekToPrevious() }
                    FilledIconButton(onClick = { playPause() }, modifier = Modifier.size(76.dp), shape = CircleShape) {
                        Icon(
                            if (isPlaying) PlayerIcons.Pause else Icons.Default.PlayArrow,
                            if (isPlaying) "Pause" else "Play", Modifier.size(44.dp)
                        )
                    }
                    BigIcon(PlayerIcons.Next, "Next", 56) { controller?.seekToNextMediaItem() }
                    Spacer(Modifier.width(56.dp)) // keeps play button centred
                }
            }
        }
    }

    @Composable
    private fun RepeatButton() {
        val on = repeatMode != Player.REPEAT_MODE_OFF
        val label = when (repeatMode) {
            Player.REPEAT_MODE_ALL -> "All"
            Player.REPEAT_MODE_ONE -> "One"
            else -> "Off"
        }
        val tint = if (on) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
        Column(
            Modifier.width(56.dp).clickable { cycleRepeat() }.padding(vertical = 4.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Icon(
                if (repeatMode == Player.REPEAT_MODE_ONE) PlayerIcons.RepeatOne else PlayerIcons.Repeat,
                "Repeat: $label", Modifier.size(30.dp), tint = tint
            )
            Text("Repeat\n$label", fontSize = 11.sp, color = tint, textAlign = TextAlign.Center, lineHeight = 12.sp)
        }
    }

    @Composable
    private fun BigIcon(icon: ImageVector, desc: String, size: Int, onClick: () -> Unit) {
        IconButton(onClick = onClick, modifier = Modifier.size(size.dp)) {
            Icon(icon, desc, Modifier.size((size * 0.7f).dp))
        }
    }

    private fun fmt(ms: Long): String {
        val s = ms / 1000
        return "%d:%02d".format(s / 60, s % 60)
    }
}

@Composable
private fun AppTheme(content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    val ctx = LocalContext.current
    val scheme = when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ->
            if (dark) dynamicDarkColorScheme(ctx) else dynamicLightColorScheme(ctx)
        dark -> darkColorScheme()
        else -> lightColorScheme()
    }
    MaterialTheme(colorScheme = scheme, content = content)
}
