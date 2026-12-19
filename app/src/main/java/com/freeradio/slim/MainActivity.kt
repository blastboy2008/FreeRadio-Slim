@file:OptIn(androidx.media3.common.util.UnstableApi::class)

package com.freeradio.slim

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.compose.rememberLauncherForActivityResult
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.foundation.text.KeyboardOptions
import org.json.JSONArray
import org.json.JSONObject
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.MoreExecutors
import kotlinx.coroutines.*
import java.util.concurrent.Executors

private val Bg = Color(0xFF101216)
private val Panel = Color(0xFF1A1E25)
private val Accent = Color(0xFF8A83D8)
private val Muted = Color(0xFF9BA2AE)

class MainActivity : ComponentActivity() {
    private val askNotifications = registerForActivityResult(ActivityResultContracts.RequestPermission()) {}
    private val askAudio = registerForActivityResult(ActivityResultContracts.RequestPermission()) {}
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            askNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
        val audioPermission = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_AUDIO else Manifest.permission.READ_EXTERNAL_STORAGE
        if (checkSelfPermission(audioPermission) != PackageManager.PERMISSION_GRANTED) askAudio.launch(audioPermission)
        startService(Intent(this, RadioPlaybackService::class.java))
        setContent { FreeRadioApp(this) }
    }
}

