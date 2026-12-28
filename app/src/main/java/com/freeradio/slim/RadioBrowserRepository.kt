package com.freeradio.slim

import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.Callable
import java.util.concurrent.Executors

class RadioBrowserRepository {
    private data class PlaylistEntry(
        val type: String,
        val id: String,
        val name: String,
        val url: String,
        val stations: Int
    )

    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .callTimeout(35, TimeUnit.SECONDS)
        .build()

    private val base = "https://de1.api.radio-browser.info/json"
    private val playlistIndexUrl = "https://raw.githubusercontent.com/AlonDrilich/radio-playlists/main/index.json"
    private val iprdBase = "https://raw.githubusercontent.com/iprd-org/iprd/main/docs/site_data"
    @Volatile private var playlistIndexCache: List<PlaylistEntry>? = null

    /**
     * Loads a page of the complete Radio Browser catalogue, including stations
     * whose latest upstream health check reported a failure.
     */
    fun loadInitialStationsPage(offset: Int, limit: Int = 5000): List<Station> {
        val safeLimit = limit.coerceIn(1, 5000)
        val url = "$base/stations?limit=$safeLimit&offset=" + offset.coerceAtLeast(0) + "&order=name"
        return parseRadioBrowserArray(fetchJsonArray(url))
    }


    /** Current list of streams that Radio Browser's own daily checker marks as broken. */
    fun loadBrokenStationUuids(): Set<String> {
        val array = fetchJsonArray("$base/stations/broken?limit=100000")
        return (0 until array.length()).mapNotNull { index ->
            array.optJSONObject(index)?.optString("stationuuid")
                ?.takeIf { it.isNotBlank() }
        }.toSet()
    }

    /** Current station records ordered by most recent change, used for small timestamp deltas. */
    fun loadRecentlyChangedStations(offset: Int = 0, limit: Int = 1000): List<Station> {
        val safeLimit = limit.coerceIn(1, 5000)
        val url = "$base/stations/lastchange?limit=" + safeLimit +
            "&offset=" + offset.coerceAtLeast(0) +
            "&order=changetimestamp&reverse=true"
        return parseRadioBrowserArray(fetchJsonArray(url))
    }

    /** Returns the newest change UUID used as the incremental sync cursor. */
    fun loadLatestChangeUuid(): String? {
        val array = fetchJsonArray("$base/stations/lastchange?limit=1&order=changetimestamp&reverse=true")
        return array.optJSONObject(0)?.optString("changeuuid")?.takeIf { it.isNotBlank() }
    }

    /**
     * Returns station UUIDs changed after a saved change UUID and the last processed cursor.
     * The caller can fetch the current records with loadStationsByUuids().
     */
    fun loadChangedStationUuids(lastChangeUuid: String, limit: Int = 5000): Pair<List<String>, String?> {
        val url = "$base/stations/changed?lastchangeuuid=" + enc(lastChangeUuid) + "&limit=" + limit.coerceIn(1, 5000)
        val array = fetchJsonArray(url)
        val stationIds = linkedSetOf<String>()
        var nextCursor: String? = null
        for (index in 0 until array.length()) {
            val item = array.optJSONObject(index) ?: continue
            item.optString("stationuuid").takeIf { it.isNotBlank() }?.let(stationIds::add)
            item.optString("changeuuid").takeIf { it.isNotBlank() }?.let { nextCursor = it }
        }
        return stationIds.toList() to nextCursor
    }

    fun loadStationsByUuids(stationUuids: List<String>): List<Station> {
        if (stationUuids.isEmpty()) return emptyList()
        val result = mutableListOf<Station>()
        stationUuids.distinct().chunked(100).forEach { batch ->
            val encoded = batch.joinToString(",")
            val array = fetchJsonArray("$base/stations/byuuid?uuids=" + encoded)
            result += parseRadioBrowserArray(array)
        }
        return result
    }

