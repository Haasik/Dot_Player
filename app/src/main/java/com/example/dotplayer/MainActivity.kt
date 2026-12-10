package com.example.dotplayer

import android.Manifest
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.graphics.BitmapFactory
import androidx.activity.result.PickVisualMediaRequest
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.Dp
import java.io.File
import java.io.FileOutputStream
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.activity.result.IntentSenderRequest
import androidx.annotation.RequiresApi
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import kotlinx.coroutines.launch
import android.app.Application
import android.content.ComponentName
import android.content.ContentUris
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

val Red = Color(0xFFD71921)

data class Track(val id: Long, val title: String, val artist: String, val durationMs: Long, val uri: Uri, val folder: String,
                 val album: String, val no: Int, val added: Long)

fun Track.item(art: Uri? = null): MediaItem = MediaItem.Builder()
    .setMediaId(id.toString()).setUri(uri)
    .setMediaMetadata(MediaMetadata.Builder().setTitle(title).setArtist(artist).setArtworkUri(art)
        .setExtras(Bundle().apply { putString("folder", folder) }).build())
    .build()

/** Folder of a song as on the phone, e.g. "Music/Rock" (no leading or trailing slash). */
fun folderOf(raw: String, modern: Boolean): String =
    if (modern) raw.trim('/')
    else raw.substringBeforeLast('/').removePrefix(Environment.getExternalStorageDirectory().path).trim('/')

/** Sorts "Chapter 2" before "Chapter 10". */
fun natural(a: String, b: String): Int {
    var i = 0; var j = 0; var r = 0
    while (r == 0 && i < a.length && j < b.length) {
        if (a[i].isDigit() && b[j].isDigit()) {
            var ie = i; while (ie < a.length && a[ie].isDigit()) ie++
            var je = j; while (je < b.length && b[je].isDigit()) je++
            val x = a.substring(i, ie).trimStart('0'); val y = b.substring(j, je).trimStart('0')
            r = if (x.length != y.length) x.length - y.length else x.compareTo(y)
            i = ie; j = je
        } else { r = a[i].lowercaseChar().compareTo(b[j].lowercaseChar()); i++; j++ }
    }
    return if (r != 0) r else (a.length - i) - (b.length - j)
}

/** Order inside one folder: by the track number in the file's metadata, then by name. */
val InFolder = Comparator<Track> { a, b ->
    val an = a.no > 0; val bn = b.no > 0
    when {
        an != bn -> if (an) -1 else 1
        an && a.no != b.no -> a.no.compareTo(b.no)
        else -> natural(a.title, b.title)
    }
}
val Playlist = Comparator<Track> { a, b ->
    val f = natural(a.folder, b.folder)
    if (f != 0) f else InFolder.compare(a, b)
}

/** Track numbers are stored as disc * 1000 + track. */
fun trackNo(n: Int) = if (n / 1000 > 1) "${n / 1000}-${n % 1000}" else "${n % 1000}"

fun parentOf(path: String, base: String) =
    path.substringBeforeLast('/', "").let { if (it.length < base.length) base else it }

fun hm(ms: Long): String { val m = ms / 60000; return if (m >= 60) "${m / 60} h ${m % 60} min" else "$m min" }

val SORTS = listOf("Track order", "Name A-Z", "Name Z-A", "Newest first", "Oldest first")

fun trackCmp(mode: Int): Comparator<Track> = when (mode) {
    1 -> Comparator { a, b -> natural(a.title, b.title) }
    2 -> Comparator { a, b -> natural(b.title, a.title) }
    3 -> Comparator { a, b -> b.added.compareTo(a.added) }
    4 -> Comparator { a, b -> a.added.compareTo(b.added) }
    else -> InFolder
}

fun mmss(ms: Long): String { val s = ms / 1000; return "%d:%02d".format(s / 60, s % 60) }

/* ---------------- State: music library + connection to the playback service ---------------- */
class Vm(app: Application) : AndroidViewModel(app) {
    var tracks by mutableStateOf<List<Track>>(emptyList())
    var loaded by mutableStateOf(false)
    var controller by mutableStateOf<MediaController?>(null)
    var current by mutableStateOf<String?>(null)
    var playing by mutableStateOf(false)
    var shuffle by mutableStateOf(false)
    var repeat by mutableIntStateOf(Player.REPEAT_MODE_OFF)
    private var future: ListenableFuture<MediaController>? = null
    private val names = app.getSharedPreferences("names", Context.MODE_PRIVATE)  // titles you renamed in the app
    private val settings = app.getSharedPreferences("settings", Context.MODE_PRIVATE)
    var sort by mutableIntStateOf(settings.getInt("sort", 0))
    var coverVersion by mutableIntStateOf(0)   // changes whenever a cover is set or removed
    private val progress = app.getSharedPreferences("progress", Context.MODE_PRIVATE)   // written by PlaybackService
    var progressTick by mutableIntStateOf(0)   // changes when playback saved a new position
    private val folderPrefs = app.getSharedPreferences("foldernames", Context.MODE_PRIVATE)
    val folderNames = mutableStateMapOf<String, String>().apply {   // folders renamed in the app
        folderPrefs.all.forEach { (k, v) -> if (v is String) put(k, v) }
    }