@Composable
private fun FreeRadioApp(context: Context) {
    val repo = remember { RadioBrowserRepository() }
    val executor = remember { Executors.newSingleThreadExecutor() }
    val scope = rememberCoroutineScope()
    var stations by remember { mutableStateOf<List<Station>>(emptyList()) }
    var selectedGenre by remember { mutableStateOf("Все") }
    var search by remember { mutableStateOf("") }
    var current by remember { mutableStateOf<Station?>(null) }
    val prefs = remember { context.getSharedPreferences("freeradio_user_data", Context.MODE_PRIVATE) }
    var favorites by remember {
        mutableStateOf(prefs.getStringSet("favorites", emptySet())?.toSet() ?: emptySet())
    }
    var customStations by remember {
        mutableStateOf(loadCustomStations(prefs))
    }
    var showMine by remember { mutableStateOf(false) }
    var showAddDialog by remember { mutableStateOf(false) }
    var tab by remember { mutableStateOf("Радио") }
    var status by remember { mutableStateOf("Загружаем каталог…") }
    var controller by remember { mutableStateOf<MediaController?>(null) }
    var eq by remember { mutableStateOf(false) }
    val genres = remember { listOf("Все") + repo.genres() }
    val importPlaylist = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) {
            scope.launch {
                try {
                    val content = withContext(Dispatchers.IO) {
                        context.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
                            ?: error("Не удалось прочитать файл")
                    }
                    val imported = parsePlaylist(content)
                    if (imported.isEmpty()) status = "В файле не найдено ссылок на радио"
                    else {
                        customStations = (customStations + imported).distinctBy { it.url }
                        saveCustomStations(prefs, customStations)
                        showMine = true
                        status = "Импортировано станций: \${imported.size}"
                    }
                } catch (e: Exception) { status = "Ошибка импорта: \${e.message}" }
            }
        }
    }

    DisposableEffect(context) {
        val token = SessionToken(context, ComponentName(context, RadioPlaybackService::class.java))
ponentName(context, RadioPlaybackService::class.java))
        val future = MediaController.Builder(context, token).buildAsync()
        future.addListener({ controller = future.get() }, MoreExecutors.directExecutor())
        onDispose { MediaController.releaseFuture(future); executor.shutdown() }
    }
    fun refresh() {
        status = "Обновление каталога…"
        executor.execute {
            try {
                val result = repo.loadStations(if (selectedGenre == "Все") null else selectedGenre, search)
                scope.launch { stations = result; status = "Найдено станций: \${result.size}" }
            } catch (e: Exception) { scope.launch { status = e.message ?: "Ошибка загрузки" } }
        }
    }
    LaunchedEffect(selectedGenre, search) { refresh() }

    MaterialTheme(colorScheme = darkColorScheme(
        background = Bg, surface = Panel, primary = Accent, secondary = Color(0xFF77B9C9),
        onBackground = Color(0xFFE9EAF0), onSurface = Color(0xFFE9EAF0)
    )) {
        Scaffold(containerColor = Bg, bottomBar = {
            NavigationBar(containerColor = Panel) {
                listOf("Радио", "Избранное", "Музыка", "Настройки").forEach { label ->
                    NavigationBarItem(selected = tab == label, onClick = { tab = label },
                        icon = { Icon(when(label) { "Радио" -> Icons.Default.Radio; "Избранное" -> Icons.Default.Favorite; "Музыка" -> Icons.Default.LibraryMusic; else -> Icons.Default.Tune }, null) },
                        label = { Text(label) })
                }
            }
        }) { pad ->
            Column(Modifier.fillMaxSize().padding(pad).padding(horizontal = 16.dp)) {
                Row(Modifier.fillMaxWidth().padding(top = 18.dp, bottom = 12.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Column { Text("FreeRadio-Slim", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold); Text("Музыка без лишнего", color = Muted, style = MaterialTheme.typography.labelMedium) }
                    IconButton(onClick = { refresh() }) { Icon(Icons.Default.Refresh, "Обновить") }
                }
                when (tab) {
                    "Радио" -> {
                        OutlinedTextField(search, { search = it }, Modifier.fillMaxWidth(), placeholder = { Text("Поиск станции") }, leadingIcon = { Icon(Icons.Default.Search, null) }, singleLine = true)
                        Spacer(Modifier.height(8.dp))
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FilterChip(selected = !showMine, onClick = { showMine = false }, label = { Text("Каталог") })
                            FilterChip(selected = showMine, onClick = { showMine = true }, label = { Text("Мои станции") })
                            Spacer(Modifier.weight(1f))
                            FilledTonalIconButton(onClick = { importPlaylist.launch(arrayOf("audio/x-mpegurl", "application/vnd.apple.mpegurl", "audio/mpegurl", "text/plain", "*/*")) }) { Icon(Icons.Default.FileOpen, "Импортировать M3U/PLS") }
                            FilledTonalIconButton(onClick = { showAddDialog = true }) { Icon(Icons.Default.Add, "Добавить радио") }
                        }
                        if (!showMine) androidx.compose.foundation.lazy.LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            items(genres) { genre -> FilterChip(selected = selectedGenre == genre, onClick = { selectedGenre = genre }, label = { Text(genre) }) }
                        }
                        Text(status, color = Muted, style = MaterialTheme.typography.labelSmall, modifier = Modifier.padding(vertical = 8.dp))
                        val visibleStations = if (showMine) customStations.filter {
                            search.isBlank() || it.name.contains(search, true) || it.url.contains(search, true)
                        } else stations
                        StationList(visibleStations, current, favorites, { station ->
                            current = station
                            controller?.let { c ->
                                c.setMediaItem(androidx.media3.common.MediaItem.Builder().setUri(station.url).setMediaId(station.id)
                                    .setMediaMetadata(androidx.media3.common.MediaMetadata.Builder().setTitle(station.name).setArtist(station.country.ifBlank { station.genre }).build()).build())
                                c.prepare(); c.play()
                            }
                        }, { station ->
                            favorites = if (station.id in favorites) favorites - station.id else favorites + station.id
                            prefs.edit().putStringSet("favorites", favorites).apply()
                        })
                        if (showMine && customStations.isEmpty()) Text("Добавьте свою радиостанцию по прямой ссылке на аудиопоток.", color = Muted)
                    }
                    "Избранное" -> StationList((stations + customStations).distinctBy { it.id }.filter { it.id in favorites }, current, favorites, { s -> current=s; controller?.setMediaItem(androidx.media3.common.MediaItem.Builder().setUri(s.url).setMediaId(s.id).setMediaMetadata(androidx.media3.common.MediaMetadata.Builder().setTitle(s.name).setArtist(s.country.ifBlank { s.genre }).build()).build()); controller?.prepare(); controller?.play() }, { station ->
                        favorites = if (station.id in favorites) favorites - station.id else favorites + station.id
                        prefs.edit().putStringSet("favorites", favorites).apply()
                    })
                    "Музыка" -> LocalMusicScreen(context, controller)
                    else -> SettingsScreen(context)
                }
                if (showAddDialog) {
                    AddStationDialog(
                        onDismiss = { showAddDialog = false },
                        onAdd = { name, url, genre ->
                            val station = Station(
                                id = "custom:" + url.hashCode().toString(),
                                name = name,
                                url = url,
                                genre = genre.ifBlank { "Моя станция" }
                            )
                            customStations = (customStations.filterNot { it.url == url } + station)
                            saveCustomStations(prefs, customStations)
                            showMine = true
                            showAddDialog = false
                        }
                    )
                }
                current?.let { station ->
                    Spacer(Modifier.height(8.dp))
                    Surface(color = Panel, shape = RoundedCornerShape(18.dp), modifier = Modifier.fillMaxWidth()) {
                        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Default.GraphicEq, null, tint = Accent, modifier = Modifier.size(34.dp))
                            Column(Modifier.weight(1f).padding(horizontal = 10.dp)) {
                                Text(station.name, fontWeight = FontWeight.SemiBold, maxLines = 1)
                                Text(station.country.ifBlank { station.genre }, color = Muted, style = MaterialTheme.typography.labelSmall)
                            }
                            IconButton(onClick = { if (controller?.isPlaying == true) controller?.pause() else controller?.play() }) {
                                Icon(if (controller?.isPlaying == true) Icons.Default.Pause else Icons.Default.PlayArrow, "Воспроизведение")
                            }
                        }
                    }
                }
            }
        }
    }
}