    /** One-time country-specific IPRD imports, used to fill country metadata. */
    fun loadIprdCountryCatalog(countryCode: String, language: String = "en"): List<Station> {
        val code = countryCode.uppercase(Locale.ROOT)
        if (code.length != 2) return emptyList()
        val locale = if (language == "ru") Locale.forLanguageTag("ru") else Locale.ENGLISH
        val name = Locale.forLanguageTag("und-${code}").getDisplayCountry(locale).ifBlank { code }
        val playlistUrl = "$iprdBase/by_country/" + code.lowercase(Locale.ROOT) + ".m3u"
        return parseM3u(
            text = fetchText(playlistUrl),
            source = "IPRD",
            countryCode = code,
            countryName = name,
            groupIsGenre = true
        )
    }

    /** One-time import of the IPRD all-stations M3U snapshot. */
    fun loadIprdFullCatalog(): List<Station> = parseM3u(
        text = fetchText("$iprdBase/all_stations.m3u"),
        source = "IPRD",
        countryCode = null,
        countryName = "",
        groupIsGenre = true
    )

    /**
     * Downloads all available 72FM country playlists as well as a Top-500 fallback list.
     * The source index is refreshed by each repository instance; the station data is stored
     * in the application's persistent SQLite catalogue.
     */
    fun load72FmCountryCatalog(): List<Station> {
        val entries = loadPlaylistIndex().filter { it.type == "country" }
        if (entries.isEmpty()) return emptyList()
        val executor = Executors.newFixedThreadPool(8)
        return try {
            entries.map { entry ->
                executor.submit(Callable {
                    try {
                        val countryCode = entry.id.uppercase(Locale.ROOT).takeIf { it.length == 2 }.orEmpty()
                        val countryName = countryCode.takeIf { it.isNotBlank() }?.let { code ->
                            Locale.forLanguageTag("und-$code").getDisplayCountry(Locale.ENGLISH).ifBlank { code }
                        }.orEmpty()
                        parseM3u(
                            text = fetchText(entry.url),
                            source = "72FM",
                            countryCode = countryCode,
                            countryName = countryName,
                            groupIsGenre = false
                        )
                    } catch (_: Exception) {
                        emptyList()
                    }
                })
            }.flatMap { future -> runCatching { future.get() }.getOrDefault(emptyList()) }
                .distinctBy { it.url.trim().lowercase(Locale.ROOT) }
        } finally {
            executor.shutdownNow()
        }
    }

    /**
     * Downloads all 60 72FM genre lists plus its Top-500 playlist in parallel.
     * The playlists mirror Radio Browser's public-domain station records.
     */
    fun load72FmGenreCatalog(): List<Station> {
        val entries = loadPlaylistIndex().filter {
            it.type == "genre" || (it.type == "top" && it.id == "top-500")
        }
        if (entries.isEmpty()) return emptyList()

        val executor = Executors.newFixedThreadPool(8)
        return try {
            val futures = entries.map { entry ->
                executor.submit(Callable {
                    try {
                        parseM3u(
                            text = fetchText(entry.url),
                            source = "72FM",
                            countryCode = null,
                            countryName = "",
                            groupIsGenre = true
                        ).map { station ->
                            val playlistGenre = entry.name.takeIf { entry.type == "genre" }.orEmpty()
                            val tags = (station.genreTags + playlistGenre)
                                .filter { it.isNotBlank() }
                                .distinct()
                            station.copy(
                                id = station.id,
                                genre = station.genre.ifBlank { playlistGenre },
                                genreTags = tags,
                                source = "72FM"
                            )
                        }
                    } catch (_: Exception) {
                        emptyList()
                    }
                })
            }
            futures.flatMap { future ->
                runCatching { future.get() }.getOrDefault(emptyList())
            }.distinctBy { it.url.trim().lowercase(Locale.ROOT) }
        } finally {
            executor.shutdownNow()
        }
    }

    /**
     * Imports high-quality M3U8 streams from Pulham's public playlist repository.
     * Only direct HTTP(S) stream entries are accepted by the shared M3U parser.
     */
    fun loadPulhamHighQualityCatalog(): List<Station> {
        val url = "https://raw.githubusercontent.com/Pulham/Internet-Radio-HQ-URL-playlists/main/Radio%20Stations.m3u8"
        return parseM3u(
            text = fetchText(url),
            source = "Internet Radio HQ · Pulham",
            countryCode = null,
            countryName = "",
            groupIsGenre = true
        )
    }