    fun connect() {
        if (future != null) return
        val ctx = getApplication<Application>()
        val token = SessionToken(ctx, ComponentName(ctx, PlaybackService::class.java))
        val f = MediaController.Builder(ctx, token).buildAsync()
        future = f
        f.addListener({
            val c = f.get()
            controller = c
            current = c.currentMediaItem?.mediaId; playing = c.isPlaying
            shuffle = c.shuffleModeEnabled; repeat = c.repeatMode
            c.addListener(object : Player.Listener {
                override fun onIsPlayingChanged(isPlaying: Boolean) { playing = isPlaying; progressTick++ }
                override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) { current = mediaItem?.mediaId; progressTick++ }
                override fun onShuffleModeEnabledChanged(shuffleModeEnabled: Boolean) { shuffle = shuffleModeEnabled }
                override fun onRepeatModeChanged(repeatMode: Int) { repeat = repeatMode }
            })
        }, ContextCompat.getMainExecutor(ctx))
    }

    suspend fun load() {
        val ctx = getApplication<Application>()
        val list = withContext(Dispatchers.IO) {
            val out = mutableListOf<Track>()
            val col = MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
            val modern = Build.VERSION.SDK_INT >= 29
            val pathCol = if (modern) MediaStore.Audio.Media.RELATIVE_PATH else MediaStore.Audio.Media.DATA
            val proj = arrayOf(
                MediaStore.Audio.Media._ID, MediaStore.Audio.Media.TITLE,
                MediaStore.Audio.Media.ARTIST, MediaStore.Audio.Media.DURATION, pathCol,
                MediaStore.Audio.Media.ALBUM, MediaStore.Audio.Media.TRACK, MediaStore.Audio.Media.DATE_ADDED
            )
            val sel = "${MediaStore.Audio.Media.IS_RINGTONE} = 0 AND ${MediaStore.Audio.Media.IS_NOTIFICATION} = 0 AND " +
                    "${MediaStore.Audio.Media.IS_ALARM} = 0 AND ${MediaStore.Audio.Media.DURATION} >= 30000"
            ctx.contentResolver.query(col, proj, sel, null, "${MediaStore.Audio.Media.TITLE} COLLATE NOCASE ASC")?.use { c ->
                val iId = c.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
                val iT = c.getColumnIndexOrThrow(MediaStore.Audio.Media.TITLE)
                val iA = c.getColumnIndexOrThrow(MediaStore.Audio.Media.ARTIST)
                val iD = c.getColumnIndexOrThrow(MediaStore.Audio.Media.DURATION)
                val iF = c.getColumnIndexOrThrow(pathCol)
                val iAl = c.getColumnIndexOrThrow(MediaStore.Audio.Media.ALBUM)
                val iN = c.getColumnIndexOrThrow(MediaStore.Audio.Media.TRACK)
                val iAd = c.getColumnIndexOrThrow(MediaStore.Audio.Media.DATE_ADDED)
                while (c.moveToNext()) {
                    val id = c.getLong(iId)
                    out.add(Track(id, names.getString(id.toString(), null) ?: c.getString(iT) ?: "Unknown",
                        c.getString(iA)?.takeIf { it != "<unknown>" } ?: "Unknown artist",
                        c.getLong(iD), ContentUris.withAppendedId(col, id),
                        folderOf(c.getString(iF) ?: "", modern),
                        c.getString(iAl)?.takeIf { it != "<unknown>" } ?: "", c.getInt(iN), c.getLong(iAd)))
                }
            }
            out.sortedWith { a, b -> natural(a.title, b.title) }
        }
        tracks = list; loaded = true
    }

    fun play(list: List<Track>, index: Int) {
        val c = controller ?: return
        c.setMediaItems(list.mapIndexed { n, t -> t.item(artFor(t, n == index)) }, index, 0L)
        c.prepare(); c.play()
    }

    fun playNext(t: Track) {
        val c = controller ?: return
        if (c.mediaItemCount == 0) play(listOf(t), 0) else c.addMediaItem(c.currentMediaItemIndex + 1, t.item(artFor(t, false)))
    }

    fun addToQueue(t: Track) {
        val c = controller ?: return
        if (c.mediaItemCount == 0) play(listOf(t), 0) else c.addMediaItem(t.item(artFor(t, false)))
    }

    fun removeFromQueue(t: Track) {
        val c = controller ?: return
        for (i in c.mediaItemCount - 1 downTo 0) if (c.getMediaItemAt(i).mediaId == t.id.toString()) c.removeMediaItem(i)
    }

    /** Changes the name shown in the app only; an empty name restores the original. */
    suspend fun rename(t: Track, name: String) {
        val e = names.edit()
        if (name.isBlank()) e.remove(t.id.toString()) else e.putString(t.id.toString(), name)
        e.apply()
        load()
    }

    /** The saved place of a folder: (track id, position in ms), or null. */
    fun progressOf(folder: String): Pair<Long, Long>? {
        val v = progress.getString(folder, null)?.split("|") ?: return null
        if (v.size != 2) return null
        return Pair(v[0].toLongOrNull() ?: return null, v[1].toLongOrNull() ?: 0L)
    }

    private fun queueAt(folder: String): Triple<List<Track>, Int, Long>? {
        val (id, pos) = progressOf(folder) ?: return null
        val l = tracks.filter { it.folder == folder }.sortedWith(InFolder)
        val i = l.indexOfFirst { it.id == id }
        return if (i < 0) null else Triple(l, i, pos)
    }

    /** Plays the folder from the place where you stopped. */
    fun resume(folder: String): Boolean {
        val c = controller ?: return false
        val (l, i, pos) = queueAt(folder) ?: return false
        c.setMediaItems(l.mapIndexed { n, t -> t.item(artFor(t, n == i)) }, i, pos)
        c.prepare(); c.play()
        return true
    }

    /** After the app starts, get the last book ready (paused) at the place where you stopped. */
    fun restoreLast() {
        val c = controller ?: return
        if (c.mediaItemCount > 0 || !loaded) return
        val f = settings.getString("lastFolder", null) ?: return
        val (l, i, pos) = queueAt(f) ?: return
        c.setMediaItems(l.mapIndexed { n, t -> t.item(artFor(t, n == i)) }, i, pos)
        c.prepare()
    }

    fun clearProgress(folder: String) { progress.edit().remove(folder).apply(); progressTick++ }

    fun playNextAll(l: List<Track>) {
        val c = controller ?: return
        if (c.mediaItemCount == 0) play(l, 0) else c.addMediaItems(c.currentMediaItemIndex + 1, l.map { it.item(artFor(it, false)) })
    }

    fun addAll(l: List<Track>) {
        val c = controller ?: return
        if (c.mediaItemCount == 0) play(l, 0) else c.addMediaItems(l.map { it.item(artFor(it, false)) })
    }

    /** Changes the folder name shown in the app only; an empty name restores the original. */
    fun renameFolder(path: String, name: String) {
        val e = folderPrefs.edit()
        if (name.isBlank()) { folderNames.remove(path); e.remove(path) } else { folderNames[path] = name; e.putString(path, name) }
        e.apply()
    }

    fun chooseSort(i: Int) { sort = i; settings.edit().putInt("sort", i).apply() }

    private fun coverFile(folder: String): File {
        val dir = File(getApplication<Application>().filesDir, "covers").apply { mkdirs() }
        return File(dir, "${folder.hashCode()}_${folder.length}.jpg")
    }

    fun hasCover(folder: String) = coverFile(folder).exists()

    fun coverOf(folder: String): ImageBitmap? =
        coverFile(folder).takeIf { it.exists() }?.let { BitmapFactory.decodeFile(it.path)?.asImageBitmap() }

    /** Copies the picked image into the app (scaled down), so it keeps working even if the original is moved. */
    suspend fun setCover(folder: String, uri: Uri) {
        val ctx = getApplication<Application>()
        withContext(Dispatchers.IO) {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            ctx.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
            var sample = 1
            while (bounds.outWidth / sample > 1600) sample *= 2
            val bmp = ctx.contentResolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample })
            } ?: return@withContext
            val k = 480f / maxOf(bmp.width, bmp.height)
            val out = if (k < 1f) Bitmap.createScaledBitmap(bmp, (bmp.width * k).toInt(), (bmp.height * k).toInt(), true) else bmp
            FileOutputStream(coverFile(folder)).use { out.compress(Bitmap.CompressFormat.JPEG, 90, it) }
        }
        coverVersion++
    }

    fun clearCover(folder: String) { coverFile(folder).delete(); coverVersion++ }

    private fun saveScaled(bmp: Bitmap, file: File) {
        val k = 480f / maxOf(bmp.width, bmp.height)
        val out = if (k < 1f) Bitmap.createScaledBitmap(bmp, (bmp.width * k).toInt(), (bmp.height * k).toInt(), true) else bmp
        FileOutputStream(file).use { out.compress(Bitmap.CompressFormat.JPEG, 90, it) }
    }

    /** Picture for the notification and lock screen: your own folder cover, otherwise the one inside the song file. */
    private fun artFor(t: Track, extract: Boolean): Uri? {
        val custom = coverFile(t.folder)
        if (custom.exists()) return Uri.fromFile(custom)
        val auto = File(custom.parentFile, "auto_" + custom.name)
        val none = File(auto.path + ".none")   // marks songs that have no picture, so we do not look again
        if (extract && !auto.exists() && !none.exists()) {
            try {
                val r = MediaMetadataRetriever()
                r.setDataSource(getApplication<Application>(), t.uri)
                val bytes = r.embeddedPicture
                r.release()
                val bmp = bytes?.let { BitmapFactory.decodeByteArray(it, 0, it.size) }
                if (bmp != null) saveScaled(bmp, auto) else none.createNewFile()
            } catch (e: Exception) {}
        }
        return if (auto.exists()) Uri.fromFile(auto) else null
    }

    override fun onCleared() { future?.let { MediaController.releaseFuture(it) } }
}

