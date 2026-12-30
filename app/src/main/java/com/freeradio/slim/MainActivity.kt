package com.freeradio.slim

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import androidx.core.net.toUri
import androidx.core.content.edit
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.MoreExecutors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.util.concurrent.Executors

private val AppBackground = Color(0xFF101216)
private val AppPanel = Color(0xFF1A1E25)
private val AppAccent = Color(0xFF8A83D8)
private val AppMuted = Color(0xFF9BA2AE)
private val OfflineGray = Color(0xFF363A40)
private const val DAY_MS = 24L * 60L * 60L * 1000L

@androidx.media3.common.util.UnstableApi
class MainActivity : ComponentActivity() {
    private val askNotifications = registerForActivityResult(ActivityResultContracts.RequestPermission()) {}
    private val askAudio = registerForActivityResult(ActivityResultContracts.RequestPermission()) {}

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            askNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        val audioPermission = if (Build.VERSION.SDK_INT >= 33) {
            Manifest.permission.READ_MEDIA_AUDIO
        } else {
            Manifest.permission.READ_EXTERNAL_STORAGE
        }
        if (checkSelfPermission(audioPermission) != PackageManager.PERMISSION_GRANTED) {
            askAudio.launch(audioPermission)
        }

        RadioHealthScheduler.schedule(this)
        RadioCatalogSyncScheduler.schedule(this)
        startService(Intent(this, RadioPlaybackService::class.java))
        setContent { FreeRadioApp(this) }
    }
}

