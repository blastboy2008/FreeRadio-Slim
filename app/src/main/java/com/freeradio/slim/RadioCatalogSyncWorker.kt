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
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.time.Instant
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit

object RadioCatalogSyncScheduler {
    private const val INITIAL_WORK = "freeradio-catalog-initial"
    private const val PERIODIC_WORK = "freeradio-catalog-delta-12h"
    private const val ONE_TIME_SYNC = "freeradio-catalog-sync-now"

    fun schedule(context: Context) {
        val preferences = context.getSharedPreferences(RadioStationStore.PREFS, Context.MODE_PRIVATE)
        val constraints = connectedNetworkConstraints()
        val database = RadioCatalogDatabase.get(context)

        // Recover an existing SQLite catalogue before scheduling a first-time import.
        if (database.hasSavedCatalog() && !preferences.getBoolean("catalog_initial_complete", false)) {
            val now = System.currentTimeMillis()
            preferences.edit {
                putBoolean("catalog_initial_complete", true)
                if (preferences.getLong("catalog_initial_completed_at", 0L) == 0L) {
                    putLong("catalog_initial_completed_at", now)
                }
                if (preferences.getLong("catalog_last_sync_epoch_ms", 0L) == 0L) {
                    putLong("catalog_last_sync_epoch_ms", now)
                }
            }
        }

        if (!preferences.getBoolean("catalog_initial_complete", false)) {
            val initial = OneTimeWorkRequestBuilder<RadioCatalogSyncWorker>()
                .setConstraints(constraints)
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(
                INITIAL_WORK,
                ExistingWorkPolicy.KEEP,
                initial
            )
        } else {
            scheduleDelta(context, constraints)
            if (preferences.getString("catalog_last_change_uuid", null).isNullOrBlank()) {
                requestIncrementalSync(context)
            }
        }
    }

    fun requestIncrementalSync(context: Context) {
        val preferences = context.getSharedPreferences(RadioStationStore.PREFS, Context.MODE_PRIVATE)
        if (!preferences.getBoolean("catalog_initial_complete", false)) {
            schedule(context)
            return
        }
        val request = OneTimeWorkRequestBuilder<RadioCatalogSyncWorker>()
            .setConstraints(connectedNetworkConstraints())
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(
            ONE_TIME_SYNC,
            ExistingWorkPolicy.KEEP,
            request
        )
    }

    fun scheduleDelta(context: Context, constraints: Constraints = connectedNetworkConstraints()) {
        val workManager = WorkManager.getInstance(context)
        // Upgrade the old 24-hour schedule to one stable 12-hour schedule.
        workManager.cancelUniqueWork("freeradio-catalog-delta-daily")
        val periodic = PeriodicWorkRequestBuilder<RadioCatalogSyncWorker>(12, TimeUnit.HOURS)
            .setConstraints(constraints)
            .build()
        workManager.enqueueUniquePeriodicWork(
            PERIODIC_WORK,
            ExistingPeriodicWorkPolicy.UPDATE,
            periodic
        )
    }

    private fun connectedNetworkConstraints(): Constraints =
        Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()
}

class RadioCatalogSyncWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val preferences = applicationContext.getSharedPreferences(
            RadioStationStore.PREFS,
            Context.MODE_PRIVATE
        )
        val repository = RadioBrowserRepository()
        val database = RadioCatalogDatabase.get(applicationContext)
        val pageSize = 5000

        try {
            val catalogueRefreshIntervalMs = 12L * 60L * 60L * 1000L
            val openStationsLastSync = preferences.getLong("catalog_openstations_sync_epoch_ms", 0L)
            val openStationsNow = System.currentTimeMillis()
            if (openStationsLastSync == 0L || openStationsNow - openStationsLastSync >= catalogueRefreshIntervalMs) {
                try {
                    val removedIds = RadioStationStore.readRemovedStationIds(applicationContext)
                    val openStations = repository.loadOpenStationsCatalog().filterNot { it.id in removedIds }
                    if (openStations.isNotEmpty()) {
                        database.upsertStations(openStations)
                        preferences.edit {
                            putLong("catalog_openstations_sync_epoch_ms", openStationsNow)
                            putInt("catalog_openstations_station_count", openStations.size)
                        }
                    }
                } catch (_: Exception) {
                    // The additional source is optional; the main catalogue sync must continue.
                }
            }

            val playlistLastSync = preferences.getLong("catalog_72fm_sync_epoch_ms", 0L)
            val playlistNow = System.currentTimeMillis()
            if (playlistLastSync == 0L || playlistNow - playlistLastSync >= catalogueRefreshIntervalMs) {
                try {
                    val removedIds = RadioStationStore.readRemovedStationIds(applicationContext)
                    val playlistStations = repository.load72FmGenreCatalog().filterNot { it.id in removedIds }
                    if (playlistStations.isNotEmpty()) {
                        database.upsertStations(playlistStations)
                        preferences.edit {
                            putLong("catalog_72fm_sync_epoch_ms", playlistNow)
                            putInt("catalog_72fm_station_count", playlistStations.size)
                        }
                    }
                } catch (_: Exception) {
                    // The curated genre lists are optional; preserve the main catalogue sync.
                }
            }

            val countryPlaylistLastSync = preferences.getLong("catalog_72fm_countries_sync_epoch_ms", 0L)
            val countryPlaylistNow = System.currentTimeMillis()
            if (countryPlaylistLastSync == 0L || countryPlaylistNow - countryPlaylistLastSync >= catalogueRefreshIntervalMs) {
                try {
                    val removedIds = RadioStationStore.readRemovedStationIds(applicationContext)
                    val countryStations = repository.load72FmCountryCatalog()
                        .filterNot { it.id in removedIds }
                    if (countryStations.isNotEmpty()) {
                        database.upsertStations(countryStations)
                        preferences.edit {
                            putLong("catalog_72fm_countries_sync_epoch_ms", countryPlaylistNow)
                            putInt("catalog_72fm_countries_station_count", countryStations.size)
                        }
                    }
                } catch (_: Exception) {
                    // Country lists are supplemental to the primary Radio Browser delta feed.
                }
            }

            val highQualityLastSync = preferences.getLong("catalog_pulham_sync_epoch_ms", 0L)
            val highQualityNow = System.currentTimeMillis()
            if (highQualityLastSync == 0L || highQualityNow - highQualityLastSync >= catalogueRefreshIntervalMs) {
                try {
                    val removedIds = RadioStationStore.readRemovedStationIds(applicationContext)
                    val hqStations = repository.loadPulhamHighQualityCatalog()
                        .filterNot { it.id in removedIds }
                    if (hqStations.isNotEmpty()) {
                        database.upsertStations(hqStations)
                        preferences.edit {
                            putLong("catalog_pulham_sync_epoch_ms", highQualityNow)
                            putInt("catalog_pulham_station_count", hqStations.size)
                        }
                    }
                } catch (_: Exception) {
                    // Optional high-quality sources must not interrupt the main incremental sync.
                }
            }

            val initialComplete = preferences.getBoolean("catalog_initial_complete", false)
            if (!initialComplete && database.hasSavedCatalog()) {
                // Recover state if the process was killed after SQLite committed the catalog.
                preferences.edit {
                    putBoolean("catalog_initial_complete", true)
                    if (preferences.getLong("catalog_initial_completed_at", 0L) == 0L) {
                        putLong("catalog_initial_completed_at", System.currentTimeMillis())
                    }
                    if (preferences.getLong("catalog_last_sync_epoch_ms", 0L) == 0L) {
                        putLong("catalog_last_sync_epoch_ms", System.currentTimeMillis())
                    }
                }
                val constraints = Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .build()
                RadioCatalogSyncScheduler.scheduleDelta(applicationContext, constraints)
            }

            if (!preferences.getBoolean("catalog_initial_complete", false)) {
                var cursor = preferences.getString("catalog_last_change_uuid", null)
                if (cursor.isNullOrBlank()) {
                    cursor = repository.loadLatestChangeUuid()
                        ?: return@withContext Result.retry()
                    preferences.edit {
                        putString("catalog_last_change_uuid", cursor)
                        putLong("catalog_last_sync_epoch_ms", System.currentTimeMillis())
                    }
                }

                if (!preferences.getBoolean("catalog_iprd_seeded", false)) {
                    val removedIds = RadioStationStore.readRemovedStationIds(applicationContext)
                    val iprdStations = repository.loadIprdFullCatalog().filterNot { it.id in removedIds }
                    database.upsertStations(iprdStations)
                    val popularCountries = listOf(
                        "RU", "US", "GB", "DE", "FR", "KZ", "CA", "AU", "JP", "UA",
                        "IT", "ES", "BR", "IN", "NL", "PL", "TR", "KR", "MX", "CH",
                        "SE", "NO", "FI", "NZ", "ZA"
                    )
                    var countryImported = 0
                    popularCountries.forEach { code ->
                        val countryStations = runCatching {
                            repository.loadIprdCountryCatalog(code)
                        }.getOrDefault(emptyList())
                        val allowedStations = countryStations.filterNot { it.id in removedIds }
                        if (allowedStations.isNotEmpty()) {
                            database.upsertStations(allowedStations)
                            countryImported += allowedStations.size
                        }
                    }
                    preferences.edit {
                        putBoolean("catalog_iprd_seeded", true)
                        putInt("catalog_iprd_station_count", iprdStations.size + countryImported)
                    }
                }

                var offset = preferences.getInt("catalog_initial_offset", 0)
                var imported = 0
                var completed = false

                // Continue in chunks so WorkManager can safely resume from the last committed page.
                while (imported < 150_000) {
                    val page = repository.loadInitialStationsPage(offset, pageSize)
                    if (page.isEmpty()) {
                        completed = true
                        break
                    }
                    val removedIds = RadioStationStore.readRemovedStationIds(applicationContext)
                    val allowedPage = page.filterNot { it.id in removedIds }
                    database.upsertStations(allowedPage)
                    imported += page.size
                    offset += page.size
                    preferences.edit { putInt("catalog_initial_offset", offset) }

                    if (page.size < pageSize) {
                        completed = true
                        break
                    }
                }

                if (!completed) {
                    return@withContext Result.retry()
                }

                val syncStartedAt = System.currentTimeMillis()
                val lastSyncAt = preferences.getLong("catalog_last_sync_epoch_ms", syncStartedAt)
                val removedIds = RadioStationStore.readRemovedStationIds(applicationContext)
                syncRecentStationRecords(repository, database, removedIds, lastSyncAt)
                var currentCursor = preferences.getString("catalog_last_change_uuid", cursor).orEmpty()
                for (batchIndex in 0 until 20) {
                    val (changedIds, nextCursor) = repository.loadChangedStationUuids(currentCursor, pageSize)
                    if (changedIds.isEmpty() || nextCursor.isNullOrBlank() || nextCursor == currentCursor) break
                    val changedStations = repository.loadStationsByUuids(changedIds)
                    database.upsertStations(changedStations.filterNot { it.id in removedIds })
                    currentCursor = nextCursor
                    preferences.edit { putString("catalog_last_change_uuid", currentCursor) }
                    if (changedIds.size < pageSize) break
                }

                preferences.edit {
                    putBoolean("catalog_initial_complete", true)
                    putLong("catalog_initial_completed_at", System.currentTimeMillis())
                    putLong("catalog_last_sync_at", System.currentTimeMillis())
                    putLong("catalog_last_sync_epoch_ms", syncStartedAt)
                }

                val constraints = Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .build()
                RadioCatalogSyncScheduler.scheduleDelta(applicationContext, constraints)
                return@withContext Result.success()
            }

            val syncStartedAt = System.currentTimeMillis()
            val lastSyncAt = preferences.getLong(
                "catalog_last_sync_epoch_ms",
                preferences.getLong("catalog_initial_completed_at", syncStartedAt)
            )
            val removed = RadioStationStore.readRemovedStationIds(applicationContext)
            val recentCount = syncRecentStationRecords(repository, database, removed, lastSyncAt)

            var cursor = preferences.getString("catalog_last_change_uuid", null)
                ?: repository.loadLatestChangeUuid()
                ?: return@withContext Result.retry()

            var processedChanges = recentCount
            var batches = 0
            while (batches < 20) {
                val (changedIds, nextCursor) = repository.loadChangedStationUuids(cursor, pageSize)
                if (changedIds.isEmpty() || nextCursor.isNullOrBlank() || nextCursor == cursor) break

                val changedStations = repository.loadStationsByUuids(changedIds)
                if (changedStations.isNotEmpty()) {
                    database.upsertStations(changedStations.filterNot { it.id in removed })
                }

                cursor = nextCursor
                preferences.edit { putString("catalog_last_change_uuid", cursor) }
                processedChanges += changedIds.size
                batches++
                if (changedIds.size < pageSize) break
            }

            preferences.edit {
                putLong("catalog_last_sync_at", System.currentTimeMillis())
                putLong("catalog_last_sync_epoch_ms", syncStartedAt)
                putInt("catalog_last_sync_changes", processedChanges)
            }
            Result.success()
        } catch (_: Exception) {
            Result.retry()
        }
    }
    private fun syncRecentStationRecords(
        repository: RadioBrowserRepository,
        database: RadioCatalogDatabase,
        removedIds: Set<String>,
        lastSyncAt: Long
    ): Int {
        var offset = 0
        var imported = 0
        var batches = 0
        val pageSize = 1000

        while (batches < 100) {
            val page = repository.loadRecentlyChangedStations(offset, pageSize)
            if (page.isEmpty()) break

            val newOrChanged = page.filter { parseChangeTime(it.lastChangeTime) > lastSyncAt }
            if (newOrChanged.isNotEmpty()) {
                database.upsertStations(newOrChanged.filterNot { it.id in removedIds })
                imported += newOrChanged.size
            }

            val oldestOnPage = page.map { parseChangeTime(it.lastChangeTime) }.filter { it > 0L }.minOrNull() ?: 0L
            if (page.size < pageSize || oldestOnPage <= lastSyncAt) break

            offset += page.size
            batches++
        }
        return imported
    }

    private fun parseChangeTime(value: String): Long {
        if (value.isBlank()) return 0L
        return try {
            Instant.parse(value).toEpochMilli()
        } catch (_: Exception) {
            try {
                SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
                    .apply { timeZone = TimeZone.getTimeZone("UTC") }
                    .parse(value)?.time ?: 0L
            } catch (_: Exception) {
                0L
            }
        }
    }
}