class MainActivity : ComponentActivity() {
    private val vm by viewModels<Vm>()
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent { App(vm) }
    }
}

/* ---------------- UI ---------------- */
@Composable
fun DotTheme(content: @Composable () -> Unit) {
    val cs = if (isSystemInDarkTheme())
        darkColorScheme(primary = Color.White, onPrimary = Color.Black, background = Color.Black, onBackground = Color.White, surface = Color(0xFF1A1A1A),
            onSurface = Color.White, outline = Color(0xFF444444), onSurfaceVariant = Color(0xFF9A9A9A))
    else
        lightColorScheme(primary = Color.Black, onPrimary = Color.White, background = Color.White, onBackground = Color.Black, surface = Color(0xFFF0F0F0),
            onSurface = Color.Black, outline = Color(0xFFBDBDBD), onSurfaceVariant = Color(0xFF6B6B6B))
    MaterialTheme(colorScheme = cs, content = content)
}

fun Modifier.dotted(c: Color) = drawBehind {
    drawLine(c, Offset(0f, size.height), Offset(size.width, size.height), strokeWidth = 3.dp.toPx(),
        cap = StrokeCap.Round, pathEffect = PathEffect.dashPathEffect(floatArrayOf(0.1f, 8.dp.toPx())))
}

@Composable
fun Pill(text: String, active: Boolean = false, onClick: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    Box(Modifier.defaultMinSize(minHeight = 44.dp).clip(RoundedCornerShape(50))
        .border(1.5.dp, if (active) Red else cs.outline, RoundedCornerShape(50))
        .clickable(onClick = onClick).padding(horizontal = 16.dp), contentAlignment = Alignment.Center) {
        Text(text, color = if (active) Red else cs.onBackground, fontSize = 15.sp)
    }
}

