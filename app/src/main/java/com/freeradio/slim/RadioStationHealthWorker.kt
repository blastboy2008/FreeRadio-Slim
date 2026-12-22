package com.freeradio.slim

import android.content.Context
import androidx.core.content.edit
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
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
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
        preferences.edit { putBoolean(LEGACY_MIGRATED, true) }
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
        readStationArray(context, CUSTOM_STATIONS).map {
            it.copy(isCustom = true, source = if (it.source == "Radio Browser") "Custom" else it.source)
        }

    fun saveCustomStations(context: Context, stations: List<Station>) {
        val safe = stations.map { it.copy(isCustom = true, source = if (it.source == "Radio Browser") "Custom" else it.source) }
        val array = JSONArray()
        safe.forEach { array.put(stationToJson(it)) }
        prefs(context).edit { putString(CUSTOM_STATIONS, array.toString()) }

        val matchingRows = database(context).queryStationsByUrls(safe.map { it.url }.toSet())
        val restoredIds = safe.map { it.id }.toSet() + matchingRows.map { it.id }.toSet()
        val exclusions = readRemovedStationIds(context) - restoredIds
        prefs(context).edit { putStringSet(REMOVED_STATIONS, exclusions) }
        database(context).upsertStations(safe)
    }

    fun readFavorites(context: Context): Set<String> =
        prefs(context).getStringSet(FAVORITES, emptySet())?.toSet() ?: emptySet()

    fun readRemovedStationIds(context: Context): Set<String> =
        prefs(context).getStringSet(REMOVED_STATIONS, emptySet())?.toSet() ?: emptySet()

    fun saveFavorites(context: Context, favorites: Set<String>) {
        prefs(context).edit { putStringSet(FAVORITES, favorites) }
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
        val matchedRows = database(context).queryStationsByIds(ids)
        val removedUrls = matchedRows.map { it.url.trim().lowercase(java.util.Locale.ROOT) }.toSet()
        val matchingCustomIds = readCustomStations(context)
            .filter { it.id in ids || it.url.trim().lowercase(java.util.Locale.ROOT) in removedUrls }
            .map { it.id }
            .toSet()
        val allRemovedIds = ids + matchingCustomIds
        val removedIds = readRemovedStationIds(context) + allRemovedIds
        prefs(context).edit { putStringSet(REMOVED_STATIONS, removedIds) }
        database(context).removeStationIds(ids)
        saveCustomStationsWithoutMerging(
            context,
            readCustomStations(context).filterNot {
                it.id in allRemovedIds || it.url.trim().lowercase(java.util.Locale.ROOT) in removedUrls
            }
        )
        saveFavorites(context, readFavorites(context) - allRemovedIds)
    }

    private fun saveCustomStationsWithoutMerging(context: Context, stations: List<Station>) {
        val array = JSONArray()
        stations.forEach { array.put(stationToJson(it.copy(isCustom = true))) }
        prefs(context).edit { putString(CUSTOM_STATIONS, array.toString()) }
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
    private const val UNIQUE_PERIODIC_NAME = "radio-station-health-6h-v2"
    private const val UNIQUE_INITIAL_NAME = "radio-station-health-initial-v2"

    fun schedule(context: Context) {
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()
        val workManager = WorkManager.getInstance(context)
        val preferences = context.getSharedPreferences(RadioStationStore.PREFS, Context.MODE_PRIVATE)

        // Retire the previous daily worker: it did not check every catalogue source.
        workManager.cancelUniqueWork("radio-station-health-daily")

        if (!preferences.getBoolean("radio-health-v2-initial-scheduled", false)) {
            val initial = OneTimeWorkRequestBuilder<RadioStationHealthWorker>()
                .setConstraints(constraints)
                .addTag(UNIQUE_PERIODIC_NAME)
                .build()
            workManager.enqueueUniqueWork(UNIQUE_INITIAL_NAME, ExistingWorkPolicy.KEEP, initial)
            preferences.edit { putBoolean("radio-health-v2-initial-scheduled", true) }
        }

        val periodic = PeriodicWorkRequestBuilder<RadioStationHealthWorker>(6, TimeUnit.HOURS)
            .setConstraints(constraints)
            .addTag(UNIQUE_PERIODIC_NAME)
            .build()
        workManager.enqueueUniquePeriodicWork(
            UNIQUE_PERIODIC_NAME,
            ExistingPeriodicWorkPolicy.UPDATE,
            periodic
        )
    }
}

class RadioStationHealthWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    private val probeClient = OkHttpClient.Builder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(3, TimeUnit.SECONDS)
        .callTimeout(6, TimeUnit.SECONDS)
        .build()

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        try {
            val currentTime = System.currentTimeMillis()
            val database = RadioCatalogDatabase.get(applicationContext)
            val sevenDaysMs = 7L * 24L * 60L * 60L * 1000L

            // Radio Browser's public health endpoint checks its full directory; apply its
            // broken-station snapshot to every matching local Radio Browser / 72FM record.
            val brokenRadioBrowserIds = RadioBrowserRepository().loadBrokenStationUuids()
            database.updateRadioBrowserHealth(brokenRadioBrowserIds, currentTime)
            val expiredRadioBrowser = database.findExpiredRadioBrowserStations(currentTime - sevenDaysMs)

            // Directly probe custom streams, IPRD and OpenStations in rotating batches.
            val dueStations = RadioStationStore.readStationsForHealth(applicationContext, limit = 2000)
            if (dueStations.isEmpty()) {
                RadioStationStore.removeStations(applicationContext, expiredRadioBrowser)
                return@withContext Result.success()
            }

            val dueIds = dueStations.map { it.id }.toSet()
            val healthUpdates = RadioStationStore.readHealth(applicationContext, dueIds).toMutableMap()
            val probeResults = probeStations(dueStations)
            val expired = mutableSetOf<String>()

            dueStations.forEach { station ->
                val working = probeResults[station.id] ?: return@forEach
                val previous = healthUpdates[station.id]
                if (working) {
                    healthUpdates[station.id] = StationHealth(
                        working = true,
                        failedSince = 0L,
                        lastCheckedAt = currentTime
                    )
                } else {
                    // Keep the date of the first consecutive failure; a retry must not reset it.
                    val failedSince = previous?.failedSince?.takeIf { it > 0L } ?: currentTime
                    healthUpdates[station.id] = StationHealth(
                        working = false,
                        failedSince = failedSince,
                        lastCheckedAt = currentTime
                    )
                    if (currentTime - failedSince >= sevenDaysMs) expired += station.id
                }
            }

            RadioStationStore.saveHealth(applicationContext, healthUpdates)
            RadioStationStore.removeStations(applicationContext, expired + expiredRadioBrowser)
            Result.success()
        } catch (_: Exception) {
            Result.retry()
        }
    }

    private suspend fun probeStations(stations: List<Station>): Map<String, Boolean> = coroutineScope {
        val semaphore = Semaphore(80)
        stations.map { station ->
            async(Dispatchers.IO) {
                semaphore.withPermit {
                    station.id to probeCustomStation(station.url)
                }
            }
        }.awaitAll().toMap()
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