private fun parsePlaylist(content: String): List<Station> {
    val lines = content.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
    val result = mutableListOf<Station>()
    var pendingName: String? = null
    lines.forEach { line ->
        when {
            line.startsWith("#EXTINF", true) -> pendingName = line.substringAfterLast(',').trim().ifBlank { "Моя станция" }
            line.startsWith("File", true) && line.contains("=") -> {
                val url = line.substringAfter("=").trim()
                if (url.startsWith("http://") || url.startsWith("https://")) {
                    val titleLine = lines.firstOrNull { it.startsWith("Title", true) && it.substringBefore("=").substringAfter("Title").trim() == line.substringBefore("=").substringAfter("File").trim() }
                    val title = titleLine?.substringAfter("=")?.trim().orEmpty().ifBlank { pendingName ?: url }
                    result.add(Station("custom:" + url.hashCode(), title, url, "Импортированный плейлист"))
                    pendingName = null
                }
            }
            (line.startsWith("http://") || line.startsWith("https://")) -> {
                result.add(Station("custom:" + line.hashCode(), pendingName ?: line, line, "Импортированный плейлист"))
                pendingName = null
            }
        }
    }
    return result.distinctBy { it.url }
}

private fun loadCustomStations(prefs: android.content.SharedPreferences): List<Station> {
    return try {
        val array = JSONArray(prefs.getString("custom_stations", "[]"))
        (0 until array.length()).mapNotNull { i ->
            val o = array.optJSONObject(i) ?: return@mapNotNull null
            Station(o.getString("id"), o.getString("name"), o.getString("url"),
                o.optString("genre", "Моя станция"), o.optString("country", ""))
        }
    } catch (_: Exception) { emptyList() }
}