@Composable
fun App(vm: Vm) {
    val ctx = LocalContext.current
    val audioPerm = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_AUDIO
    else Manifest.permission.READ_EXTERNAL_STORAGE
    var granted by remember {
        mutableStateOf(ContextCompat.checkSelfPermission(ctx, audioPerm) == PackageManager.PERMISSION_GRANTED)
    }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { r ->
        granted = r[audioPerm] == true
    }
    fun request() {
        val p = mutableListOf(audioPerm)
        if (Build.VERSION.SDK_INT >= 33) p.add(Manifest.permission.POST_NOTIFICATIONS)
        ask.launch(p.toTypedArray())
    }
    LaunchedEffect(Unit) { vm.connect(); if (!granted) request() }
    LaunchedEffect(granted) { if (granted) vm.load() }
    LaunchedEffect(vm.loaded, vm.controller) { if (vm.loaded && vm.controller != null) vm.restoreLast() }

    DotTheme {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Box(Modifier.systemBarsPadding()) {
                if (granted) Library(vm)
                else Column(Modifier.fillMaxSize().padding(32.dp), verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("Dot Player needs access to the music on your phone.", modifier = Modifier.padding(bottom = 20.dp))
                    Pill("Allow access") { request() }
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun TrackRow(t: Track, isCur: Boolean, showNo: Boolean = false, onLong: () -> Unit = {}, onClick: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    val haptic = LocalHapticFeedback.current
    Column(Modifier.fillMaxWidth().dotted(cs.outline)
        .combinedClickable(onClick = onClick, onLongClick = {
            haptic.performHapticFeedback(HapticFeedbackType.LongPress); onLong()
        }).padding(vertical = 14.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (isCur) { Box(Modifier.size(9.dp).clip(CircleShape).background(Red)); Spacer(Modifier.width(8.dp)) }
            if (showNo && t.no > 0) Text(trackNo(t.no) + "   ", color = cs.onSurfaceVariant, fontSize = 14.sp)
            Text(t.title, fontSize = 17.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Text("${t.artist}  ·  ${mmss(t.durationMs)}", color = cs.onSurfaceVariant, fontSize = 14.sp,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
fun Library(vm: Vm) {
    val cs = MaterialTheme.colorScheme
    var q by remember { mutableStateOf("") }
    var byFolder by remember { mutableStateOf(false) }
    var menu by remember { mutableStateOf<Track?>(null) }
    var folderMenu by remember { mutableStateOf<String?>(null) }
    val base = remember(vm.tracks) {
        if (vm.tracks.any { it.folder == "Music" || it.folder.startsWith("Music/") }) "Music" else ""
    }
    var picked by remember { mutableStateOf<String?>(null) }
    val path = picked ?: base
    BackHandler(byFolder && path != base) { picked = parentOf(path, base) }
    val rows = remember(vm.tracks, q) {
        vm.tracks.filter { q.isBlank() || it.title.contains(q.trim(), true) || it.artist.contains(q.trim(), true) ||
                it.album.contains(q.trim(), true) }
    }
    val pad = PaddingValues(bottom = if (vm.current != null) 250.dp else 24.dp)
    Box(Modifier.fillMaxSize().padding(horizontal = 20.dp)) {
        Column {
            Text(buildAnnotatedString { append("Music"); withStyle(SpanStyle(color = Red)) { append(".") } },
                fontSize = 56.sp, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.ExtraBold,
                modifier = Modifier.padding(top = 20.dp, bottom = 8.dp))
            Row(Modifier.padding(bottom = 10.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Pill("Songs", !byFolder) { byFolder = false }
                Pill("Folders", byFolder) { byFolder = true }
            }
            if (!byFolder) {
                val style = TextStyle(fontSize = 16.sp, color = cs.onBackground)
                BasicTextField(q, { q = it }, Modifier.fillMaxWidth().clip(RoundedCornerShape(50)).background(cs.surface)
                    .border(1.5.dp, cs.outline, RoundedCornerShape(50)).padding(horizontal = 18.dp, vertical = 12.dp),
                    textStyle = style, singleLine = true, cursorBrush = SolidColor(Red),
                    decorationBox = { inner ->
                        Box { if (q.isEmpty()) Text("Search songs or artists", color = cs.onSurfaceVariant); inner() }
                    })
                LazyColumn(contentPadding = pad) {
                    if (rows.isEmpty()) item {
                        Text(if (!vm.loaded) "Loading music..." else if (q.isBlank()) "No music found on this phone."
                        else "Nothing matches your search.", color = cs.onSurfaceVariant, modifier = Modifier.padding(40.dp))
                    }
                    itemsIndexed(rows, key = { _, t -> t.id }) { i, t ->
                        TrackRow(t, t.id.toString() == vm.current, onLong = { menu = t }) { vm.play(rows, i) }
                    }
                }
            } else FolderList(vm, base, path, pad, { menu = it }, { folderMenu = it }) { picked = it }
        }
        if (vm.current != null) PlayerPanel(vm, Modifier.align(Alignment.BottomCenter).padding(bottom = 12.dp))
        TrackMenus(vm, menu) { menu = null }
        FolderMenus(vm, folderMenu) { folderMenu = null }
    }
}

/** Browse the music like a file explorer, starting inside the Music folder when there is one. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun FolderList(vm: Vm, base: String, path: String, pad: PaddingValues, onMenu: (Track) -> Unit,
               onFolderMenu: (String) -> Unit, onPath: (String) -> Unit) {
    val cs = MaterialTheme.colorScheme
    val prefix = if (path.isEmpty()) "" else "$path/"
    val haptic = LocalHapticFeedback.current
    val headCover = remember(path, vm.coverVersion) { vm.coverOf(path) }
    val inside = remember(vm.tracks, path) {
        vm.tracks.filter { path.isEmpty() || it.folder == path || it.folder.startsWith(prefix) }
    }
    val here = remember(inside, path, vm.sort) { inside.filter { it.folder == path }.sortedWith(trackCmp(vm.sort)) }
    val all = remember(inside) { inside.sortedWith(Playlist) }
    val subs = remember(inside, path, vm.sort, vm.folderNames.toMap()) {
        val disp = { n: String -> vm.folderNames[prefix + n] ?: n }
        val l = inside.filter { it.folder != path }
            .groupBy { it.folder.removePrefix(prefix).substringBefore('/') }.toList()
        when (vm.sort) {
            2 -> l.sortedWith(Comparator { a, b -> natural(disp(b.first), disp(a.first)) })
            3 -> l.sortedByDescending { e -> e.second.maxOf { it.added } }
            4 -> l.sortedBy { e -> e.second.maxOf { it.added } }
            else -> l.sortedWith(Comparator { a, b -> natural(disp(a.first), disp(b.first)) })
        }
    }
    val label = vm.folderNames[path] ?: if (path == base) base.ifEmpty { "Phone storage" }
    else path.removePrefix(if (base.isEmpty()) "" else "$base/")
    LazyColumn(contentPadding = pad) {
        item {
            Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                if (headCover != null) { Cover(headCover, 40.dp); Spacer(Modifier.width(10.dp)) }
                Text(label, color = cs.onSurfaceVariant, fontSize = 13.sp, maxLines = 1,
                    overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                var sortOpen by remember { mutableStateOf(false) }
                Box {
                    Pill("Sort by") { sortOpen = true }
                    DropdownMenu(expanded = sortOpen, onDismissRequest = { sortOpen = false }) {
                        SORTS.forEachIndexed { i, name ->
                            DropdownMenuItem(
                                text = { Text(name, color = if (i == vm.sort) Red else Color.Unspecified) },
                                onClick = { vm.chooseSort(i); sortOpen = false })
                        }
                    }
                }
                Spacer(Modifier.width(8.dp))
                val resumeHere = remember(path, vm.progressTick, vm.tracks) {
                    vm.progressOf(path) != null && vm.tracks.any { it.folder == path }
                }
                if (resumeHere) Pill("Continue") { vm.resume(path) }
                else if (all.isNotEmpty()) Pill("Play all") { vm.play(all, 0) }
            }
        }
        if (inside.isEmpty()) item {
            Text(if (!vm.loaded) "Loading music..." else "No music found here.",
                color = cs.onSurfaceVariant, modifier = Modifier.padding(40.dp))
        }
        items(subs, key = { it.first }) { (name, list) ->
            val fp = prefix + name
            val cover = remember(fp, vm.coverVersion) { vm.coverOf(fp) }
            val pr = remember(fp, vm.progressTick, vm.tracks) { vm.progressOf(fp) }
            Row(Modifier.fillMaxWidth().dotted(cs.outline)
                .combinedClickable(onClick = { onPath(fp) }, onLongClick = {
                    haptic.performHapticFeedback(HapticFeedbackType.LongPress); onFolderMenu(fp)
                }).padding(vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(56.dp), contentAlignment = Alignment.Center) {
                    if (cover != null) Cover(cover, 56.dp) else Box(Modifier.size(12.dp).border(1.5.dp, Red))
                }
                Spacer(Modifier.width(14.dp))
                Column(Modifier.weight(1f)) {
                    Text(vm.folderNames[fp] ?: name, fontSize = 17.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text("${list.size} songs  ·  ${hm(list.sumOf { it.durationMs })}", color = cs.onSurfaceVariant, fontSize = 14.sp)
                    if (pr != null) vm.tracks.firstOrNull { it.id == pr.first }?.let {
                        Text("Resume: ${it.title}  ·  ${mmss(pr.second)}", color = Red, fontSize = 13.sp,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
        itemsIndexed(here, key = { _, t -> t.id }) { i, t ->
            TrackRow(t, t.id.toString() == vm.current, showNo = true, onLong = { onMenu(t) }) { vm.play(here, i) }
        }
    }
}

fun toast(c: Context, m: String) = Toast.makeText(c, m, Toast.LENGTH_SHORT).show()

fun share(ctx: Context, t: Track) {
    val i = Intent(Intent.ACTION_SEND).apply {
        type = "audio/*"; putExtra(Intent.EXTRA_STREAM, t.uri); addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    ctx.startActivity(Intent.createChooser(i, "Share song"))
}

/** Android 11+: moves the file to the trash after the system asks you to confirm. */
@RequiresApi(30)
fun trashRequest(ctx: Context, t: Track) = IntentSenderRequest.Builder(
    MediaStore.createTrashRequest(ctx.contentResolver, listOf(t.uri), true).intentSender).build()

@RequiresApi(30)
fun trashRequestAll(ctx: Context, l: List<Track>) = IntentSenderRequest.Builder(
    MediaStore.createTrashRequest(ctx.contentResolver, l.map { it.uri }, true).intentSender).build()

@Composable
fun MenuRow(text: String, color: Color = Color.Unspecified, onClick: () -> Unit) {
    Text(text, color = color, fontSize = 17.sp,
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = 14.dp))
}

@Composable
fun TrackMenus(vm: Vm, t: Track?, onClose: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var rename by remember { mutableStateOf<Track?>(null) }
    var info by remember { mutableStateOf<Track?>(null) }
    var pending by remember { mutableStateOf<Track?>(null) }
    val trash = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { r ->
        if (r.resultCode == Activity.RESULT_OK) pending?.let { vm.removeFromQueue(it); scope.launch { vm.load() } }
        pending = null
    }
    if (t != null) AlertDialog(
        onDismissRequest = onClose,
        title = { Text(t.title, maxLines = 2, overflow = TextOverflow.Ellipsis) },
        text = {
            Column {
                MenuRow("Play next") { onClose(); vm.playNext(t); toast(ctx, "Will play next") }
                MenuRow("Add to queue") { onClose(); vm.addToQueue(t); toast(ctx, "Added to queue") }
                MenuRow("Rename") { onClose(); rename = t }
                MenuRow("Share") { onClose(); share(ctx, t) }
                MenuRow("Details") { onClose(); info = t }
                if (Build.VERSION.SDK_INT >= 30) MenuRow("Move to trash", Red) {
                    onClose(); pending = t
                    if (Build.VERSION.SDK_INT >= 30) trash.launch(trashRequest(ctx, t))
                }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClose) { Text("Cancel") } }
    )
    rename?.let { r ->
        var text by remember(r) { mutableStateOf(r.title) }
        AlertDialog(
            onDismissRequest = { rename = null }, title = { Text("Rename") },
            text = {
                Column {
                    OutlinedTextField(text, { text = it }, singleLine = true)
                    Text("Changes the name shown in this app only. Leave it empty to restore the original.",
                        fontSize = 13.sp, color = cs.onSurfaceVariant, modifier = Modifier.padding(top = 8.dp))
                }
            },
            confirmButton = { TextButton({ rename = null; scope.launch { vm.rename(r, text.trim()) } }) { Text("Save") } },
            dismissButton = { TextButton({ rename = null }) { Text("Cancel") } }
        )
    }
    info?.let { i ->
        AlertDialog(
            onDismissRequest = { info = null }, title = { Text(i.title, maxLines = 2, overflow = TextOverflow.Ellipsis) },
            text = {
                Column {
                    listOf("Artist" to i.artist, "Album" to i.album.ifEmpty { "-" },
                        "Track" to (if (i.no > 0) trackNo(i.no) else "-"), "Length" to mmss(i.durationMs),
                        "Folder" to i.folder.ifEmpty { "-" }).forEach { (k, v) ->
                        Text("$k: $v", modifier = Modifier.padding(vertical = 3.dp))
                    }
                }
            },
            confirmButton = { TextButton({ info = null }) { Text("Close") } }
        )
    }
}

@Composable
fun Cover(bmp: ImageBitmap, size: Dp) {
    Image(bmp, null, Modifier.size(size).clip(RoundedCornerShape(8.dp)), contentScale = ContentScale.Crop)
}

/** Long press on a folder: play it, queue it, rename it, give it a cover, see details or trash its songs. */
@Composable
fun FolderMenus(vm: Vm, folder: String?, onClose: () -> Unit) {
    val ctx = LocalContext.current
    val cs = MaterialTheme.colorScheme
    val scope = rememberCoroutineScope()
    var coverFor by remember { mutableStateOf<String?>(null) }
    var rename by remember { mutableStateOf<String?>(null) }
    var info by remember { mutableStateOf<String?>(null) }
    var pending by remember { mutableStateOf<List<Track>>(emptyList()) }
    fun songs(f: String) = vm.tracks.filter { it.folder == f || it.folder.startsWith("$f/") }.sortedWith(Playlist)
    fun nameOf(f: String) = vm.folderNames[f] ?: f.substringAfterLast('/')
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        val f = coverFor; coverFor = null
        if (uri != null && f != null) scope.launch { vm.setCover(f, uri) }
    }
    val trash = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { r ->
        if (r.resultCode == Activity.RESULT_OK) { pending.forEach { vm.removeFromQueue(it) }; scope.launch { vm.load() } }
        pending = emptyList()
    }
    if (folder != null) {
        val list = songs(folder)
        AlertDialog(
            onDismissRequest = onClose,
            title = { Text(nameOf(folder), maxLines = 2, overflow = TextOverflow.Ellipsis) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    val hasPr = vm.progressOf(folder) != null && list.any { it.folder == folder }
                    if (hasPr) MenuRow("Continue") { onClose(); vm.resume(folder) }
                    MenuRow("Play") { onClose(); vm.play(list, 0) }
                    MenuRow("Shuffle play") { onClose(); vm.play(list.shuffled(), 0) }
                    MenuRow("Play next") { onClose(); vm.playNextAll(list); toast(ctx, "Will play next") }
                    MenuRow("Add to queue") { onClose(); vm.addAll(list); toast(ctx, "Added to queue") }
                    MenuRow("Rename") { onClose(); rename = folder }
                    MenuRow("Choose cover image") {
                        coverFor = folder; onClose()
                        pick.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                    }
                    if (vm.hasCover(folder)) MenuRow("Remove cover") { vm.clearCover(folder); onClose() }
                    MenuRow("Details") { onClose(); info = folder }
                    if (hasPr) MenuRow("Forget my place") { vm.clearProgress(folder); onClose() }
                    if (Build.VERSION.SDK_INT >= 30) MenuRow("Move all songs to trash", Red) {
                        onClose(); pending = list
                        if (Build.VERSION.SDK_INT >= 30) trash.launch(trashRequestAll(ctx, list))
                    }
                }
            },
            confirmButton = {},
            dismissButton = { TextButton(onClose) { Text("Cancel") } }
        )
    }
    rename?.let { f ->
        var text by remember(f) { mutableStateOf(nameOf(f)) }
        AlertDialog(
            onDismissRequest = { rename = null }, title = { Text("Rename folder") },
            text = {
                Column {
                    OutlinedTextField(text, { text = it }, singleLine = true)
                    Text("Changes the name shown in this app only. Leave it empty to restore the original.",
                        fontSize = 13.sp, color = cs.onSurfaceVariant, modifier = Modifier.padding(top = 8.dp))
                }
            },
            confirmButton = { TextButton({ rename = null; vm.renameFolder(f, text.trim()) }) { Text("Save") } },
            dismissButton = { TextButton({ rename = null }) { Text("Cancel") } }
        )
    }
    info?.let { f ->
        val l = songs(f)
        val subCount = l.filter { it.folder != f }.map { it.folder.removePrefix("$f/").substringBefore('/') }.toSet().size
        AlertDialog(
            onDismissRequest = { info = null }, title = { Text(nameOf(f), maxLines = 2, overflow = TextOverflow.Ellipsis) },
            text = {
                Column {
                    listOf("Songs" to "${l.size}", "Subfolders" to "$subCount", "Total length" to hm(l.sumOf { it.durationMs }),
                        "Location" to f.ifEmpty { "-" }).forEach { (k, v) ->
                        Text("$k: $v", modifier = Modifier.padding(vertical = 3.dp))
                    }
                }
            },
            confirmButton = { TextButton({ info = null }) { Text("Close") } }
        )
    }
}

@Composable
fun PlayerPanel(vm: Vm, modifier: Modifier) {
    val cs = MaterialTheme.colorScheme
    val c = vm.controller
    val t = vm.tracks.firstOrNull { it.id.toString() == vm.current }
    var pos by remember { mutableLongStateOf(0L) }
    var drag by remember { mutableStateOf<Float?>(null) }
    LaunchedEffect(c, vm.current) {
        while (true) { if (drag == null && c != null) pos = c.currentPosition; delay(500) }
    }
    val dur = (t?.durationMs ?: 0L).coerceAtLeast(1L)
    val d = drag
    val shown = if (d != null) (d * dur).toLong() else pos
    Column(modifier.fillMaxWidth().clip(RoundedCornerShape(24.dp)).background(cs.surface)
        .border(1.5.dp, cs.outline, RoundedCornerShape(24.dp)).padding(16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            val cover = remember(t?.folder, vm.coverVersion) { t?.let { vm.coverOf(it.folder) } }
            if (cover != null) { Cover(cover, 52.dp); Spacer(Modifier.width(12.dp)) }
            Column(Modifier.weight(1f)) {
                Text(t?.title ?: "", fontSize = 18.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(t?.artist ?: "", color = cs.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        Slider(value = d ?: (pos.toFloat() / dur).coerceIn(0f, 1f), onValueChange = { drag = it },
            onValueChangeFinished = { drag?.let { f -> c?.seekTo((f * dur).toLong()) }; drag = null },
            colors = SliderDefaults.colors(thumbColor = Red, activeTrackColor = cs.onBackground, inactiveTrackColor = cs.outline))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(mmss(shown), fontSize = 12.sp, color = cs.onSurfaceVariant)
            Text(mmss(dur), fontSize = 12.sp, color = cs.onSurfaceVariant)
        }
        Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically) {
            Pill("Prev") { c?.seekToPrevious() }
            Box(Modifier.clip(RoundedCornerShape(50)).background(cs.onBackground)
                .clickable { if (c != null) { if (vm.playing) c.pause() else c.play() } }
                .padding(horizontal = 36.dp, vertical = 14.dp)) {
                Text(if (vm.playing) "Pause" else "Play", color = cs.background, fontWeight = FontWeight.SemiBold)
            }
            Pill("Next") { c?.seekToNext() }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Pill(if (vm.shuffle) "Shuffle on" else "Shuffle off", vm.shuffle) { c?.shuffleModeEnabled = !vm.shuffle }
            Pill(when (vm.repeat) { Player.REPEAT_MODE_ALL -> "Repeat all"; Player.REPEAT_MODE_ONE -> "Repeat one"; else -> "Repeat off" },
                vm.repeat != Player.REPEAT_MODE_OFF) {
                c?.repeatMode = when (vm.repeat) {
                    Player.REPEAT_MODE_OFF -> Player.REPEAT_MODE_ALL
                    Player.REPEAT_MODE_ALL -> Player.REPEAT_MODE_ONE
                    else -> Player.REPEAT_MODE_OFF
                }
            }
        }
    }
}