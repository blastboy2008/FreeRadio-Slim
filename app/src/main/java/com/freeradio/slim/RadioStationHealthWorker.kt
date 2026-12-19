package com.freeradio.slim

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.util.concurrent.TimeUnit

object RadioStationStore {
    const val PREFS = "freeradio_user_data"
    private const val CUSTOM_STATIONS = "custom_stations"
    private const val FAVORITES = "favorites"
    private const val REMOVED_STATIONS = "removed_station_ids"
    private const val LEGACY_MIGRATED = "legacy_catalog_migrated"

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private fun database(context: Context) = RadioCatalogDatabase.get(context)

    fun stationToJson(station: Station) = JSONObject()
        .put("id", station.id)
        .put("name", station.name)
        .put("url", station.url)
        .put("genre", station.genre)
        .put("country", station.country)
        .put("bitrate", station.bitrate)
        .put("codec", station.codec)
        .put("countryCode", station.countryCode)
        .put("lastCheckOk", station.lastCheckOk)
        .put("isCustom", station.isCustom)
        .put("genreTags", JSONArray(station.genreTags))
        .put("source", station.source)
        .put("changeUuid", station.changeUuid)
        .put("lastChangeTime", station.lastChangeTime)

    fun stationFromJson(item: JSONObject): Station = Station(
        id = item.optString("id"),
        name = item.optString("name", "Radio"),
        url = item.optString("url"),
        genre = item.optString("genre", "Other"),
        country = item.optString("country"),
        bitrate = item.optInt("bitrate", 0),
        codec = item.optString("codec"),
        countryCode = item.optString("countryCode"),
        lastCheckOk = if (item.isNull("lastCheckOk")) null else item.optBoolean("lastCheckOk"),
        isCustom = item.optBoolean("isCustom", false),
        genreTags = item.optJSONArray("genreTags")?.let { array ->
            (0 until array.length()).mapNotNull { array.optString(it).takeIf { tag -> tag.isNotBlank() } }
        } ?: emptyList(),
        source = item.optString("source", "Radio Browser"),
        changeUuid = item.optString("changeUuid"),
        lastChangeTime = item.optString("lastChangeTime")
    )

    private fun migrateLegacyCatalog(context: Context) {
        val preferences = prefs(context)
        if (preferences.getBoolean(LEGACY_MIGRATED, false)) return
        val legacy = readStationArray(context, "known_stations")
        if (legacy.isNotEmpty()) database(context).upsertStations(legacy)
        preferences.edit().putBoolean(LEGACY_MIGRATED, true).apply()
    }

    fun readKnownStations(context: Context): List<Station> {
        migrateLegacyCatalog(context)
        return database(context).queryStations(limit = 5000, offset = 0)
    }

    fun readStationsByIds(context: Context, ids: Set<String>): List<Station> {
        migrateLegacyCatalog(context)
        return database(context).queryStationsByIds(ids)
    }

    fun readStationsForHealth(context: Context, limit: Int = 300): List<Station> {
        migrateLegacyCatalog(context)
        return database(context).queryStationsForHealth(limit)
    }

    fun saveKnownStations(context: Context, stations: List<Station>) {
        migrateLegacyCatalog(context)
        database(context).upsertStations(stations)
    }

    fun mergeKnownStations(context: Context, incoming: List<Station>) {
        migrateLegacyCatalog(context)
        database(context).upsertStations(incoming)
    }

    fun readCustomStations(context: Context): List<Station> =
        readStationArray(context, CUSTOM_STATIONS).map { it.copy(isCustom = true) }

    fun saveCustomStations(context: Context, stations: List<Station>) {
        val safe = stations.map { it.copy(isCustom = true) }
        val array = JSONArray()
        safe.forEach { array.put(stationToJson(it)) }
        prefs(context).edit().putString(CUSTOM_STATIONS, array.toString()).apply()

        val restoredIds = readRemovedStationIds(context) - safe.map { it.id }.toSet()
        prefs(context).edit().putStringSet(REMOVED_STATIONS, restoredIds).apply()
        mergeKnownStations(context, safe)
    }

    fun readFavorites(context: Context): Set<String> =
        prefs(context).getStringSet(FAVORITES, emptySet())?.toSet() ?: emptySet()