private fun saveCustomStations(prefs: android.content.SharedPreferences, stations: List<Station>) {
    val array = JSONArray()
    stations.forEach { station ->
    array.put(JSONObject().put("id", station.id).put("name", station.name)
            .put("url", station.url).put("genre", station.genre).put("country", station.country))
    }
    prefs.edit().putString("custom_stations", array.toString()).apply()
}

@Composable
private fun AddStationDialog(onDismiss: () -> Unit, onAdd: (String, String, String) -> Unit) {
    var name by remember { mutableStateOf("") }
    var url by remember { mutableStateOf("") }
    var genre by remember { mutableStateOf("Моя станция") }
    var error by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Добавить радиостанцию") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Вставьте прямую ссылку на аудиопоток (HTTP или HTTPS). Ссылки на веб-страницы радиостанций не подойдут.", color = Muted)
                OutlinedTextField(name, { name = it }, label = { Text("Название") }, singleLine = true)
                OutlinedTextField(url, { url = it }, label = { Text("Ссылка на поток") }, singleLine = true)
                OutlinedTextField(genre, { genre = it }, label = { Text("Жанр / метка") }, singleLine = true)
                if (error.isNotBlank()) Text(error, color = MaterialTheme.colorScheme.error)
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val normalized = url.trim()
                if (name.isBlank()) error = "Введите название станции"
                else if (!(normalized.startsWith("https://") || normalized.startsWith("http://"))) error = "Нужна прямая ссылка http:// или https://"
                else onAdd(name.trim(), normalized, genre.trim())
            }) { Text("Добавить") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Отмена") } }
    )
}

@Composable
private fun StationList(items: List<Station>, current: Station?, favorites: Set<String>, play: (Station)->Unit, favorite: (Station)->Unit) {
    LazyColumn(verticalArrangement = Arrangement.spacedBy(7.dp)) {
        items(items, key = { it.id }) { s ->
            Surface(color = if (current?.id == s.id) Color(0xFF29283B) else Panel, shape = RoundedCornerShape(14.dp), modifier = Modifier.fillMaxWidth().clickable { play(s) }) {
                Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.Radio, null, tint = Accent)
                    Column(Modifier.weight(1f).padding(horizontal = 10.dp)) {
                        Text(s.name, fontWeight = FontWeight.Medium, maxLines = 1)
                        Text(listOf(s.country, s.genre, if (s.bitrate > 0) "\${s.bitrate} kbps" else "").filter { it.isNotBlank() }.joinToString(" • "), color = Muted, style = MaterialTheme.typography.labelSmall, maxLines = 1)
                    }
                    IconButton(onClick = { favorite(s) }) { Icon(if (s.id in favorites) Icons.Default.Favorite else Icons.Default.FavoriteBorder, "В избранное", tint = if (s.id in favorites) Accent else Muted) }
                }
            }
        }
    }
}

@Composable
private fun LocalMusicScreen(context: Context, controller: MediaController?) {
    var tracks by remember { mutableStateOf<List<TrackFile>>(emptyList()) }
    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) {
            val list = mutableListOf<TrackFile>()
            val collection = android.provider.MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
            val projection = arrayOf(android.provider.MediaStore.Audio.Media._ID, android.provider.MediaStore.Audio.Media.TITLE, android.provider.MediaStore.Audio.Media.ARTIST, android.provider.MediaStore.Audio.Media.ALBUM)
            context.contentResolver.query(collection, projection, "\${android.provider.MediaStore.Audio.Media.IS_MUSIC}=1", null, "\${android.provider.MediaStore.Audio.Media.TITLE} ASC")?.use { c ->
                while (c.moveToNext()) {
                    val id = c.getLong(0); val uri = android.content.ContentUris.withAppendedId(collection, id).toString()
                    list.add(TrackFile(uri, c.getString(1) ?: "Без названия", c.getString(2) ?: "Неизвестный исполнитель", c.getString(3) ?: ""))
                }
            }
            tracks = list
        }
    }
    Text("Музыка на устройстве", style = MaterialTheme.typography.titleLarge)
    if (tracks.isEmpty()) Text("Музыкальные файлы появятся здесь после предоставления доступа.", color = Muted)
    LazyColumn { items(tracks) { track ->
        ListItem(headlineContent = { Text(track.title) }, supportingContent = { Text(track.artist) }, leadingContent = { Icon(Icons.Default.MusicNote, null) },
            modifier = Modifier.clickable {
                controller?.setMediaItem(androidx.media3.common.MediaItem.fromUri(track.uri)); controller?.prepare(); controller?.play()
            })
    } }
}