    /**
     * Imports OpenStations. Entries explicitly flagged restricted by the maintainers are skipped.
     * Source attribution is retained in each station record under CC BY 4.0.
     */
    fun loadOpenStationsCatalog(): List<Station> {
        val root = JSONObject(fetchText("https://raw.githubusercontent.com/niftyopen/OpenStations/main/stations.json"))
        val array = root.optJSONArray("stations") ?: JSONArray()
        return (0 until array.length()).mapNotNull { index ->
            val item = array.optJSONObject(index) ?: return@mapNotNull null
            if (item.optBoolean("restricted", false)) return@mapNotNull null

            val stream = item.optString("streamURL").trim()
            if (!isHttpUrl(stream)) return@mapNotNull null

            val countryCode = item.optString("country").uppercase(Locale.ROOT)
                .takeIf { it.length == 2 }.orEmpty()
            val country = countryCode.takeIf { it.isNotBlank() }?.let {
                Locale.forLanguageTag("und-$it").getDisplayCountry(Locale.ENGLISH).ifBlank { it }
            }.orEmpty()
            val tags = item.optString("genre")
                .split(',', ';', '/', '|')
                .map { it.trim() }
                .filter { it.isNotBlank() }
                .distinct()
            val id = item.optString("id").ifBlank { stream.hashCode().toString() }

            Station(
                id = "openstations:$id",
                name = item.optString("name").ifBlank { "Internet Radio" },
                url = stream,
                genre = tags.firstOrNull().orEmpty(),
                country = country,
                bitrate = item.optInt("bitrate", 0),
                codec = item.optString("codec").uppercase(Locale.ROOT),
                countryCode = countryCode,
                genreTags = tags,
                source = "OpenStations by niftyopen · CC BY 4.0"
            )
        }.distinctBy { it.url.trim().lowercase(Locale.ROOT) }
    }