    fun readRemovedStationIds(context: Context): Set<String> =
        prefs(context).getStringSet(REMOVED_STATIONS, emptySet())?.toSet() ?: emptySet()

    fun saveFavorites(context: Context, favorites: Set<String>) {
        prefs(context).edit().putStringSet(FAVORITES, favorites).apply()
    }

    fun readHealth(context: Context): Map<String, StationHealth> =
        database(context).readHealth()

    fun readHealth(context: Context, stationIds: Set<String>): Map<String, StationHealth> =
        database(context).readHealth(stationIds)

    fun saveHealth(context: Context, health: Map<String, StationHealth>) {
        database(context).saveHealth(health)
    }

    fun removeStations(context: Context, ids: Set<String>) {
        if (ids.isEmpty()) return
        val removedIds = readRemovedStationIds(context) + ids
        prefs(context).edit().putStringSet(REMOVED_STATIONS, removedIds).apply()
        database(context).removeStationIds(ids)
        saveCustomStationsWithoutMerging(
            context,
            readCustomStations(context).filterNot { it.id in ids }
        )
        saveFavorites(context, readFavorites(context) - ids)
    }

    private fun saveCustomStationsWithoutMerging(context: Context, stations: List<Station>) {
        val array = JSONArray()
        stations.forEach { array.put(stationToJson(it.copy(isCustom = true))) }
        prefs(context).edit().putString(CUSTOM_STATIONS, array.toString()).apply()
    }

    private fun readStationArray(context: Context, key: String): List<Station> {
        return try {
            val array = JSONArray(prefs(context).getString(key, "[]"))
            (0 until array.length()).mapNotNull { index ->
                val item = array.optJSONObject(index) ?: return@mapNotNull null
                if (item.optString("id").isBlank() || item.optString("url").isBlank()) null
                else stationFromJson(item)
            }
        } catch (_: Exception) {
            emptyList()
        }
    }
}

object RadioHealthScheduler {
    private const val UNIQUE_PERIODIC_NAME = "radio-station-health-daily"
    private const val UNIQUE_INITIAL_NAME = "radio-station-health-initial"

    fun schedule(context: Context) {
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()

        val preferences = context.getSharedPreferences(RadioStationStore.PREFS, Context.MODE_PRIVATE)
        if (!preferences.getBoolean("radio-health-initial-scheduled", false)) {
            val initial = OneTimeWorkRequestBuilder<RadioStationHealthWorker>()
                .setConstraints(constraints)
                .addTag(UNIQUE_PERIODIC_NAME)
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(
                UNIQUE_INITIAL_NAME,
                ExistingWorkPolicy.KEEP,
                initial
            )
            preferences.edit().putBoolean("radio-health-initial-scheduled", true).apply()
        }

        val daily = PeriodicWorkRequestBuilder<RadioStationHealthWorker>(24, TimeUnit.HOURS)
            .setConstraints(constraints)
            .addTag(UNIQUE_PERIODIC_NAME)
            .build()
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(
            UNIQUE_PERIODIC_NAME,
            ExistingPeriodicWorkPolicy.KEEP,
            daily
        )
    }
}

class RadioStationHealthWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    private val apiClient = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .callTimeout(12, TimeUnit.SECONDS)
        .build()

    private val probeClient = OkHttpClient.Builder()
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(4, TimeUnit.SECONDS)
        .callTimeout(8, TimeUnit.SECONDS)
        .build()

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        try {
            var stations = (RadioStationStore.readKnownStations(applicationContext) + RadioStationStore.readCustomStations(applicationContext))
                .distinctBy { it.id }
            if (stations.isEmpty()) {
                val removedIds = RadioStationStore.readRemovedStationIds(applicationContext)
                stations = RadioBrowserRepository().loadStations().filterNot { it.id in removedIds }
                RadioStationStore.mergeKnownStations(applicationContext, stations)
            } else {
                RadioStationStore.mergeKnownStations(applicationContext, stations)
            }
            if (stations.isEmpty()) return@withContext Result.success()

            val currentTime = System.currentTimeMillis()
            val previousHealth = RadioStationStore.readHealth(applicationContext).toMutableMap()
            // Check oldest/never-checked entries first; this limits direct probes on large imported lists.
            val dueStations = stations.sortedBy { previousHealth[it.id]?.lastCheckedAt ?: 0L }.take(100)
            val radioBrowserStations = dueStations.filter { it.id.matches(Regex("(?i)[0-9a-f-]{36}")) }
            val currentStatus = loadRadioBrowserStatus(radioBrowserStations)
                ?: return@withContext Result.retry()

            val expired = mutableSetOf<String>()
            dueStations.forEach { station ->
                val isRadioBrowserId = station.id.matches(Regex("(?i)[0-9a-f-]{36}"))
                val working = if (isRadioBrowserId) {
                    val status = currentStatus[station.id] ?: return@forEach
                    val checkedAt = status.second
                    // Ignore stale server results. Unknown status must not count as a failure.
                    if (checkedAt <= 0L || currentTime - checkedAt > 48L * 60L * 60L * 1000L) {
                        return@forEach
                    }
                    status.first
                } else {
                    probeCustomStation(station.url)
                }

                val old = previousHealth[station.id]
                if (working) {
                    previousHealth[station.id] = StationHealth(
                        working = true,
                        failedSince = 0L,
                        lastCheckedAt = currentTime
                    )
                } else {
                    val consecutiveObservation = old != null &&
                        old.failedSince > 0L &&
                        old.lastCheckedAt > 0L &&
                        currentTime - old.lastCheckedAt <= 48L * 60L * 60L * 1000L
                    val failedSince = if (consecutiveObservation) old!!.failedSince else currentTime
                    val state = StationHealth(
                        working = false,
                        failedSince = failedSince,
                        lastCheckedAt = currentTime
                    )
                    if (currentTime - failedSince >= 7L * 24L * 60L * 60L * 1000L) {
                        expired += station.id
                    } else {
                        previousHealth[station.id] = state
                    }
                }
            }

            RadioStationStore.saveHealth(applicationContext, previousHealth)
            RadioStationStore.removeStations(applicationContext, expired)
            Result.success()
        } catch (_: Exception) {
            Result.retry()
        }
    }

    private fun loadRadioBrowserStatus(
        stations: List<Station>
    ): Map<String, Pair<Boolean, Long>>? {
        if (stations.isEmpty()) return emptyMap()
        val result = mutableMapOf<String, Pair<Boolean, Long>>()
        val uuidStations = stations.filter { it.id.matches(Regex("(?i)[0-9a-f-]{36}")) }

        uuidStations.chunked(100).forEach { batch ->
            val uuids = batch.joinToString(",") { it.id }
            val request = Request.Builder()
                .url("https://de1.api.radio-browser.info/json/stations/byuuid?uuids=$uuids")
                .header("User-Agent", "FreeRadio-Slim/1.1")
                .build()
            apiClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) error("Radio Browser HTTP ${response.code}")
                val array = JSONArray(response.body?.string().orEmpty())
                for (index in 0 until array.length()) {
                    val item = array.optJSONObject(index) ?: continue
                    val id = item.optString("stationuuid")
                    if (id.isBlank() || !item.has("lastcheckok")) continue
                    val time = parseTime(item.optString("lastchecktime_iso8601"))
                        .takeIf { it > 0L }
                        ?: parseTime(item.optString("lastchecktime"))
                    if (time > 0L) result[id] = (item.optInt("lastcheckok") == 1) to time
                }
            }
        }
        return result
    }

    private fun parseTime(value: String): Long {
        if (value.isBlank()) return 0L
        return try {
            Instant.parse(value).toEpochMilli()
        } catch (_: Exception) {
            try {
                java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US)
                    .apply { timeZone = java.util.TimeZone.getTimeZone("UTC") }
                    .parse(value)?.time ?: 0L
            } catch (_: Exception) {
                0L
            }
        }
    }

    private fun probeCustomStation(url: String): Boolean {
        val head = Request.Builder().url(url).head().header("User-Agent", "FreeRadio-Slim/1.1").build()
        try {
            probeClient.newCall(head).execute().use { response ->
                if (response.isSuccessful) return true
            }
        } catch (_: Exception) {
            // Some radio hosts do not support HEAD; try a tiny ranged GET below.
        }

        val get = Request.Builder()
            .url(url)
            .get()
            .header("Range", "bytes=0-1")
            .header("User-Agent", "FreeRadio-Slim/1.1")
            .build()
        return try {
            probeClient.newCall(get).execute().use { response ->
                response.isSuccessful
            }
        } catch (_: Exception) {
            false
        }
    }
}