@androidx.media3.common.util.UnstableApi
@Composable
private fun FreeRadioApp(context: Context) {
    val repo = remember { RadioBrowserRepository() }
    val executor = remember { Executors.newSingleThreadExecutor() }
    val scope = rememberCoroutineScope()
    val prefs = remember { context.getSharedPreferences(RadioStationStore.PREFS, Context.MODE_PRIVATE) }

    var language by remember { mutableStateOf(prefs.getString("language", "ru") ?: "ru") }
    var stations by remember { mutableStateOf<List<Station>>(emptyList()) }
    var knownStations by remember { mutableStateOf(RadioStationStore.readStationsByIds(context, RadioStationStore.readFavorites(context))) }
    var countries by remember { mutableStateOf<List<RadioCountry>>(emptyList()) }
    var selectedCountryCode by remember { mutableStateOf(prefs.getString("selected_country_code", "") ?: "") }
    var selectedCountry by remember { mutableStateOf<RadioCountry?>(null) }
    var countryDialogOpen by remember { mutableStateOf(false) }
    var countrySearch by remember { mutableStateOf("") }
    var selectedGenre by remember { mutableStateOf(prefs.getString("selected_genre", "") ?: "") }
    var search by remember { mutableStateOf(prefs.getString("station_search", "") ?: "") }
    var current by remember { mutableStateOf<Station?>(null) }
    var playQueue by remember { mutableStateOf<List<Station>>(emptyList()) }
    var liveTrackTitle by remember { mutableStateOf("") }
    var liveTrackArtist by remember { mutableStateOf("") }
    var favorites by remember { mutableStateOf(RadioStationStore.readFavorites(context)) }
    var customStations by remember { mutableStateOf(RadioStationStore.readCustomStations(context)) }
    var health by remember { mutableStateOf(RadioStationStore.readHealth(context)) }
    var showMine by remember { mutableStateOf(prefs.getBoolean("show_my_stations", false)) }
    var showAddDialog by remember { mutableStateOf(false) }
    var tab by remember { mutableStateOf(prefs.getString("selected_tab", "radio") ?: "radio") }
    var status by remember { mutableStateOf(tr(language, "loading")) }
    var controller by remember { mutableStateOf<MediaController?>(null) }
    var genres by remember { mutableStateOf(repo.genres(language)) }
    var nextCatalogOffset by remember { mutableIntStateOf(0) }
    var canLoadMore by remember { mutableStateOf(false) }
    var loadingMore by remember { mutableStateOf(false) }
    var catalogTotalCount by remember { mutableIntStateOf(0) }
    var lastCatalogSyncAt by remember { mutableLongStateOf(prefs.getLong("catalog_last_sync_at", 0L)) }
    var termsAccepted by remember {
        mutableStateOf(prefs.getString("accepted_terms_version", "") == "1.0.5")
    }

    val importPlaylist = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            scope.launch {
                try {
                    val playlistText = withContext(Dispatchers.IO) {
                        context.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
                            ?: error("Cannot read selected file")
                    }
                    val imported = parsePlaylist(playlistText, language)
                    if (imported.isEmpty()) {
                        status = tr(language, "playlist_no_urls")
                    } else {
                        customStations = (customStations + imported).distinctBy { it.url }
                        RadioStationStore.saveCustomStations(context, customStations)
                        showMine = true
                        prefs.edit { putBoolean("show_my_stations", true) }
                        knownStations = RadioStationStore.readStationsByIds(context, favorites)
                        status = tr(language, "playlist_imported", "count" to imported.size.toString())
                    }
                } catch (error: Exception) {
                    status = tr(language, "playlist_error", "error" to (error.message ?: ""))
                }
            }
        }
    }

    DisposableEffect(context) {
        val token = SessionToken(context, ComponentName(context, RadioPlaybackService::class.java))
        val future = MediaController.Builder(context, token).buildAsync()
        future.addListener(
            { controller = runCatching { future.get() }.getOrNull() },
            MoreExecutors.directExecutor()
        )
        onDispose {
            MediaController.releaseFuture(future)
            executor.shutdown()
        }
    }

    DisposableEffect(controller) {
        val mediaController = controller
        if (mediaController != null && playQueue.isEmpty()) {
            val mediaId = mediaController.currentMediaItem?.mediaId.orEmpty()
            if (mediaId.isNotBlank()) {
                scope.launch {
                    val restored = withContext(Dispatchers.IO) {
                        RadioStationStore.readStationsByIds(context, setOf(mediaId)).firstOrNull()
                    }
                    if (restored != null) current = restored
                }
            }
        }
        if (mediaController == null) {
            onDispose { }
        } else {
            val listener = object : Player.Listener {
                override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                    liveTrackTitle = mediaItem?.mediaMetadata?.title?.toString().orEmpty()
                    liveTrackArtist = mediaItem?.mediaMetadata?.artist?.toString().orEmpty()
                    val mediaId = mediaItem?.mediaId.orEmpty()
                    if (mediaId.isNotBlank()) {
                        current = playQueue.firstOrNull { it.id == mediaId } ?: current
                        scope.launch {
                            val found = withContext(Dispatchers.IO) {
                                RadioStationStore.readStationsByIds(context, setOf(mediaId)).firstOrNull()
                            }
                            if (found != null) current = found
                        }
                    }
                }

                override fun onMediaMetadataChanged(mediaMetadata: MediaMetadata) {
                    liveTrackTitle = mediaMetadata.title?.toString().orEmpty()
                    liveTrackArtist = mediaMetadata.artist?.toString().orEmpty()
                }

                override fun onPlaybackStateChanged(playbackState: Int) {
                    val mediaId = mediaController.currentMediaItem?.mediaId.orEmpty()
                    if (mediaId.isBlank()) return
                    if (playbackState == Player.STATE_READY) {
                        scope.launch {
                            val now = System.currentTimeMillis()
                            withContext(Dispatchers.IO) {
                                RadioStationStore.saveHealth(
                                    context,
                                    mapOf(mediaId to StationHealth(working = true, failedSince = 0L, lastCheckedAt = now))
                                )
                                RadioStationStore.readHealth(context)
                            }.also { health = it }
                        }
                    }
                }

                override fun onPlayerError(error: PlaybackException) {
                    val mediaId = mediaController.currentMediaItem?.mediaId.orEmpty()
                    if (mediaId.isBlank()) return
                    scope.launch {
                        val now = System.currentTimeMillis()
                        val updated = withContext(Dispatchers.IO) {
                            val previous = RadioStationStore.readHealth(context, setOf(mediaId))[mediaId]
                            val failedSince = previous?.failedSince?.takeIf { it > 0L } ?: now
                            RadioStationStore.saveHealth(
                                context,
                                mapOf(mediaId to StationHealth(working = false, failedSince = failedSince, lastCheckedAt = now))
                            )
                            RadioStationStore.readHealth(context)
                        }
                        health = updated
                    }
                }


            }
            mediaController.addListener(listener)
            onDispose { mediaController.removeListener(listener) }
        }
    }

    fun refreshCatalog() {
        status = tr(language, "loading")
        val genreTag = selectedGenre.takeIf { it.isNotBlank() }
        val searchText = search
        val countryCode = selectedCountryCode.takeIf { it.isNotBlank() }
        val useCustom = showMine
        val locale = language
        executor.execute {
            try {
                val database = RadioCatalogDatabase.get(context)
                if (database.hasSavedCatalog() && !prefs.getBoolean("catalog_initial_complete", false)) {
                    prefs.edit {
                        putBoolean("catalog_initial_complete", true)
                        if (prefs.getLong("catalog_initial_completed_at", 0L) == 0L) {
                            putLong("catalog_initial_completed_at", System.currentTimeMillis())
                        }
                    }
                    RadioCatalogSyncScheduler.schedule(context)
                }
                val removedIds = RadioStationStore.readRemovedStationIds(context)
                val total = if (useCustom) {
                    customStations.count {
                        searchText.isBlank() || it.name.contains(searchText, true) || it.url.contains(searchText, true)
                    }
                } else {
                    database.countStations(countryCode, genreTag, searchText)
                }
                val result = if (useCustom) {
                    customStations.filterNot { it.id in removedIds }
                        .filter {
                            searchText.isBlank() || it.name.contains(searchText, true) || it.url.contains(searchText, true)
                        }
                        .take(100)
                } else {
                    database.queryStations(
                        countryCode = countryCode,
                        genreTag = genreTag,
                        search = searchText,
                        offset = 0,
                        limit = 100
                    ).filterNot { it.id in removedIds }
                }
                val savedFavorites = RadioStationStore.readStationsByIds(context, favorites)
                val states = RadioStationStore.readHealth(context, result.map { it.id }.toSet())
                scope.launch {
                    stations = result
                    knownStations = savedFavorites
                    health = states
                    catalogTotalCount = total
                    nextCatalogOffset = result.size
                    canLoadMore = !useCustom && result.size < total
                    loadingMore = false
                    status = if (total == 0) {
                        tr(locale, "catalog_loading_background")
                    } else {
                        tr(locale, "found_stations", "count" to total.toString())
                    }
                }
            } catch (error: Exception) {
                scope.launch {
                    loadingMore = false
                    status = tr(locale, "catalog_error", "error" to (error.message ?: ""))
                }
            }
        }
    }

    fun loadMoreCatalog() {
        if (loadingMore || !canLoadMore || showMine) return
        loadingMore = true
        val genreTag = selectedGenre.takeIf { it.isNotBlank() }
        val searchText = search
        val countryCode = selectedCountryCode.takeIf { it.isNotBlank() }
        val locale = language
        val offset = nextCatalogOffset
        executor.execute {
            try {
                val database = RadioCatalogDatabase.get(context)
                val removedIds = RadioStationStore.readRemovedStationIds(context)
                val page = database.queryStations(
                    countryCode = countryCode,
                    genreTag = genreTag,
                    search = searchText,
                    offset = offset,
                    limit = 100
                ).filterNot { it.id in removedIds }
                val newHealth = RadioStationStore.readHealth(context, page.map { it.id }.toSet())
                scope.launch {
                    stations = (stations + page).distinctBy { it.url.trim().lowercase() }
                    health = health + newHealth
                    nextCatalogOffset = stations.size
                    canLoadMore = nextCatalogOffset < catalogTotalCount
                    loadingMore = false
                    status = tr(locale, "found_stations", "count" to catalogTotalCount.toString())
                }
            } catch (error: Exception) {
                scope.launch {
                    loadingMore = false
                    status = tr(locale, "catalog_error", "error" to (error.message ?: ""))
                }
            }
        }
    }

    fun playStationFromList(station: Station, stationList: List<Station>) {
        current = station
        liveTrackTitle = station.name
        liveTrackArtist = station.country.ifBlank { station.genre }
        val playlist = (stationList + station).distinctBy { it.url.trim().lowercase() }
        playQueue = playlist
        prefs.edit { putString("last_station_id", station.id) }
        val startIndex = playlist.indexOfFirst { it.url.trim().equals(station.url.trim(), true) }.coerceAtLeast(0)
        controller?.let { mediaController ->
            mediaController.repeatMode = Player.REPEAT_MODE_ALL
            mediaController.setMediaItems(playlist.map { mediaItem(it) }, startIndex, 0L)
            mediaController.prepare()
            mediaController.play()
        }
    }

    fun playRandomRadio() {
        status = tr(language, "random_searching")
        val country = selectedCountryCode.takeIf { it.isNotBlank() }
        val genre = selectedGenre.takeIf { it.isNotBlank() }
        executor.execute {
            try {
                val database = RadioCatalogDatabase.get(context)
                val queue = database.queryRandomWorkingStations(
                    countryCode = country,
                    genreTag = genre,
                    limit = 250
                )
                scope.launch {
                    if (queue.isEmpty()) {
                        status = tr(language, "random_no_stations")
                    } else {
                        playStationFromList(queue.first(), queue)
                        val genreLabel = genre?.let { tag ->
                            genres.firstOrNull { it.tag.equals(tag, true) }?.label ?: tag
                        } ?: tr(language, "all_genres")
                        val countryLabel = selectedCountry?.name
                            ?: countries.firstOrNull { it.code.equals(country, true) }?.name
                        status = tr(
                            language,
                            "random_playing",
                            "genre" to genreLabel
                        ) + (countryLabel?.let { " · $it" } ?: "")
                    }
                }
            } catch (error: Exception) {
                scope.launch { status = tr(language, "catalog_error", "error" to (error.message ?: "")) }
            }
        }
    }

    LaunchedEffect(language) {
        val locale = language
        executor.execute {
            try {
                val loaded = repo.loadCountries(locale)
                val loadedGenres = repo.loadGenreOptions(locale)
                scope.launch {
                    countries = loaded
                    genres = loadedGenres
                    selectedCountry = selectedCountryCode.takeIf { it.isNotBlank() }
                        ?.let { code -> loaded.firstOrNull { it.code == code } }
                }
            } catch (error: Exception) {
                scope.launch {
                    status = tr(locale, "countries_error", "error" to (error.message ?: ""))
                }
            }
        }
    }

    LaunchedEffect(selectedGenre, search, selectedCountryCode, showMine) {
        refreshCatalog()
    }

    LaunchedEffect(Unit) {
        RadioStationStore.mergeKnownStations(context, customStations)
        while (true) {
            kotlinx.coroutines.delay(60_000)
            health = RadioStationStore.readHealth(context)
            customStations = RadioStationStore.readCustomStations(context)
            favorites = RadioStationStore.readFavorites(context)
            knownStations = RadioStationStore.readStationsByIds(context, favorites)
            val removedIds = RadioStationStore.readRemovedStationIds(context)
            stations = stations.filterNot { it.id in removedIds }
            val latestCount = withContext(Dispatchers.IO) {
                RadioCatalogDatabase.get(context).countStations(
                    selectedCountryCode.takeIf { it.isNotBlank() },
                    selectedGenre.takeIf { it.isNotBlank() },
                    search
                )
            }
            val latestSyncAt = prefs.getLong("catalog_last_sync_at", 0L)
            if (latestCount != catalogTotalCount || latestSyncAt != lastCatalogSyncAt) {
                lastCatalogSyncAt = latestSyncAt
                refreshCatalog()
            }
        }
    }

    if (!termsAccepted) {
        AlertDialog(
            onDismissRequest = {},
            title = { Text(if (language == "ru") "Пользовательское соглашение" else "User agreement") },
            text = {
                Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
                    Text(
                        if (language == "ru") {
                            "FreeRadio-Slim — проигрыватель интернет-радио. Приложение предоставляет интерфейс для доступа к потокам и каталогам третьих лиц и не является вещателем или правообладателем этих потоков. Публичный или бесплатный доступ сам по себе не означает отсутствия авторских и смежных прав.\n\n" +
                            "Пользователь может добавлять собственные URL, M3U и иные источники. Пользователь обязан иметь законные основания для доступа к ним и использования.\n\n" +
                            "Разработчик не гарантирует постоянную доступность, точность метаданных или правовой статус сторонних потоков. При получении обоснованной жалобы спорная запись может быть проверена и отключена. Соглашение не ограничивает права потребителей и ответственность, которую нельзя ограничить законом."
                        } else {
                            "FreeRadio-Slim is an internet radio player providing access to third-party streams and catalogues. Public or free access does not automatically mean a stream is free of copyright or related rights. Users may add their own URLs and playlists and must have lawful grounds to access and use them. Third-party availability and metadata are not guaranteed. Substantiated complaints may lead to an entry being disabled. Nothing here limits consumer rights or liability that cannot be excluded by law."
                        }
                    )
                }
            },
            confirmButton = {
                Button(onClick = {
                    prefs.edit { putString("accepted_terms_version", "1.0.5") }
                    termsAccepted = true
                }) { Text(if (language == "ru") "Принимаю" else "I agree") }
            }
        )
    }

    MaterialTheme(
        colorScheme = darkColorScheme(
            background = AppBackground,
            surface = AppPanel,
            primary = AppAccent,
            secondary = Color(0xFF77B9C9),
            onBackground = Color(0xFFE9EAF0),
            onSurface = Color(0xFFE9EAF0)
        ),
        shapes = Shapes(
            extraSmall = RoundedCornerShape(8.dp),
            small = RoundedCornerShape(12.dp),
            medium = RoundedCornerShape(16.dp),
            large = RoundedCornerShape(20.dp),
            extraLarge = RoundedCornerShape(24.dp)
        )
    ) {
        Scaffold(
            containerColor = AppBackground,
            bottomBar = {
                Column {
                    current?.let { station ->
                        Surface(
                            color = AppPanel,
                            shape = RoundedCornerShape(18.dp),
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 6.dp)
                        ) {
                            Row(
                                Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Icon(Icons.Default.GraphicEq, null, tint = AppAccent, modifier = Modifier.size(28.dp))
                                Column(Modifier.weight(1f).clickable { tab = "radio" }) {
                                    Text(station.name, maxLines = 1, fontWeight = FontWeight.SemiBold)
                                    Text(
                                        liveTrackTitle.takeIf { it.isNotBlank() && !it.equals(station.name, true) }
                                            ?: station.country.ifBlank { station.genre },
                                        color = AppMuted,
                                        maxLines = 1,
                                        style = MaterialTheme.typography.labelSmall
                                    )
                                }
                                IconButton(
                                    onClick = {
                                        val updated = if (station.id in favorites) favorites - station.id else favorites + station.id
                                        favorites = updated
                                        RadioStationStore.saveFavorites(context, updated)
                                        knownStations = RadioStationStore.readStationsByIds(context, updated)
                                    }
                                ) {
                                    Icon(
                                        if (station.id in favorites) Icons.Default.Favorite else Icons.Default.FavoriteBorder,
                                        tr(language, "favorite"),
                                        tint = if (station.id in favorites) AppAccent else AppMuted
                                    )
                                }
                                IconButton(
                                    enabled = playQueue.isNotEmpty(),
                                    onClick = {
                                        val id = controller?.currentMediaItem?.mediaId.orEmpty()
                                        val index = playQueue.indexOfFirst { it.id == id }
                                        val target = if (index > 0) playQueue[index - 1] else playQueue.lastOrNull()
                                        if (target != null) playStationFromList(target, playQueue)
                                    }
                                ) { Icon(Icons.Default.SkipPrevious, tr(language, "previous_station")) }
                                IconButton(
                                    onClick = {
                                        if (controller?.isPlaying == true) controller?.pause() else controller?.play()
                                    }
                                ) {
                                    Icon(
                                        if (controller?.isPlaying == true) Icons.Default.Pause else Icons.Default.PlayArrow,
                                        tr(language, "playback")
                                    )
                                }
                                IconButton(
                                    enabled = playQueue.isNotEmpty(),
                                    onClick = {
                                        val id = controller?.currentMediaItem?.mediaId.orEmpty()
                                        val index = playQueue.indexOfFirst { it.id == id }
                                        if (index >= 0 && index < playQueue.lastIndex) {
                                            playStationFromList(playQueue[index + 1], playQueue)
                                        } else {
                                            status = tr(language, "queue_end_country")
                                            playRandomRadio()
                                        }
                                    }
                                ) { Icon(Icons.Default.SkipNext, tr(language, "next_station")) }
                                IconButton(onClick = { playRandomRadio() }) {
                                    Icon(Icons.Default.Shuffle, tr(language, "random_radio"))
                                }
                            }
                        }
                    }
                    NavigationBar(containerColor = AppPanel) {
                        val navItems = listOf(
                            "radio" to Icons.Default.Radio,
                            "favorites" to Icons.Default.Favorite,
                            "music" to Icons.Default.LibraryMusic,
                            "settings" to Icons.Default.Tune
                        )
                        navItems.forEach { (key, icon) ->
                            NavigationBarItem(
                                selected = tab == key,
                                onClick = { tab = key; prefs.edit { putString("selected_tab", key) } },
                                icon = { Icon(icon, null) },
                                label = { Text(tr(language, key)) }
                            )
                        }
                    }
                }
            }
        ) { padding ->
            Column(
                Modifier.fillMaxSize().padding(padding).padding(horizontal = 12.dp)
            ) {
                Row(
                    Modifier.fillMaxWidth().padding(top = 12.dp, bottom = 8.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column {
                        Text(
                            "FreeRadio-Slim",
                            style = MaterialTheme.typography.headlineSmall,
                            fontWeight = FontWeight.Bold
                        )
                        Text(tr(language, "subtitle"), color = AppMuted, style = MaterialTheme.typography.labelMedium)
                    }
                    IconButton(onClick = { RadioCatalogSyncScheduler.requestIncrementalSync(context); refreshCatalog() }) {
                        Icon(Icons.Default.Refresh, tr(language, "refresh"))
                    }
                }

                when (tab) {
                    "radio" -> {
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            OutlinedTextField(
                                value = search,
                                onValueChange = { search = it; prefs.edit { putString("station_search", it) } },
                                modifier = Modifier.weight(1f),
                                placeholder = { Text(tr(language, "search")) },
                                leadingIcon = { Icon(Icons.Default.Search, null) },
                                singleLine = true,
                                shape = RoundedCornerShape(16.dp)
                            )
                            FilledTonalIconButton(
                                onClick = { playRandomRadio() },
                                modifier = Modifier.size(52.dp)
                            ) {
                                Icon(Icons.Default.Shuffle, tr(language, "random_radio"))
                            }
                        }
                        Spacer(Modifier.height(4.dp))

                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            FilterChip(
                                selected = !showMine,
                                onClick = { showMine = false; prefs.edit { putBoolean("show_my_stations", false) } },
                                label = { Text(tr(language, "catalog")) }
                            )
                            FilterChip(
                                selected = showMine,
                                onClick = { showMine = true; prefs.edit { putBoolean("show_my_stations", true) } },
                                label = { Text(tr(language, "my_stations")) }
                            )
                            Spacer(Modifier.weight(1f))
                            FilledTonalIconButton(
                                onClick = {
                                    importPlaylist.launch(
                                        arrayOf("audio/x-mpegurl", "application/vnd.apple.mpegurl", "audio/mpegurl", "text/plain", "*/*")
                                    )
                                }
                            ) { Icon(Icons.Default.FileOpen, tr(language, "import_playlist")) }
                            FilledTonalIconButton(onClick = { showAddDialog = true }) {
                                Icon(Icons.Default.Add, tr(language, "add_station"))
                            }
                        }

                        if (!showMine) {
                            Row(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                OutlinedButton(onClick = { countryDialogOpen = true }) {
                                    Icon(Icons.Default.Public, null, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text(selectedCountry?.name ?: tr(language, "all_countries"))
                                    Icon(Icons.Default.ArrowDropDown, null)
                                }
                            }
                            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                items(genres, key = { it.tag }) { genre ->
                                    FilterChip(
                                        selected = selectedGenre == genre.tag,
                                        onClick = { selectedGenre = genre.tag; prefs.edit { putString("selected_genre", genre.tag) } },
                                        label = { Text(genre.label) }
                                    )
                                }
                            }
                        }

                        Text(
                            status,
                            color = AppMuted,
                            style = MaterialTheme.typography.labelSmall,
                            modifier = Modifier.padding(vertical = 8.dp)
                        )

                        val visibleStations = if (showMine) {
                            customStations.filter {
                                search.isBlank() || it.name.contains(search, true) || it.url.contains(search, true)
                            }
                        } else {
                            stations
                        }

                        StationList(
                            stations = visibleStations,
                            current = current,
                            favorites = favorites,
                            health = health,
                            language = language,
                            onPlay = { station -> playStationFromList(station, visibleStations) },
                            onFavorite = { station ->
                                favorites = if (station.id in favorites) favorites - station.id else favorites + station.id
                                RadioStationStore.saveFavorites(context, favorites)
                                knownStations = RadioStationStore.readStationsByIds(context, favorites)
                            },
                            onLoadMore = if (!showMine && canLoadMore) ({ loadMoreCatalog() }) else null,
                            isLoadingMore = loadingMore,
                            loadMoreLabel = tr(language, "load_more")
                        )

                        if (showMine && customStations.isEmpty()) {
                            Text(tr(language, "add_station_hint_empty"), color = AppMuted)
                        }
                    }

                    "favorites" -> {
                        val favoriteStations = (knownStations + stations + customStations)
                            .distinctBy { it.url.trim().lowercase() }
                            .filter { it.id in favorites }
                        StationList(
                            stations = favoriteStations,
                            current = current,
                            favorites = favorites,
                            health = health,
                            language = language,
                            onPlay = { station -> playStationFromList(station, favoriteStations) },
                            onFavorite = { station ->
                                favorites = if (station.id in favorites) favorites - station.id else favorites + station.id
                                RadioStationStore.saveFavorites(context, favorites)
                                knownStations = RadioStationStore.readStationsByIds(context, favorites)
                            }
                        )
                    }

                    "music" -> LocalMusicScreen(context, controller, language)
                    else -> SettingsScreen(context, language) { newLanguage ->
                        language = newLanguage
                        prefs.edit { putString("language", newLanguage) }
                    }
                }

                if (showAddDialog) {
                    AddStationDialog(
                        language = language,
                        onDismiss = { showAddDialog = false },
                        onAdd = { name, url, genre ->
                            val station = Station(
                                id = "custom:" + url.hashCode(),
                                name = name,
                                url = url,
                                genre = genre.ifBlank { tr(language, "my_stations") },
                                isCustom = true
                            )
                            customStations = (customStations.filterNot { it.url == url } + station)
                            RadioStationStore.saveCustomStations(context, customStations)
                            knownStations = RadioStationStore.readStationsByIds(context, favorites)
                            showMine = true
                            prefs.edit { putBoolean("show_my_stations", true) }
                            showAddDialog = false
                        }
                    )
                }

                if (countryDialogOpen) {
                    CountrySelectDialog(
                        language = language,
                        countries = countries,
                        selectedCountry = selectedCountry,
                        search = countrySearch,
                        onSearchChange = { countrySearch = it },
                        onSelect = {
                            selectedCountry = it
                            selectedCountryCode = it?.code.orEmpty()
                            prefs.edit { putString("selected_country_code", selectedCountryCode) }
                            countryDialogOpen = false
                            countrySearch = ""
                        },
                        onDismiss = {
                            countryDialogOpen = false
                            countrySearch = ""
                        }
                    )
                }


            }
        }
    }
}