@Composable
private fun SettingsScreen() {
    var buffer by remember { mutableFloatStateOf(5f) }
    var bass by remember { mutableFloatStateOf(0f) }
    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Text("Настройки звука", style = MaterialTheme.typography.titleLarge)
        Text("Целевой буфер: \${buffer.toInt()} секунд")
        Slider(value = buffer, onValueChange = { buffer = it }, valueRange = 5f..60f, steps = 1)
        Text("Усиление низких частот")
        Slider(value = bass, onValueChange = { bass = it }, valueRange = 0f..100f)
        Text("Эквалайзер и Bass Boost будут подключены к системному AudioEffect при доступности на устройстве.", color = Muted)
        Text("Буферизация: 5 → 20 → 60 секунд при проблемах сети.", color = Muted)
        Divider(color = Color(0xFF30343D), modifier = Modifier.padding(vertical = 6.dp))
        Text("Обновление приложения", style = MaterialTheme.typography.titleLarge)
        var updateMessage by remember { mutableStateOf("Проверяйте наличие новых версий вручную.") }
        var updateInfo by remember { mutableStateOf<AppUpdate?>(null) }
        var busy by remember { mutableStateOf(false) }
        var progress by remember { mutableIntStateOf(0) }
        val scope = rememberCoroutineScope()
        Button(
            enabled = !busy,
            onClick = {
                busy = true
                updateMessage = "Проверяем обновления…"
                scope.launch {
                    try {
                        val found = withContext(Dispatchers.IO) { AppUpdater(context).check() }
                        updateInfo = found
                        updateMessage = if (found == null) "У вас установлена последняя версия." else "Доступна версия \${found.versionName}"
                    } catch (e: Exception) {
                        updateMessage = "Ошибка проверки: \${e.message}"
                    } finally { busy = false }
                }
            },
            modifier = Modifier.fillMaxWidth()
        ) { Icon(Icons.Default.SystemUpdate, null); Spacer(Modifier.width(8.dp)); Text("Проверить обновления") }
        updateInfo?.let { update ->
            Text(update.notes, color = Muted)
            Button(enabled = !busy, onClick = {
                busy = true; progress = 0; updateMessage = "Скачивание обновления…"
                scope.launch {
                    try {
                        withContext(Dispatchers.IO) {
                            AppUpdater(context).downloadAndInstall(update) { value ->
                                scope.launch { progress = value }
                            }
                        }
                        updateMessage = "APK скачан. Следуйте системным инструкциям установки."
                    } catch (e: Exception) {
                        updateMessage = e.message ?: "Не удалось установить обновление"
                    } finally { busy = false }
                }
            }, modifier = Modifier.fillMaxWidth()) {
                Icon(Icons.Default.Download, null); Spacer(Modifier.width(8.dp)); Text("Скачать и установить")
            }
            if (busy) LinearProgressIndicator(progress = { progress / 100f }, modifier = Modifier.fillMaxWidth())
        }
        Text(updateMessage, color = Muted, style = MaterialTheme.typography.bodySmall)
        Text("Для работы обновлений нужно разместить update.json и APK на HTTPS-сервере и заменить UPDATE_MANIFEST_URL в AppUpdater.kt. Обновление должно быть подписано тем же ключом, что и установленная версия.", color = Muted, style = MaterialTheme.typography.bodySmall)
    }
}