    private fun fetchJsonArray(url: String): JSONArray {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", "FreeRadio-Slim/1.3")
            .build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) error("Radio Browser HTTP " + response.code)
            return JSONArray(response.body.string())
        }
    }

    private fun parseRadioBrowserArray(array: JSONArray): List<Station> {
        return (0 until array.length()).mapNotNull { index ->
            val item = array.optJSONObject(index) ?: return@mapNotNull null
            val stream = item.optString("url_resolved").ifBlank { item.optString("url") }
            if (!isHttpUrl(stream)) return@mapNotNull null
            val tags = item.optString("tags").split(',').map { it.trim() }.filter { it.isNotBlank() }
            Station(
                id = item.optString("stationuuid", "rb:" + stream.hashCode()),
                name = item.optString("name", "Unnamed station"),
                url = stream,
                genre = tags.firstOrNull().orEmpty(),
                country = item.optString("country"),
                bitrate = item.optInt("bitrate", 0),
                codec = item.optString("codec"),
                countryCode = item.optString("countrycode").uppercase(Locale.ROOT),
                lastCheckOk = if (item.has("lastcheckok")) item.optInt("lastcheckok") == 1 else null,
                genreTags = tags,
                source = "Radio Browser",
                changeUuid = item.optString("changeuuid"),
                lastChangeTime = item.optString("lastchangetime_iso8601").ifBlank {
                    item.optString("lastchangetime")
                }
            )
        }
    }

    fun genres(language: String): List<GenreOption> {
        val static = listOf(
            "pop", "rock", "electronic", "edm", "jazz", "blues", "classical",
            "retro", "hip-hop", "rnb", "rap", "news", "sports", "chillout",
            "lounge", "reggae", "metal"
        )
        return listOf(GenreOption("", if (language == "en") "All genres" else "Все жанры")) +
            static.map { GenreOption(it, translateGenre(it, language)) }
    }

    fun loadGenreOptions(language: String): List<GenreOption> {
        val external = loadPlaylistIndex().filter { it.type == "genre" }
            .map { entry ->
                GenreOption(entry.id, translateGenre(entry.name, language), entry.url)
            }
            .distinctBy { it.tag }
            .sortedBy { it.label.lowercase(Locale.getDefault()) }
        return listOf(GenreOption("", if (language == "en") "All genres" else "Все жанры")) +
            if (external.isNotEmpty()) external else genres(language).drop(1)
    }

    fun loadCountries(language: String): List<RadioCountry> {
        val displayLocale = if (language == "en") Locale.ENGLISH else Locale.forLanguageTag("ru")
        val countryMap = LinkedHashMap<String, RadioCountry>()

        try {
            val request = Request.Builder()
                .url("$base/countrycodes?order=stationcount&reverse=true&limit=1000")
                .header("User-Agent", "FreeRadio-Slim/1.2")
                .build()
            client.newCall(request).execute().use { response ->
                if (response.isSuccessful) {
                    val array = JSONArray(response.body.string())
                    for (index in 0 until array.length()) {
                        val item = array.optJSONObject(index) ?: continue
                        val code = item.optString("name").uppercase(Locale.ROOT)
                        if (code.length != 2) continue
                        val name = Locale.forLanguageTag("und-${code}").getDisplayCountry(displayLocale).ifBlank { code }
                        countryMap[code] = RadioCountry(
                            code = code,
                            name = name,
                            stationCount = item.optInt("stationcount", 0),
                            playlistUrl = null
                        )
                    }
                }
            }
        } catch (_: Exception) {
            // Continue with country lists from the external playlist index and IPRD summary.
        }

        loadPlaylistIndex().filter { it.type == "country" }.forEach { entry ->
            val code = entry.id.uppercase(Locale.ROOT)
            if (code.length != 2) return@forEach
            val existing = countryMap[code]
            val name = Locale.forLanguageTag("und-${code}").getDisplayCountry(displayLocale)
                .ifBlank { entry.name.ifBlank { code } }
            countryMap[code] = RadioCountry(
                code = code,
                name = name,
                stationCount = maxOf(existing?.stationCount ?: 0, entry.stations),
                playlistUrl = entry.url
            )
        }

        // IPRD publishes country playlists for additional territories not always present in Radio Browser.
        loadIprdCountryCodes().forEach { code ->
            if (code !in countryMap) {
                countryMap[code] = RadioCountry(
                    code = code,
                    name = Locale.forLanguageTag("und-${code}").getDisplayCountry(displayLocale).ifBlank { code },
                    stationCount = 0,
                    playlistUrl = null
                )
            }
        }
        return countryMap.values.sortedBy { it.name.lowercase(displayLocale) }
    }

    fun loadExpandedCatalog(
        genreId: String?,
        search: String,
        countryCode: String?,
        language: String,
        offset: Int = 0,
        initialPages: Int = 3
    ): CatalogBatch {
        val candidates = mutableListOf<Station>()
        val index = loadPlaylistIndex()
        val country = countryCode?.uppercase(Locale.ROOT)
        val selectedCountryName = country?.let { Locale.forLanguageTag("und-${it}").getDisplayCountry(if (language == "en") Locale.ENGLISH else Locale.forLanguageTag("ru")) }.orEmpty()

        val selectedPlaylist = when {
            !country.isNullOrBlank() -> index.firstOrNull { it.type == "country" && it.id.equals(country, true) }
            !genreId.isNullOrBlank() -> index.firstOrNull { it.type == "genre" && it.id.equals(genreId, true) }
            else -> index.firstOrNull { it.type == "top" && it.id == "top-500" }
        }

        selectedPlaylist?.let { entry ->
            try {
                val playlistText = fetchText(entry.url)
                candidates += parseM3u(
                    text = playlistText,
                    source = "72FM",
                    countryCode = country,
                    countryName = selectedCountryName,
                    groupIsGenre = country.isNullOrBlank() && !genreId.isNullOrBlank()
                )
            } catch (_: Exception) {
                // The external genre/country playlist is optional; continue with Radio Browser.
            }
        }

        if (!country.isNullOrBlank()) {
            val iprdUrl = "$iprdBase/by_country/${country.lowercase(Locale.ROOT)}.m3u"
            try {
                candidates += parseM3u(
                    text = fetchText(iprdUrl),
                    source = "IPRD",
                    countryCode = country,
                    countryName = selectedCountryName,
                    groupIsGenre = true
                )
            } catch (_: Exception) {
                // Some countries do not have an IPRD playlist.
            }
        }

        val apiGenre = genreId?.takeIf { it.isNotBlank() }?.replace('-', ' ')
        var nextOffset = offset
        var hasMore = false
        val pageCount = if (offset == 0) initialPages.coerceIn(1, 5) else 1
        for (pageIndex in 0 until pageCount) {
            val page = runCatching {
                loadStations(
                    genre = apiGenre,
                    search = search,
                    countryCode = country,
                    offset = nextOffset,
                    limit = 100
                )
            }.getOrDefault(emptyList())
            if (page.isEmpty()) {
                hasMore = false
                break
            }
            candidates += page
            nextOffset += page.size
            hasMore = page.size == 100
            if (page.size < 100) break
        }

        val removed = search.trim()
        val filtered = candidates.filter { station ->
            val searchMatches = removed.isBlank() ||
                station.name.contains(removed, true) ||
                station.country.contains(removed, true) ||
                station.genreTags.any { it.contains(removed, true) }
            val countryMatches = country.isNullOrBlank() ||
                station.countryCode.equals(country, true) ||
                station.countryCode.isBlank() && station.country.equals(selectedCountryName, true)
            val genreMatches = genreId.isNullOrBlank() ||
                station.genreTags.any { normalizeTag(it) == normalizeTag(genreId) } ||
                normalizeTag(station.genre) == normalizeTag(genreId) ||
                station.source == "Radio Browser"
            searchMatches && countryMatches && genreMatches
        }

        return CatalogBatch(
            stations = deduplicate(filtered),
            nextOffset = nextOffset,
            hasMore = hasMore
        )
    }

    fun loadMoreStations(
        genreId: String?,
        search: String,
        countryCode: String?,
        offset: Int
    ): List<Station> {
        return loadStations(
            genre = genreId?.takeIf { it.isNotBlank() }?.replace('-', ' '),
            search = search,
            countryCode = countryCode,
            offset = offset,
            limit = 100
        )
    }

    fun loadStations(
        genre: String? = null,
        search: String = "",
        countryCode: String? = null,
        offset: Int = 0,
        limit: Int = 100
    ): List<Station> {
        val parameters = mutableListOf(
            "limit=${limit.coerceIn(1, 100)}",
            "offset=${offset.coerceAtLeast(0)}",
            "order=clickcount",
            "reverse=true"
        )
        if (!search.isNullOrBlank()) parameters += "name=${enc(search)}"
        if (!genre.isNullOrBlank()) parameters += "tag=${enc(genre)}"
        if (!countryCode.isNullOrBlank()) parameters += "countrycode=${enc(countryCode.uppercase(Locale.ROOT))}"

        val request = Request.Builder()
            .url("$base/stations/search?${parameters.joinToString("&")}")
            .header("User-Agent", "FreeRadio-Slim/1.2")
            .build()

        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) error("Radio catalog unavailable: HTTP ${response.code}")
            val array = JSONArray(response.body.string())
            return (0 until array.length()).mapNotNull { index ->
                val item = array.optJSONObject(index) ?: return@mapNotNull null
                val stream = item.optString("url_resolved").ifBlank { item.optString("url") }
                if (!isHttpUrl(stream)) return@mapNotNull null
                val tags = item.optString("tags").split(',').map { it.trim() }.filter { it.isNotBlank() }
                Station(
                    id = item.optString("stationuuid", "rb:${stream.hashCode()}"),
                    name = item.optString("name", "Unnamed station"),
                    url = stream,
                    genre = tags.firstOrNull().orEmpty(),
                    country = item.optString("country"),
                    bitrate = item.optInt("bitrate", 0),
                    codec = item.optString("codec"),
                    countryCode = item.optString("countrycode").uppercase(Locale.ROOT),
                    lastCheckOk = if (item.has("lastcheckok")) item.optInt("lastcheckok") == 1 else null,
                    genreTags = tags,
                    source = "Radio Browser",
                    changeUuid = item.optString("changeuuid"),
                    lastChangeTime = item.optString("lastchangetime_iso8601").ifBlank { item.optString("lastchangetime") }
                )
            }
        }
    }

    private fun loadPlaylistIndex(): List<PlaylistEntry> {
        playlistIndexCache?.let { return it }
        return try {
            val json = JSONObject(fetchText(playlistIndexUrl))
            val array = json.optJSONArray("playlists") ?: JSONArray()
            val entries = (0 until array.length()).mapNotNull { index ->
                val item = array.optJSONObject(index) ?: return@mapNotNull null
                val url = item.optString("url")
                if (!isHttpUrl(url)) return@mapNotNull null
                PlaylistEntry(
                    type = item.optString("type"),
                    id = item.optString("id"),
                    name = item.optString("name"),
                    url = url,
                    stations = item.optInt("stations_available", item.optInt("stations", 0))
                )
            }
            playlistIndexCache = entries
            entries
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun loadIprdCountryCodes(): List<String> {
        return try {
            val summary = JSONObject(fetchText("$iprdBase/summary.json"))
            val array = summary.optJSONArray("countries") ?: JSONArray()
            (0 until array.length()).mapNotNull { index ->
                array.optJSONObject(index)?.optString("code")?.uppercase(Locale.ROOT)
                    ?.takeIf { it.length == 2 }
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun parseM3u(
        text: String,
        source: String,
        countryCode: String?,
        countryName: String,
        groupIsGenre: Boolean
    ): List<Station> {
        val result = mutableListOf<Station>()
        var pendingName: String? = null
        var pendingStationId: String? = null
        var pendingGroup = ""
        var pendingTags: List<String> = emptyList()

        text.lineSequence().forEach { raw ->
            val line = raw.trim()
            when {
                line.startsWith("# 72FM:", true) -> {
                    pendingStationId = Regex("""/station/([0-9a-fA-F-]{36})""")
                        .find(line)?.groupValues?.getOrNull(1)
                }
                line.startsWith("#EXTINF", true) -> {
                    val groupTitle = Regex("""group-title=["']([^"']*)["']""", RegexOption.IGNORE_CASE)
                        .find(line)?.groupValues?.getOrNull(1).orEmpty()
                    pendingGroup = groupTitle
                    pendingTags = if (groupIsGenre) {
                        groupTitle.split(',', ';').map { it.trim() }.filter { it.isNotBlank() }
                    } else emptyList()
                    pendingName = titleFromExtInf(line).ifBlank { null }
                }
                line.startsWith("http://", true) || line.startsWith("https://", true) -> {
                    val name = pendingName ?: line.substringAfterLast('/').ifBlank { "Radio" }
                    val tags = pendingTags
                    val countryForStation = countryName.ifBlank {
                        if (!groupIsGenre) pendingGroup else ""
                    }
                    val detectedCountryCode = countryCode ?: if (!groupIsGenre) countryCodeFromName(pendingGroup) else ""
                    result += Station(
                        id = pendingStationId ?: "stream:${line.trim().lowercase(Locale.ROOT).hashCode()}",
                        name = name,
                        url = line,
                        genre = tags.firstOrNull().orEmpty(),
                        country = countryForStation,
                        countryCode = detectedCountryCode.orEmpty(),
                        codec = codecFromUrl(line),
                        genreTags = tags,
                        source = source
                    )
                    pendingName = null
                    pendingStationId = null
                    pendingGroup = ""
                    pendingTags = emptyList()
                }
            }
        }
        return result
    }

    private fun titleFromExtInf(line: String): String {
        var insideQuotes = false
        for (index in line.indices) {
            val char = line[index]
            if (char == '"') insideQuotes = !insideQuotes
            if (char == ',' && !insideQuotes) {
                return line.substring(index + 1).trim()
            }
        }
        return ""
    }

    private fun deduplicate(stations: List<Station>): List<Station> {
        val merged = LinkedHashMap<String, Station>()
        stations.forEach { station ->
            val key = station.url.trim().lowercase(Locale.ROOT)
            val old = merged[key]
            if (old == null) {
                merged[key] = station
            } else {
                val preferred = if (
                    !old.id.matches(Regex("(?i)[0-9a-f-]{36}")) &&
                    station.id.matches(Regex("(?i)[0-9a-f-]{36}"))
                ) station else old
                merged[key] = preferred.copy(
                    genreTags = (old.genreTags + station.genreTags).distinct(),
                    genre = preferred.genre.ifBlank { old.genre.ifBlank { station.genre } },
                    country = preferred.country.ifBlank { old.country.ifBlank { station.country } },
                    countryCode = preferred.countryCode.ifBlank { old.countryCode.ifBlank { station.countryCode } },
                    bitrate = if (preferred.bitrate > 0) preferred.bitrate else maxOf(old.bitrate, station.bitrate),
                    source = listOf(old.source, station.source).distinct().joinToString(" + ")
                )
            }
        }
        return merged.values.toList()
    }

    private fun translateGenre(value: String, language: String): String {
        if (language != "ru") return value
        val normalized = value.lowercase(Locale.ROOT).replace('-', ' ')
        val map = mapOf(
            "pop" to "Поп", "rock" to "Рок", "electronic" to "Электронная музыка",
            "edm" to "EDM", "jazz" to "Джаз", "blues" to "Блюз",
            "classical" to "Классика", "ambient" to "Эмбиент", "hip hop" to "Хип-хоп",
            "hip-hop" to "Хип-хоп", "r&b" to "R&B", "r'n'b" to "R&B",
            "rap" to "Рэп", "news" to "Новости", "sports" to "Спорт",
            "chillout" to "Чилаут", "chill" to "Чилл", "lounge" to "Лаунж",
            "reggae" to "Регги", "metal" to "Метал", "country" to "Кантри",
            "dance" to "Танцевальная", "house" to "Хаус", "techno" to "Техно",
            "trance" to "Транс", "folk" to "Фолк", "soul" to "Соул",
            "classics" to "Классика", "oldies" to "Ретро", "talk" to "Разговорное",
            "hits" to "Хиты", "top 40" to "Топ-40", "world" to "Мировая музыка",
            "alternative" to "Альтернатива", "indie" to "Инди", "disco" to "Диско",
            "80s" to "80-е", "90s" to "90-е", "70s" to "70-е", "60s" to "60-е",
            "adult contemporary" to "Современная музыка", "bollywood" to "Болливуд",
            "latin" to "Латинская", "salsa" to "Сальса", "christian" to "Христианская"
        )
        return map[normalized] ?: value
    }

    private fun countryCodeFromName(countryName: String): String {
        if (countryName.isBlank()) return ""
        return Locale.getISOCountries().firstOrNull { code ->
            Locale.forLanguageTag("und-${code}").getDisplayCountry(Locale.ENGLISH).equals(countryName, ignoreCase = true) ||
                Locale.forLanguageTag("und-${code}").getDisplayCountry(Locale.forLanguageTag("ru")).equals(countryName, ignoreCase = true)
        }.orEmpty()
    }

    private fun normalizeTag(value: String) =
        value.lowercase(Locale.ROOT).replace('-', ' ').replace('_', ' ').trim()

    private fun codecFromUrl(url: String): String {
        val path = url.substringBefore('?').lowercase(Locale.ROOT)
        return when {
            path.endsWith(".mp3") -> "mp3"
            path.endsWith(".aac") || path.endsWith(".aacp") -> "aac"
            path.endsWith(".ogg") || path.endsWith(".opus") -> "ogg"
            path.endsWith(".m3u8") -> "hls"
            path.endsWith(".mpd") -> "dash"
            else -> ""
        }
    }

    private fun isHttpUrl(url: String) = url.startsWith("http://", true) || url.startsWith("https://", true)

    private fun fetchText(url: String): String {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", "FreeRadio-Slim/1.2")
            .build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) error("Source returned HTTP ${response.code}")
            return response.body.string()
        }
    }

    private fun enc(value: String) = java.net.URLEncoder.encode(value, "UTF-8")
}
