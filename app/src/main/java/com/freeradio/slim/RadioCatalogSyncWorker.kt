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
import java.util.concurrent.TimeUnit

object RadioCatalogSyncScheduler {
    private const val INITIAL_WORK = "freeradio-catalog-initial"
    private const val DAILY_WORK = "freeradio-catalog-delta-daily"

    fun schedule(context: Context) {
        val preferences = context.getSharedPreferences(RadioStationStore.PREFS, Context.MODE_PRIVATE)
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()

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
            scheduleDaily(context, constraints)
        }
    }

    fun requestIncrementalSync(context: Context) {
        val preferences = context.getSharedPreferences(RadioStationStore.PREFS, Context.MODE_PRIVATE)
        if (!preferences.getBoolean("catalog_initial_complete", false)) {
            schedule(context)
            return
        }
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()
        val request = OneTimeWorkRequestBuilder<RadioCatalogSyncWorker>()
            .setConstraints(constraints)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(
            "freeradio-catalog-sync-now",
            ExistingWorkPolicy.KEEP,
            request
        )
    }

    internal fun scheduleDaily(context: Context, constraints: Constraints) {
        val daily = PeriodicWorkRequestBuilder<RadioCatalogSyncWorker>(24, TimeUnit.HOURS)
            .setConstraints(constraints)
            .build()
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(
            DAILY_WORK,
            ExistingPeriodicWorkPolicy.KEEP,
            daily
        )
    }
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
            val initialComplete = preferences.getBoolean("catalog_initial_complete", false)
            if (!initialComplete) {
                var cursor = preferences.getString("catalog_last_change_uuid", null)
                if (cursor.isNullOrBlank()) {
                    cursor = repository.loadLatestChangeUuid()
                        ?: return@withContext Result.retry()
                    preferences.edit().putString("catalog_last_change_uuid", cursor).apply()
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
                    preferences.edit()
                        .putBoolean("catalog_iprd_seeded", true)
                        .putInt("catalog_iprd_station_count", iprdStations.size + countryImported)
                        .apply()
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
                    preferences.edit().putInt("catalog_initial_offset", offset).apply()

                    if (page.size < pageSize) {
                        completed = true
                        break
                    }
                }

                if (!completed) {
                    return@withContext Result.retry()
                }

                preferences.edit()
                    .putBoolean("catalog_initial_complete", true)
                    .putLong("catalog_initial_completed_at", System.currentTimeMillis())
                    .putLong("catalog_last_sync_at", System.currentTimeMillis())
                    .apply()

                val constraints = Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .build()
                RadioCatalogSyncScheduler.scheduleDaily(applicationContext, constraints)
                return@withContext Result.success()
            }

            var cursor = preferences.getString("catalog_last_change_uuid", null)
                ?: repository.loadLatestChangeUuid()
                ?: return@withContext Result.retry()

            var processedChanges = 0
            var batches = 0
            while (batches < 20) {
                val (changedIds, nextCursor) = repository.loadChangedStationUuids(cursor, pageSize)
                if (changedIds.isEmpty() || nextCursor.isNullOrBlank() || nextCursor == cursor) break

                val changedStations = repository.loadStationsByUuids(changedIds)
                if (changedStations.isNotEmpty()) {
                    val removed = RadioStationStore.readRemovedStationIds(applicationContext)
                    database.upsertStations(changedStations.filterNot { it.id in removed })
                }

                cursor = nextCursor
                preferences.edit().putString("catalog_last_change_uuid", cursor).apply()
                processedChanges += changedIds.size
                batches++
                if (changedIds.size < pageSize) break
            }

            preferences.edit()
                .putLong("catalog_last_sync_at", System.currentTimeMillis())
                .putInt("catalog_last_sync_changes", processedChanges)
                .apply()
            Result.success()
        } catch (_: Exception) {
            Result.retry()
        }
    }
}