private fun mediaItem(station: Station): MediaItem =
    MediaItem.Builder()
        .setUri(station.url)
        .setMediaId(station.id)
        .setMediaMetadata(
            MediaMetadata.Builder()
                .setTitle(station.name)
                .setDisplayTitle(station.name)
                .setArtist(station.country.ifBlank { station.genre })
                .setArtworkUri("android.resource://com.freeradio.slim/drawable/ic_freeradio_launcher".toUri())
                .build()
        )
        .build()

@Composable
private fun StationList(
    stations: List<Station>,
    current: Station?,
    favorites: Set<String>,
    health: Map<String, StationHealth>,
    language: String,
    onPlay: (Station) -> Unit,
    onFavorite: (Station) -> Unit,
    onLoadMore: (() -> Unit)? = null,
    isLoadingMore: Boolean = false,
    loadMoreLabel: String = ""
) {
    val orderedStations = remember(stations, health) {
        stations.sortedWith(
            compareBy<Station> { health[it.id]?.working == false }
                .thenBy { it.name.lowercase() }
        )
    }
    LazyColumn(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        items(orderedStations, key = { it.url }) { station ->
            val isOffline = health[station.id]?.working == false
            val failedSince = health[station.id]?.failedSince ?: 0L
            val failedDays = if (failedSince > 0L) {
                ((System.currentTimeMillis() - failedSince) / DAY_MS).toInt().coerceAtLeast(0)
            } else {
                0
            }
            val baseColor = if (isOffline) OfflineGray else AppPanel
            Surface(
                color = if (current?.id == station.id && !isOffline) Color(0xFF29283B) else baseColor,
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.fillMaxWidth().clickable { onPlay(station) }
            ) {
                Row(Modifier.padding(horizontal = 10.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        Icons.Default.Radio,
                        null,
                        tint = if (isOffline) Color(0xFF8B9098) else AppAccent
                    )
                    Column(Modifier.weight(1f).padding(horizontal = 10.dp)) {
                        Text(
                            station.name,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            color = if (isOffline) Color(0xFFB0B4BB) else Color(0xFFE9EAF0)
                        )
                        Text(
                            listOf(
                                station.country,
                                station.genre,
                                if (station.bitrate > 0) "${station.bitrate} kbps" else "",
                                station.source
                            ).filter { it.isNotBlank() }.joinToString(" • "),
                            color = if (isOffline) Color(0xFF999FA8) else AppMuted,
                            style = MaterialTheme.typography.labelSmall,
                            maxLines = 1
                        )
                        if (isOffline) {
                            Text(
                                "${tr(language, "not_working")} · ${tr(language, "checking_days", "days" to failedDays.toString())}",
                                color = Color(0xFFB9BEC6),
                                style = MaterialTheme.typography.labelSmall
                            )
                        }
                    }
                    IconButton(onClick = { onFavorite(station) }) {
                        Icon(
                            if (station.id in favorites) Icons.Default.Favorite else Icons.Default.FavoriteBorder,
                            tr(language, "favorite"),
                            tint = if (station.id in favorites) AppAccent else AppMuted
                        )
                    }
                }
            }
        }
        if (onLoadMore != null) {
            item(key = "load-more-catalog") {
                TextButton(
                    onClick = onLoadMore,
                    enabled = !isLoadingMore,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    if (isLoadingMore) {
                        CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                    } else {
                        Text(loadMoreLabel)
                    }
                }
            }
        }
    }
}

