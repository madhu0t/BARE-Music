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
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.activity.SystemBarStyle
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.background
import androidx.compose.foundation.Image
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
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
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
        )
        if (Build.VERSION.SDK_INT >= 29) window.isNavigationBarContrastEnforced = false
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
            syncQueue()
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
        syncQueue()
    }

    /**
     * Makes the player's queue match the playing playlist exactly, without interrupting
     * the song that is playing. Runs after every edit and whenever the app reconnects to
     * the player (edits made while the file picker was open used to be lost).
     */
    private fun syncQueue() {
        val c = controller ?: return
        if (c.mediaItemCount == 0) return
        val songs = playlists.firstOrNull { it.id == playingId }?.songs ?: return
        val target = songs.map { it.uri }
        val now = (0 until c.mediaItemCount).map { c.getMediaItemAt(it).mediaId }
        if (now == target) return

        if (target.isEmpty()) {
            c.stop(); c.clearMediaItems(); setPlaying(-1L); return
        }
        val cur = c.currentMediaItemIndex
        val curId = c.getMediaItemAt(cur).mediaId
        // where does the playing song sit in the edited list? (nearest match if added twice)
        val k = target.indices.filter { target[it] == curId }.minByOrNull { kotlin.math.abs(it - cur) }
        if (k == null) {
            // the playing song was removed: continue from the song now in its place
            val wasPlaying = c.playWhenReady
            c.setMediaItems(songs.map(::toItem), cur.coerceAtMost(songs.lastIndex), 0L)
            c.prepare()
            c.playWhenReady = wasPlaying
            return
        }
        if (cur + 1 < c.mediaItemCount) c.removeMediaItems(cur + 1, c.mediaItemCount)
        if (cur > 0) c.removeMediaItems(0, cur)
        if (k > 0) c.addMediaItems(0, songs.subList(0, k).map(::toItem))
        if (k < songs.lastIndex) c.addMediaItems(songs.subList(k + 1, songs.size).map(::toItem))
    }

    private fun toItem(s: Song): MediaItem = MediaItem.Builder()
        .setMediaId(s.uri)
        .setUri(s.uri)
        .setRequestMetadata(MediaItem.RequestMetadata.Builder().setMediaUri(Uri.parse(s.uri)).build())
        .setMediaMetadata(MediaMetadata.Builder().setTitle(s.title).build())
        .build()

    private fun appendSongs(songs: List<Song>) {
        if (songs.isEmpty()) return
        updateCurrent { it + songs }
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
        updateCurrent { list -> list.toMutableList().also { val t = it[i]; it[i] = it[j]; it[j] = t } }
    }

    private fun removeAt(i: Int): Song? {
        val song = current.songs.getOrNull(i) ?: return null
        updateCurrent { list -> list.toMutableList().also { it.removeAt(i) } }
        return song
    }

    private fun insertAt(i: Int, song: Song) {
        val at = i.coerceIn(0, current.songs.size)
        updateCurrent { list -> list.toMutableList().also { it.add(at, song) } }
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

    private var infoMsg by mutableStateOf<Pair<Long, String>?>(null)
    private fun toast(msg: String) { infoMsg = System.nanoTime() to msg }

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

        val topInset = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
        LaunchedEffect(infoMsg) {
            infoMsg?.let {
                snackbar.currentSnackbarData?.dismiss()
                snackbar.showSnackbar(it.second, duration = SnackbarDuration.Short)
            }
        }

        Scaffold(
            containerColor = MaterialTheme.colorScheme.background,
            contentWindowInsets = WindowInsets(0, 0, 0, 0)
        ) { pad ->
          Box(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize().padding(pad)) {

                // ---- Full-width Baare banner (runs up behind the status bar, like the player at the bottom) ----
                Image(
                    painter = painterResource(R.drawable.baare_banner),
                    contentDescription = "Baare Adda",
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(topInset + 132.dp)
                        .shadow(16.dp, RoundedCornerShape(bottomStart = 28.dp, bottomEnd = 28.dp))
                        .clip(RoundedCornerShape(bottomStart = 28.dp, bottomEnd = 28.dp))
                )
                Spacer(Modifier.height(6.dp))

                // ---- Header: playlist name (tap to switch / create / rename) ----
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(start = 12.dp, end = 16.dp, top = 4.dp, bottom = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(
                        Modifier.weight(1f)
                            .clip(RoundedCornerShape(20.dp))
                            .clickable { showLists = true }
                            .padding(horizontal = 10.dp, vertical = 10.dp)
                    ) {
                        Text(
                            "PLAYLIST", fontSize = 12.sp, letterSpacing = 1.5.sp,
                            fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.primary
                        )
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                pl.name, fontSize = 30.sp, fontWeight = FontWeight.ExtraBold,
                                maxLines = 1, overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false)
                            )
                            Icon(Icons.Default.KeyboardArrowDown, "Change playlist", Modifier.size(30.dp))
                        }
                        Text(
                            songCount(pl.songs.size), fontSize = 14.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                // ---- Add buttons ----
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    PillButton("Add songs", Icons.Default.Add, filled = true, modifier = Modifier.weight(1f)) {
                        pickFiles.launch(arrayOf("audio/*"))
                    }
                    PillButton("Add folder", PlayerIcons.Folder, filled = false, modifier = Modifier.weight(1f)) {
                        pickFolder.launch(null)
                    }
                }

                // ---- Song list ----
                if (pl.songs.isEmpty()) {
                    Box(Modifier.weight(1f).fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) {
                        Text(
                            "No songs yet.\n\nTap \"Add songs\" to pick MP3 files,\nor \"Add folder\" to add a whole folder.",
                            textAlign = TextAlign.Center, fontSize = 17.sp, lineHeight = 24.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                } else {
                    LazyColumn(
                        Modifier.weight(1f),
                        state = rememberLazyListState(),
                        contentPadding = PaddingValues(start = 12.dp, end = 12.dp, top = 6.dp, bottom = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        itemsIndexed(pl.songs) { i, song ->
                            SongRow(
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
                        }
                    }
                }

                PlayerBar()
            }
            // Messages appear at the top, never over the player controls
            SnackbarHost(
                snackbar,
                Modifier.align(Alignment.TopCenter).padding(top = topInset + 4.dp)
            ) { data ->
                Snackbar(data, shape = RoundedCornerShape(16.dp))
            }
          }
        }

        if (showLists) {
            AlertDialog(
                onDismissRequest = { showLists = false },
                shape = RoundedCornerShape(28.dp),
                title = { Text("Playlists", fontWeight = FontWeight.Bold) },
                text = {
                    Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        playlists.forEach { p ->
                            val selected = p.id == pl.id
                            Row(
                                Modifier.fillMaxWidth()
                                    .clip(RoundedCornerShape(16.dp))
                                    .background(
                                        if (selected) MaterialTheme.colorScheme.primaryContainer
                                        else MaterialTheme.colorScheme.surfaceVariant
                                    )
                                    .clickable { switchTo(p.id); showLists = false }
                                    .padding(horizontal = 14.dp, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Artwork(p.name, 40.dp)
                                Spacer(Modifier.width(12.dp))
                                Column(Modifier.weight(1f)) {
                                    Text(p.name, fontSize = 17.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text(songCount(p.songs.size), fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                if (selected) Icon(Icons.Default.Check, null, tint = MaterialTheme.colorScheme.primary)
                            }
                        }
                        Spacer(Modifier.height(6.dp))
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
                shape = RoundedCornerShape(28.dp),
                title = { Text(if (mode == "new") "New playlist" else "Rename playlist") },
                text = {
                    OutlinedTextField(
                        value = text, onValueChange = { text = it },
                        singleLine = true, label = { Text("Name") }, shape = RoundedCornerShape(14.dp)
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
                shape = RoundedCornerShape(28.dp),
                title = { Text("Delete \"${pl.name}\"?") },
                text = { Text("Only the playlist is deleted. Your music files stay on the phone.") },
                confirmButton = { TextButton(onClick = { deleteCurrent(); confirmDelete = false }) { Text("Delete") } },
                dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("Cancel") } }
            )
        }
    }

    private fun songCount(n: Int) = if (n == 1) "1 song" else "$n songs"

    @Composable
    private fun PillButton(text: String, icon: ImageVector, filled: Boolean, modifier: Modifier, onClick: () -> Unit) {
        val cs = MaterialTheme.colorScheme
        Surface(
            onClick = onClick,
            shape = CircleShape,
            color = if (filled) Color.Transparent else cs.surfaceVariant,
            modifier = modifier.height(50.dp)
        ) {
            Row(
                Modifier.fillMaxSize().then(if (filled) Modifier.background(accentBrush()) else Modifier),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically
            ) {
                val c = if (filled) Color.White else cs.onSurface
                Icon(icon, null, tint = c, modifier = Modifier.size(22.dp))
                Spacer(Modifier.width(8.dp))
                Text(text, color = c, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
            }
        }
    }

    @Composable
    private fun SongRow(
        song: Song, active: Boolean, isFirst: Boolean, isLast: Boolean,
        onPlay: () -> Unit, onUp: () -> Unit, onDown: () -> Unit, onRemove: () -> Unit
    ) {
        val cs = MaterialTheme.colorScheme
        val bg by animateColorAsState(if (active) cs.primaryContainer else cs.surfaceVariant, label = "rowBg")
        Row(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(18.dp))
                .background(bg)
                .clickable(onClick = onPlay)
                .padding(start = 10.dp, end = 2.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(contentAlignment = Alignment.Center) {
                Artwork(song.title, 46.dp, showLetter = !active)
                if (active) {
                    Box(
                        Modifier.size(46.dp).clip(RoundedCornerShape(12.dp)).background(Color.Black.copy(alpha = 0.25f)),
                        contentAlignment = Alignment.Center
                    ) { Equalizer(isPlaying) }
                }
            }
            Spacer(Modifier.width(12.dp))
            Text(
                song.title, Modifier.weight(1f), fontSize = 16.sp, lineHeight = 20.sp,
                maxLines = 2, overflow = TextOverflow.Ellipsis,
                fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
                color = if (active) cs.primary else cs.onSurface
            )
            SmallIcon(Icons.Default.KeyboardArrowUp, "Move up", enabled = !isFirst, onClick = onUp)
            SmallIcon(Icons.Default.KeyboardArrowDown, "Move down", enabled = !isLast, onClick = onDown)
            SmallIcon(Icons.Default.Close, "Remove from playlist", enabled = true, onClick = onRemove)
        }
    }

    @Composable
    private fun SmallIcon(icon: ImageVector, desc: String, enabled: Boolean, onClick: () -> Unit) {
        val cs = MaterialTheme.colorScheme
        Box(
            Modifier.size(38.dp).clip(CircleShape).clickable(enabled = enabled, onClick = onClick),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                icon, desc, Modifier.size(24.dp),
                tint = if (enabled) cs.onSurfaceVariant else cs.onSurfaceVariant.copy(alpha = 0.25f)
            )
        }
    }

    /** Colourful square "cover" made from the song name, so every song is easy to spot. */
    @Composable
    private fun Artwork(title: String, size: androidx.compose.ui.unit.Dp, showLetter: Boolean = true) {
        val h = hueOf(title)
        val brush = Brush.linearGradient(
            listOf(Color.hsv(h, 0.55f, 0.92f), Color.hsv((h + 45f) % 360f, 0.70f, 0.62f))
        )
        Box(
            Modifier.size(size).clip(RoundedCornerShape(size * 0.26f)).background(brush),
            contentAlignment = Alignment.Center
        ) {
            if (showLetter) Text(
                title.trim().firstOrNull { it.isLetterOrDigit() }?.uppercase() ?: "♪",
                color = Color.White, fontWeight = FontWeight.Bold, fontSize = (size.value * 0.42f).sp
            )
        }
    }

    @Composable
    private fun Equalizer(playing: Boolean) {
        val t = rememberInfiniteTransition(label = "eq")
        val bars = listOf(520, 380, 610).map { ms ->
            t.animateFloat(0.3f, 1f, infiniteRepeatable(tween(ms), RepeatMode.Reverse), label = "bar")
        }
        Row(Modifier.height(20.dp), horizontalArrangement = Arrangement.spacedBy(3.dp), verticalAlignment = Alignment.Bottom) {
            bars.forEach { b ->
                val f = if (playing) b.value else 0.35f
                Box(Modifier.width(4.dp).fillMaxHeight(f).clip(RoundedCornerShape(2.dp)).background(Color.White))
            }
        }
    }

    private fun hueOf(title: String) = ((title.hashCode() and 0x7fffffff) % 360).toFloat()

    @Composable
    private fun PlayerBar() {
        var pos by remember { mutableStateOf(0L) }
        var dur by remember { mutableStateOf(0L) }
        var dragFrac by remember { mutableStateOf<Float?>(null) }
        var expanded by rememberSaveable { mutableStateOf(true) }
        LaunchedEffect(Unit) {
            while (true) {
                val c = controller
                pos = c?.currentPosition ?: 0L
                dur = c?.duration?.takeIf { it > 0 } ?: 0L
                delay(250)
            }
        }
        val frac = dragFrac ?: if (dur > 0) (pos.toFloat() / dur).coerceIn(0f, 1f) else 0f
        val playingList = playlists.firstOrNull { it.id == playingId }?.name
        val hasSong = nowTitle.isNotEmpty()

        // Panel colour comes from the playing song's cover, so it always stands apart from the list.
        val h = hueOf(nowTitle)
        val top by animateColorAsState(if (hasSong) Color.hsv(h, 0.55f, 0.40f) else Color(0xFF26262E), label = "pTop")
        val bottom by animateColorAsState(if (hasSong) Color.hsv((h + 40f) % 360f, 0.60f, 0.18f) else Color(0xFF121216), label = "pBot")
        val onPanel = Color.White
        val onPanelDim = Color.White.copy(alpha = 0.68f)

        var dragY by remember { mutableStateOf(0f) }
        Column(
            Modifier
                .fillMaxWidth()
                .shadow(24.dp, RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp))
                .clip(RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp))
                .background(Brush.verticalGradient(listOf(top, bottom)))
                .pointerInput(Unit) {
                    detectVerticalDragGestures(
                        onDragStart = { dragY = 0f },
                        onDragEnd = {
                            if (dragY > 40f) expanded = false
                            if (dragY < -40f) expanded = true
                        },
                        onVerticalDrag = { c, dy -> c.consume(); dragY += dy }
                    )
                }
                .navigationBarsPadding()
                .animateContentSize()
        ) {
            // Grab handle: tap or swipe to lower / raise the player
            Box(
                Modifier.fillMaxWidth().clickable { expanded = !expanded }.padding(top = 10.dp, bottom = 6.dp),
                contentAlignment = Alignment.Center
            ) {
                Box(Modifier.width(44.dp).height(5.dp).clip(CircleShape).background(Color.White.copy(alpha = 0.45f)))
            }

            if (expanded) {
                Column(Modifier.padding(start = 20.dp, end = 20.dp, bottom = 14.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Artwork(nowTitle.ifEmpty { "♪" }, 58.dp)
                        Spacer(Modifier.width(14.dp))
                        Column(Modifier.weight(1f)) {
                            Text(
                                if (hasSong) nowTitle else "Nothing playing", fontSize = 19.sp, fontWeight = FontWeight.Bold,
                                color = onPanel, maxLines = 1, overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                if (hasSong) (playingList ?: "") else "Tap a song to start",
                                fontSize = 14.sp, color = onPanelDim, maxLines = 1, overflow = TextOverflow.Ellipsis
                            )
                        }
                        Box(
                            Modifier.size(40.dp).clip(CircleShape).background(Color.White.copy(alpha = 0.14f))
                                .clickable { expanded = false },
                            contentAlignment = Alignment.Center
                        ) { Icon(Icons.Default.KeyboardArrowDown, "Lower player", tint = onPanel, modifier = Modifier.size(26.dp)) }
                    }
                    Spacer(Modifier.height(12.dp))
                    SeekBar(
                        fraction = frac,
                        enabled = dur > 0,
                        onChange = { dragFrac = it },
                        onFinish = {
                            dragFrac?.let { f -> controller?.seekTo((f * dur).toLong()) }
                            dragFrac = null
                        }
                    )
                    Row(Modifier.fillMaxWidth()) {
                        Text(fmt(dragFrac?.let { (it * dur).toLong() } ?: pos), fontSize = 12.sp, color = onPanelDim)
                        Spacer(Modifier.weight(1f))
                        Text(fmt(dur), fontSize = 12.sp, color = onPanelDim)
                    }
                    Row(
                        Modifier.fillMaxWidth().padding(top = 4.dp),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        BigIcon(PlayerIcons.Prev, "Previous") { controller?.seekToPrevious() }
                        Spacer(Modifier.width(24.dp))
                        PlayButton(76.dp, bottom)
                        Spacer(Modifier.width(24.dp))
                        BigIcon(PlayerIcons.Next, "Next") { controller?.seekToNextMediaItem() }
                    }
                    Spacer(Modifier.height(12.dp))
                    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) { RepeatButton() }
                }
            } else {
                // Lowered "mini player"
                Row(
                    Modifier.fillMaxWidth().clickable { expanded = true }
                        .padding(start = 14.dp, end = 10.dp, bottom = 10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Artwork(nowTitle.ifEmpty { "♪" }, 46.dp)
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            if (hasSong) nowTitle else "Nothing playing", fontSize = 16.sp, fontWeight = FontWeight.Bold,
                            color = onPanel, maxLines = 1, overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            if (hasSong) "${fmt(pos)} / ${fmt(dur)}" else "Tap a song to start",
                            fontSize = 13.sp, color = onPanelDim, maxLines = 1
                        )
                    }
                    PlayButton(50.dp, bottom)
                    Box(
                        Modifier.size(48.dp).clip(CircleShape).clickable { controller?.seekToNextMediaItem() },
                        contentAlignment = Alignment.Center
                    ) { Icon(PlayerIcons.Next, "Next", Modifier.size(28.dp), tint = onPanel) }
                }
                // thin progress line
                Box(Modifier.fillMaxWidth().height(3.dp).background(Color.White.copy(alpha = 0.18f))) {
                    Box(Modifier.fillMaxWidth(frac).fillMaxHeight().background(Color.White))
                }
            }
        }
    }

    @Composable
    private fun PlayButton(size: androidx.compose.ui.unit.Dp, iconColor: Color) {
        Box(
            Modifier.size(size).shadow(8.dp, CircleShape).clip(CircleShape).background(Color.White)
                .clickable { playPause() },
            contentAlignment = Alignment.Center
        ) {
            Icon(
                if (isPlaying) PlayerIcons.Pause else Icons.Default.PlayArrow,
                if (isPlaying) "Pause" else "Play", Modifier.size(size * 0.56f), tint = iconColor
            )
        }
    }

    @Composable
    private fun SeekBar(fraction: Float, enabled: Boolean, onChange: (Float) -> Unit, onFinish: () -> Unit) {
        val change by rememberUpdatedState(onChange)
        val finish by rememberUpdatedState(onFinish)
        val en by rememberUpdatedState(enabled)
        var dragging by remember { mutableStateOf(false) }
        var current by remember { mutableStateOf(0f) }
        val track = Color.White.copy(alpha = 0.25f)
        Canvas(
            Modifier
                .fillMaxWidth()
                .height(30.dp)
                .pointerInput(Unit) {
                    detectTapGestures { o ->
                        if (en) { change((o.x / size.width).coerceIn(0f, 1f)); finish() }
                    }
                }
                .pointerInput(Unit) {
                    detectHorizontalDragGestures(
                        onDragStart = { o ->
                            if (en) { dragging = true; current = (o.x / size.width).coerceIn(0f, 1f); change(current) }
                        },
                        onDragEnd = { if (dragging) { dragging = false; finish() } },
                        onDragCancel = { if (dragging) { dragging = false; finish() } },
                        onHorizontalDrag = { c, dx ->
                            if (dragging) {
                                c.consume()
                                current = (current + dx / size.width).coerceIn(0f, 1f)
                                change(current)
                            }
                        }
                    )
                }
        ) {
            val y = size.height / 2
            val h = (if (dragging) 6.dp else 4.dp).toPx()
            val x = size.width * fraction
            drawRoundRect(track, Offset(0f, y - h / 2), Size(size.width, h), CornerRadius(h / 2))
            if (x > 0f) drawRoundRect(Color.White, Offset(0f, y - h / 2), Size(x, h), CornerRadius(h / 2))
            drawCircle(Color.White, radius = (if (dragging) 9.dp else 6.dp).toPx(), center = Offset(x, y))
        }
    }

    @Composable
    private fun RepeatButton() {
        val on = repeatMode != Player.REPEAT_MODE_OFF
        val label = when (repeatMode) {
            Player.REPEAT_MODE_ALL -> "Repeat all"
            Player.REPEAT_MODE_ONE -> "Repeat one"
            else -> "Repeat off"
        }
        val bg by animateColorAsState(if (on) Color.White else Color.White.copy(alpha = 0.14f), label = "repBg")
        val fg = if (on) Accent1 else Color.White.copy(alpha = 0.85f)
        Surface(onClick = { cycleRepeat() }, shape = CircleShape, color = bg) {
            Row(
                Modifier.padding(horizontal = 18.dp, vertical = 9.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    if (repeatMode == Player.REPEAT_MODE_ONE) PlayerIcons.RepeatOne else PlayerIcons.Repeat,
                    null, Modifier.size(20.dp), tint = fg
                )
                Spacer(Modifier.width(8.dp))
                Text(label, color = fg, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
            }
        }
    }

    @Composable
    private fun BigIcon(icon: ImageVector, desc: String, onClick: () -> Unit) {
        Box(
            Modifier.size(56.dp).clip(CircleShape).clickable(onClick = onClick),
            contentAlignment = Alignment.Center
        ) {
            Icon(icon, desc, Modifier.size(38.dp), tint = Color.White)
        }
    }

    private fun fmt(ms: Long): String {
        val s = ms / 1000
        return "%d:%02d".format(s / 60, s % 60)
    }
}

private val Accent1 = Color(0xFFFF3D68)
private val Accent2 = Color(0xFFFF8A3D)

@Composable
private fun accentBrush() = Brush.linearGradient(listOf(Accent1, Accent2))

private val LightScheme = lightColorScheme(
    primary = Color(0xFFE8325A),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFFFE1E8),
    onPrimaryContainer = Color(0xFF3F0014),
    background = Color(0xFFF6F6F9),
    onBackground = Color(0xFF15151A),
    surface = Color(0xFFF6F6F9),
    onSurface = Color(0xFF15151A),
    surfaceVariant = Color(0xFFFFFFFF),
    onSurfaceVariant = Color(0xFF6C6C78),
)

private val DarkScheme = darkColorScheme(
    primary = Color(0xFFFF4D74),
    onPrimary = Color.White,
    primaryContainer = Color(0xFF3B1520),
    onPrimaryContainer = Color(0xFFFFD9E1),
    background = Color(0xFF0D0D11),
    onBackground = Color(0xFFF2F2F6),
    surface = Color(0xFF0D0D11),
    onSurface = Color(0xFFF2F2F6),
    surfaceVariant = Color(0xFF1C1C23),
    onSurfaceVariant = Color(0xFFA3A3AF),
)

@Composable
private fun AppTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = if (isSystemInDarkTheme()) DarkScheme else LightScheme, content = content)
}