@Composable
private fun AddStationDialog(
    language: String,
    onDismiss: () -> Unit,
    onAdd: (String, String, String) -> Unit
) {
    var name by remember { mutableStateOf("") }
    var url by remember { mutableStateOf("") }
    var genre by remember { mutableStateOf("") }
    var error by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(tr(language, "add_station_title")) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(tr(language, "direct_url_hint"), color = AppMuted)
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text(tr(language, "station_name")) },
                    singleLine = true
                )
                OutlinedTextField(
                    value = url,
                    onValueChange = { url = it },
                    label = { Text(tr(language, "stream_url")) },
                    singleLine = true
                )
                OutlinedTextField(
                    value = genre,
                    onValueChange = { genre = it },
                    label = { Text(tr(language, "genre_label")) },
                    singleLine = true
                )
                if (error.isNotBlank()) Text(error, color = MaterialTheme.colorScheme.error)
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val normalized = url.trim()
                if (name.isBlank()) error = tr(language, "enter_name")
                else if (!(normalized.startsWith("https://") || normalized.startsWith("http://"))) {
                    error = tr(language, "valid_url")
                } else {
                    onAdd(name.trim(), normalized, genre.trim())
                }
            }) { Text(tr(language, "add")) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(tr(language, "cancel")) } }
    )
}

@Composable
private fun CountrySelectDialog(
    language: String,
    countries: List<RadioCountry>,
    selectedCountry: RadioCountry?,
    search: String,
    onSearchChange: (String) -> Unit,
    onSelect: (RadioCountry?) -> Unit,
    onDismiss: () -> Unit
) {
    val filtered = remember(countries, search) {
        countries.filter { it.name.contains(search, ignoreCase = true) || it.code.contains(search, ignoreCase = true) }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(tr(language, "choose_country")) },
        text = {
            Column(Modifier.heightIn(max = 480.dp)) {
                OutlinedTextField(
                    value = search,
                    onValueChange = onSearchChange,
                    modifier = Modifier.fillMaxWidth(),
                    placeholder = { Text(tr(language, "search_country")) },
                    singleLine = true,
                    leadingIcon = { Icon(Icons.Default.Search, null) }
                )
                LazyColumn(Modifier.weight(1f)) {
                    item {
                        ListItem(
                            leadingContent = {
                                Icon(
                                    if (selectedCountry == null) Icons.Default.RadioButtonChecked else Icons.Default.RadioButtonUnchecked,
                                    null
                                )
                            },
                            modifier = Modifier.clickable { onSelect(null) }
                        ) {
                            Text(tr(language, "all_countries"))
                        }
                    }
                    items(filtered, key = { it.code }) { country ->
                        ListItem(
                            supportingContent = { Text("${country.code} · ${country.stationCount}") },
                            leadingContent = {
                                Icon(
                                    if (selectedCountry?.code == country.code) Icons.Default.RadioButtonChecked else Icons.Default.RadioButtonUnchecked,
                                    null
                                )
                            },
                            modifier = Modifier.clickable { onSelect(country) }
                        ) {
                            Text(country.name)
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(tr(language, "cancel")) } }
    )
}

@Composable
private fun LocalMusicScreen(
    context: Context,
    controller: MediaController?,
    language: String
) {
    var tracks by remember { mutableStateOf<List<TrackFile>>(emptyList()) }
    LaunchedEffect(Unit) {
        tracks = withContext(Dispatchers.IO) {
            val list = mutableListOf<TrackFile>()
            val collection = MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
            val projection = arrayOf(
                MediaStore.Audio.Media._ID,
                MediaStore.Audio.Media.TITLE,
                MediaStore.Audio.Media.ARTIST,
                MediaStore.Audio.Media.ALBUM,
                MediaStore.Audio.Media.DURATION
            )
            context.contentResolver.query(
                collection,
                projection,
                "${MediaStore.Audio.Media.IS_MUSIC}=1 AND ${MediaStore.Audio.Media.DURATION}>=60000",
                null,
                "${MediaStore.Audio.Media.TITLE} ASC"
            )?.use { cursor ->
                while (cursor.moveToNext()) {
                    val id = cursor.getLong(0)
                    val duration = cursor.getLong(4)
                    if (duration < 60_000L) continue
                    val uri = android.content.ContentUris.withAppendedId(collection, id).toString()
                    list += TrackFile(
                        uri = uri,
                        title = cursor.getString(1) ?: tr(language, "untitled"),
                        artist = cursor.getString(2) ?: tr(language, "unknown_artist"),
                        album = cursor.getString(3) ?: "",
                        durationMs = duration
                    )
                }
            }
            list
        }
    }

    Text(tr(language, "local_music_title"), style = MaterialTheme.typography.titleLarge)
    Text(tr(language, "tracks_min_duration"), color = AppMuted, style = MaterialTheme.typography.labelSmall)
    if (tracks.isEmpty()) {
        Text(tr(language, "local_music_empty"), color = AppMuted)
    } else {
        LazyColumn {
            items(tracks, key = { it.uri }) { track ->
                ListItem(
                    supportingContent = { Text(track.artist) },
                    leadingContent = { Icon(Icons.Default.MusicNote, null) },
                    modifier = Modifier.clickable {
                        controller?.setMediaItem(MediaItem.fromUri(track.uri))
                        controller?.prepare()
                        controller?.play()
                    }
                ) {
                    Text(track.title)
                }
            }
        }
    }
}

@Composable
private fun SettingsScreen(
    context: Context,
    language: String,
    onLanguageChanged: (String) -> Unit
) {
    val settingsPrefs = remember(context) {
        context.getSharedPreferences(RadioStationStore.PREFS, Context.MODE_PRIVATE)
    }
    val bufferSliderState = remember(settingsPrefs) {
        SliderState(
            value = settingsPrefs.getFloat("buffer_seconds", 5f).coerceIn(5f, 60f),
            steps = 54,
            trackRange = 5f..60f
        )
    }
    val bassSliderState = remember(settingsPrefs) {
        SliderState(
            value = settingsPrefs.getFloat("bass_boost", 0f).coerceIn(0f, 100f),
            steps = 99,
            trackRange = 0f..100f
        )
    }
    val volumeSliderState = remember(settingsPrefs) {
        SliderState(
            value = settingsPrefs.getFloat("player_volume", 1f).coerceIn(0f, 1f),
            steps = 19,
            trackRange = 0f..1f
        )
    }
    var mobileQualityMode by remember {
        mutableStateOf(settingsPrefs.getString("mobile_stream_quality", "balanced") ?: "balanced")
    }
    var updateMessage by remember { mutableStateOf(tr(language, "updates")) }
    var updateInfo by remember { mutableStateOf<AppUpdate?>(null) }
    var busy by remember { mutableStateOf(false) }
    var progress by remember { mutableIntStateOf(0) }
    var settingsSaveMessage by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()

    val persistSoundSettings = {
        val saved = settingsPrefs.edit()
            .putFloat("buffer_seconds", bufferSliderState.value)
            .putFloat("bass_boost", bassSliderState.value)
            .putFloat("player_volume", volumeSliderState.value)
            .putString("mobile_stream_quality", mobileQualityMode)
            .commit()
        settingsSaveMessage = tr(language, if (saved) "settings_saved" else "settings_save_error")
    }

    Column(
        Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Text(tr(language, "language"), style = MaterialTheme.typography.titleLarge)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(
                selected = language == "ru",
                onClick = { onLanguageChanged("ru") },
                label = { Text(tr(language, "russian")) }
            )
            FilterChip(
                selected = language == "en",
                onClick = { onLanguageChanged("en") },
                label = { Text(tr(language, "english")) }
            )
        }

        HorizontalDivider(color = Color(0xFF30343D))
        Text(tr(language, "settings_sound"), style = MaterialTheme.typography.titleLarge)
        Text(if (language == "ru") "Громкость внутри приложения: ${(volumeSliderState.value * 100).toInt()}%" else "App volume: ${(volumeSliderState.value * 100).toInt()}%")
        Slider(
            state = volumeSliderState,
            onValueChange = { volumeSliderState.value = it },
            onValueChangeFinished = persistSoundSettings
        )
        Text(if (language == "ru") "Громкость радио не зависит от системной громкости." else "Radio volume is independent of device volume.", color = AppMuted, style = MaterialTheme.typography.bodySmall)
        Text(tr(language, "target_buffer", "seconds" to bufferSliderState.value.toInt().toString()))
        Slider(
            state = bufferSliderState,
            onValueChange = { bufferSliderState.value = it },
            onValueChangeFinished = persistSoundSettings
        )
        Text(tr(language, "bass_boost", "percent" to bassSliderState.value.toInt().toString()))
        Slider(
            state = bassSliderState,
            onValueChange = { bassSliderState.value = it },
            onValueChangeFinished = persistSoundSettings
        )
        Text(tr(language, "eq_note"), color = AppMuted)
        Text(tr(language, "buffer_note"), color = AppMuted)
        Text(tr(language, "mobile_quality"), style = MaterialTheme.typography.titleMedium)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(
                selected = mobileQualityMode == "balanced",
                onClick = {
                    mobileQualityMode = "balanced"
                    persistSoundSettings()
                },
                label = { Text(tr(language, "mobile_quality_balanced")) }
            )
            FilterChip(
                selected = mobileQualityMode == "best",
                onClick = {
                    mobileQualityMode = "best"
                    persistSoundSettings()
                },
                label = { Text(tr(language, "mobile_quality_best")) }
            )
        }
        Text(tr(language, "mobile_quality_note"), color = AppMuted, style = MaterialTheme.typography.bodySmall)
        if (settingsSaveMessage.isNotBlank()) {
            Text(settingsSaveMessage, color = AppMuted, style = MaterialTheme.typography.bodySmall)
        }

        HorizontalDivider(color = Color(0xFF30343D), modifier = Modifier.padding(vertical = 6.dp))
        Text(tr(language, "updates"), style = MaterialTheme.typography.titleLarge)
        Button(
            enabled = !busy,
            onClick = {
                busy = true
                updateMessage = tr(language, "checking_updates")
                scope.launch {
                    try {
                        val result = withContext(Dispatchers.IO) { AppUpdater(context).check() }
                        updateInfo = result
                        updateMessage = if (result == null) {
                            tr(language, "latest_version")
                        } else {
                            tr(language, "available_version", "version" to result.versionName)
                        }
                    } catch (error: Exception) {
                        updateMessage = tr(language, "check_error", "error" to (error.message ?: ""))
                    } finally {
                        busy = false
                    }
                }
            },
            modifier = Modifier.fillMaxWidth()
        ) {
            Icon(Icons.Default.SystemUpdate, null)
            Spacer(Modifier.width(8.dp))
            Text(tr(language, "check_updates"))
        }

        updateInfo?.let { update ->
            Text(update.notes, color = AppMuted)
            Button(
                enabled = !busy,
                onClick = {
                    busy = true
                    progress = 0
                    updateMessage = tr(language, "downloading")
                    scope.launch {
                        try {
                            withContext(Dispatchers.IO) {
                                AppUpdater(context).downloadAndInstall(update) { value ->
                                    scope.launch { progress = value }
                                }
                            }
                            updateMessage = tr(language, "downloaded")
                        } catch (error: Exception) {
                            updateMessage = error.message ?: tr(language, "download_error")
                        } finally {
                            busy = false
                        }
                    }
                },
                modifier = Modifier.fillMaxWidth()
            ) {
                Icon(Icons.Default.Download, null)
                Spacer(Modifier.width(8.dp))
                Text(tr(language, "download_install"))
            }
            if (busy) {
                LinearProgressIndicator(
                    progress = { progress / 100f },
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }
        Text(updateMessage, color = AppMuted, style = MaterialTheme.typography.bodySmall)
        Text(tr(language, "update_notes"), color = AppMuted, style = MaterialTheme.typography.bodySmall)
    }
}

private fun parsePlaylist(content: String, language: String): List<Station> {
    val lines = content.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
    val result = mutableListOf<Station>()
    var pendingName: String? = null
    lines.forEach { line ->
        when {
            line.startsWith("#EXTINF", true) -> {
                pendingName = line.substringAfterLast(',').trim().ifBlank { tr(language, "my_station") }
            }
            line.startsWith("File", true) && line.contains("=") -> {
                val url = line.substringAfter("=").trim()
                if (url.startsWith("http://") || url.startsWith("https://")) {
                    val titleIndex = line.substringBefore("=").substringAfter("File").trim()
                    val title = lines.firstOrNull {
                        it.startsWith("Title$titleIndex=", true)
                    }?.substringAfter("=")?.trim().orEmpty().ifBlank { pendingName ?: url }
                    result += Station(
                        id = "custom:" + url.hashCode(),
                        name = title,
                        url = url,
                        genre = tr(language, "imported_playlist"),
                        isCustom = true
                    )
                    pendingName = null
                }
            }
            line.startsWith("http://") || line.startsWith("https://") -> {
                result += Station(
                    id = "custom:" + line.hashCode(),
                    name = pendingName ?: line,
                    url = line,
                    genre = tr(language, "imported_playlist"),
                    isCustom = true
                )
                pendingName = null
            }
        }
    }
    return result.distinctBy { it.url }
}
