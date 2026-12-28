package com.freeradio.slim

import android.content.ContentValues
import androidx.core.database.sqlite.transaction
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.util.Locale

/**
 * Persistent local radio catalogue. The directory can contain tens of thousands of stations,
 * so it must not be kept as one large SharedPreferences JSON value.
 */
class RadioCatalogDatabase private constructor(context: Context) :
    SQLiteOpenHelper(context.applicationContext, "freeradio_catalog.db", null, 1) {

    companion object {
        @Volatile private var instance: RadioCatalogDatabase? = null

        fun get(context: Context): RadioCatalogDatabase =
            instance ?: synchronized(this) {
                instance ?: RadioCatalogDatabase(context).also { instance = it }
            }

        private const val TABLE = "stations"
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE $TABLE (
                url_key TEXT PRIMARY KEY NOT NULL,
                url TEXT NOT NULL,
                station_id TEXT NOT NULL,
                name TEXT NOT NULL,
                genre TEXT NOT NULL DEFAULT '',
                genre_tags TEXT NOT NULL DEFAULT '|',
                country TEXT NOT NULL DEFAULT '',
                country_code TEXT NOT NULL DEFAULT '',
                bitrate INTEGER NOT NULL DEFAULT 0,
                codec TEXT NOT NULL DEFAULT '',
                source TEXT NOT NULL DEFAULT '',
                is_custom INTEGER NOT NULL DEFAULT 0,
                change_uuid TEXT NOT NULL DEFAULT '',
                last_change_time TEXT NOT NULL DEFAULT '',
                health_working INTEGER NOT NULL DEFAULT 1,
                failed_since INTEGER NOT NULL DEFAULT 0,
                last_checked_at INTEGER NOT NULL DEFAULT 0,
                is_removed INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX idx_stations_id ON $TABLE(station_id)")
        db.execSQL("CREATE INDEX idx_stations_country ON $TABLE(country_code)")
        db.execSQL("CREATE INDEX idx_stations_health ON $TABLE(last_checked_at)")
        db.execSQL("CREATE INDEX idx_stations_removed ON $TABLE(is_removed)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

    fun upsertStations(stations: List<Station>) {
        if (stations.isEmpty()) return
        val db = writableDatabase
        db.transaction {
            stations.forEach { incoming ->
                val url = incoming.url.trim()
                if (!isHttpUrl(url)) return@forEach
                val key = normalizeUrl(url)
                val namedMatch = findStrongNameMatch(
                    db,
                    incoming.name,
                    incoming.countryCode,
                    incoming.genre
                )
                val existing = findByUrl(db, key) ?: namedMatch
                val chosen = merge(existing, incoming.copy(url = url))
                val upstreamReportsBroken = incoming.lastCheckOk == false
                val alreadyFailed = existing?.working == false
                val firstFailureAt = when {
                    alreadyFailed -> existing?.failedSince ?: 0L
                    upstreamReportsBroken -> System.currentTimeMillis()
                    else -> 0L
                }
                val healthCheckedAt = when {
                    alreadyFailed -> existing?.lastCheckedAt ?: 0L
                    upstreamReportsBroken -> firstFailureAt
                    else -> existing?.lastCheckedAt ?: 0L
                }
                val values = ContentValues().apply {
                    put("url_key", key)
                    put("url", chosen.url)
                    put("station_id", chosen.id)
                    put("name", chosen.name.take(400))
                    put("genre", chosen.genre)
                    put("genre_tags", encodeTags(chosen.genreTags))
                    put("country", chosen.country)
                    put("country_code", chosen.countryCode.uppercase(Locale.ROOT))
                    put("bitrate", chosen.bitrate)
                    put("codec", chosen.codec)
                    put("source", chosen.source)
                    put("is_custom", if (chosen.isCustom) 1 else 0)
                    put("change_uuid", chosen.changeUuid)
                    put("last_change_time", chosen.lastChangeTime)
                    put("health_working", if (alreadyFailed || upstreamReportsBroken) 0 else 1)
                    put("failed_since", firstFailureAt)
                    put("last_checked_at", healthCheckedAt)
                    put("is_removed", 0)
                }
                if (existing != null && existing.url.isNotBlank() && normalizeUrl(existing.url) != key) {
                    db.delete(TABLE, "url_key=?", arrayOf(normalizeUrl(existing.url)))
                }
                db.insertWithOnConflict(TABLE, null, values, SQLiteDatabase.CONFLICT_REPLACE)
            }
        }
    }

    fun queryStations(
        countryCode: String? = null,
        genreTag: String? = null,
        search: String = "",
        offset: Int = 0,
        limit: Int = 100
    ): List<Station> {
        val (where, args) = buildFilter(countryCode, genreTag, search)
        val sql = "SELECT * FROM $TABLE WHERE is_removed=0$where " +
            "ORDER BY CASE WHEN health_working=0 THEN 1 ELSE 0 END, name COLLATE NOCASE LIMIT ? OFFSET ?"
        val selectionArgs = args + listOf(limit.coerceIn(1, 1000).toString(), offset.coerceAtLeast(0).toString())
        return readableDatabase.rawQuery(sql, selectionArgs.toTypedArray()).use { cursor ->
            buildList {
                while (cursor.moveToNext()) add(cursor.toStation())
            }
        }
    }

    fun countStations(countryCode: String? = null, genreTag: String? = null, search: String = ""): Int {
        val (where, args) = buildFilter(countryCode, genreTag, search)
        return readableDatabase.rawQuery(
            "SELECT COUNT(*) FROM $TABLE WHERE is_removed=0$where",
            args.toTypedArray()
        ).use { cursor -> if (cursor.moveToFirst()) cursor.getInt(0) else 0 }
    }

    fun queryStationsByIds(ids: Set<String>): List<Station> {
        if (ids.isEmpty()) return emptyList()
        val result = mutableListOf<Station>()
        ids.toList().chunked(400).forEach { chunk ->
            val placeholders = chunk.joinToString(",") { "?" }
            readableDatabase.rawQuery(
                "SELECT * FROM $TABLE WHERE is_removed=0 AND station_id IN ($placeholders) ORDER BY name COLLATE NOCASE",
                chunk.toTypedArray()
            ).use { cursor ->
                while (cursor.moveToNext()) result += cursor.toStation()
            }
        }
        return result.distinctBy { it.url }
    }

    fun queryStationsByUrls(urls: Set<String>): List<Station> {
        if (urls.isEmpty()) return emptyList()
        val result = mutableListOf<Station>()
        urls.map { it.trim().lowercase(Locale.ROOT) }.chunked(400).forEach { chunk ->
            val placeholders = chunk.joinToString(",") { "?" }
            readableDatabase.rawQuery(
                "SELECT * FROM $TABLE WHERE url_key IN ($placeholders)",
                chunk.toTypedArray()
            ).use { cursor ->
                while (cursor.moveToNext()) result += cursor.toStation()
            }
        }
        return result.distinctBy { it.url }
    }

    /** Returns the least recently checked custom and non-Radio-Browser streams. */
    fun queryStationsForHealth(limit: Int = 2000): List<Station> {
        return readableDatabase.rawQuery(
            "SELECT * FROM $TABLE WHERE is_removed=0 AND (is_custom=1 OR source NOT LIKE '%Radio Browser%') " +
                "ORDER BY last_checked_at ASC, url_key ASC LIMIT ?",
            arrayOf(limit.coerceIn(1, 5000).toString())
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) add(cursor.toStation())
            }
        }
    }

    /** Selects the next candidates for an incremental catalogue refresh without deleting saved rows. */
    fun queryStationSnapshot(limit: Int = 5000): List<Station> =
        readableDatabase.rawQuery(
            "SELECT * FROM $TABLE WHERE is_removed=0 ORDER BY last_checked_at ASC, url_key ASC LIMIT ?",
            arrayOf(limit.coerceIn(1, 10_000).toString())
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) add(cursor.toStation())
            }
        }

    /** Return a deduplicated playback queue for country/genre filters. */
    fun queryRandomWorkingStations(
        countryCode: String? = null,
        genreTag: String? = null,
        limit: Int = 250
    ): List<Station> {
        val (where, args) = buildFilter(countryCode, genreTag, "")
        val sql = "SELECT * FROM $TABLE WHERE is_removed=0 AND health_working=1 AND is_custom=0$where " +
            "ORDER BY RANDOM() LIMIT ?"
        return readableDatabase.rawQuery(
            sql,
            (args + limit.coerceIn(1, 1000).toString()).toTypedArray()
        ).use { cursor ->
            buildList { while (cursor.moveToNext()) add(cursor.toStation()) }
        }
    }

    /** Returns a random queue from the selected country and genre. */
    fun queryRandomWorkingStations(
        countryCode: String? = null,
        genreTag: String? = null,
        limit: Int = 250
    ): List<Station> {
        val (where, args) = buildFilter(countryCode, genreTag, "")
        val sql = "SELECT * FROM $TABLE WHERE is_removed=0 AND health_working=1 AND is_custom=0$where ORDER BY RANDOM() LIMIT ?"
        return readableDatabase.rawQuery(
            sql,
            (args + limit.coerceIn(1, 1000).toString()).toTypedArray()
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) add(cursor.toStation())
            }
        }
    }

    fun countAllStations(): Int =
        readableDatabase.rawQuery(
            "SELECT COUNT(*) FROM $TABLE WHERE is_removed=0",
            null
        ).use { cursor -> if (cursor.moveToFirst()) cursor.getInt(0) else 0 }

    fun hasSavedCatalog(): Boolean = countAllStations() > 0

    private fun findStrongNameMatch(
        db: SQLiteDatabase,
        name: String,
        countryCode: String
    ): ExistingStation? {
        val normalized = normalizeStationName(name)
        if (normalized.length < 5) return null
        val country = countryCode.trim().uppercase(Locale.ROOT)
        return db.rawQuery(
            "SELECT station_id, url, name, genre, genre_tags, country, country_code, bitrate, codec, source, is_custom, change_uuid, last_change_time, health_working, failed_since, last_checked_at, is_removed " +
                "FROM $TABLE WHERE is_removed=0 AND is_custom=0 AND LOWER(name)=? AND country_code=? " +
                "ORDER BY CASE WHEN source LIKE '%Radio Browser%' THEN 0 ELSE 1 END LIMIT 1",
            arrayOf(normalized, country)
        ).use { cursor ->
            if (!cursor.moveToFirst()) null else ExistingStation(
                id = cursor.getString(0),
                url = cursor.getString(1),
                name = cursor.getString(2),
                genre = cursor.getString(3),
                genreTags = decodeTags(cursor.getString(4)),
                country = cursor.getString(5),
                countryCode = cursor.getString(6),
                bitrate = cursor.getInt(7),
                codec = cursor.getString(8),
                source = cursor.getString(9),
                isCustom = cursor.getInt(10) == 1,
                changeUuid = cursor.getString(11),
                lastChangeTime = cursor.getString(12),
                working = cursor.getInt(13) == 1,
                failedSince = cursor.getLong(14),
                lastCheckedAt = cursor.getLong(15),
                isRemoved = cursor.getInt(16) == 1
            )
        }
    }

    private fun normalizeStationName(value: String): String =
        value.lowercase(Locale.ROOT)
            .replace(Regex("""\\([^)]*\\)|\\[[^]]*\\]"""), " ")
            .replace(Regex("""[^\\p{L}\\p{N}]+"""), " ")
            .replace(Regex("""\\s+"""), " ")
            .trim()


    /**
     * Applies the upstream Radio Browser daily health snapshot to every matching local row.
     * This avoids requesting each station UUID individually.
     */
    fun updateRadioBrowserHealth(brokenStationIds: Set<String>, checkedAt: Long) {
        val db = writableDatabase
        db.transaction {
            db.execSQL("CREATE TEMP TABLE IF NOT EXISTS tmp_broken_station_ids (station_id TEXT PRIMARY KEY)")
            db.delete("tmp_broken_station_ids", null, null)
            brokenStationIds.forEach { id ->
                val values = ContentValues().apply { put("station_id", id) }
                db.insertWithOnConflict(
                    "tmp_broken_station_ids",
                    null,
                    values,
                    SQLiteDatabase.CONFLICT_IGNORE
                )
            }

            db.execSQL(
                """
                UPDATE $TABLE
                SET health_working=0,
                    failed_since=CASE
                        WHEN health_working=0 AND failed_since>0 THEN failed_since
                        ELSE ?
                    END,
                    last_checked_at=?
                WHERE is_removed=0
                  AND is_custom=0 AND source LIKE '%Radio Browser%'
                  AND station_id IN (SELECT station_id FROM tmp_broken_station_ids)
                """.trimIndent(),
                arrayOf(checkedAt, checkedAt)
            )
            db.execSQL(
                """
                UPDATE $TABLE
                SET health_working=1, failed_since=0, last_checked_at=?
                WHERE is_removed=0
                  AND is_custom=0 AND source LIKE '%Radio Browser%'
                  AND station_id NOT IN (SELECT station_id FROM tmp_broken_station_ids)
                """.trimIndent(),
                arrayOf(checkedAt)
            )
        }
    }

    /** Finds Radio Browser streams whose upstream health checker has marked broken for 7 days. */
    fun findExpiredRadioBrowserStations(failedBefore: Long): Set<String> {
        return readableDatabase.rawQuery(
            """
            SELECT station_id FROM $TABLE
            WHERE is_removed=0
              AND is_custom=0
              AND source LIKE '%Radio Browser%'
              AND health_working=0
              AND failed_since>0
              AND failed_since<=?
            """.trimIndent(),
            arrayOf(failedBefore.toString())
        ).use { cursor ->
            buildSet {
                while (cursor.moveToNext()) add(cursor.getString(0))
            }
        }
    }

    fun readHealth(stationIds: Set<String>? = null): Map<String, StationHealth> {
        val result = linkedMapOf<String, StationHealth>()
        if (stationIds.isNullOrEmpty()) {
            readableDatabase.rawQuery(
                "SELECT station_id, health_working, failed_since, last_checked_at FROM $TABLE WHERE health_working=0 AND is_removed=0",
                null
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    result[cursor.getString(0)] = StationHealth(
                        working = cursor.getInt(1) == 1,
                        failedSince = cursor.getLong(2),
                        lastCheckedAt = cursor.getLong(3)
                    )
                }
            }
            return result
        }

        stationIds.toList().chunked(400).forEach { chunk ->
            val placeholders = chunk.joinToString(",") { "?" }
            readableDatabase.rawQuery(
                "SELECT station_id, health_working, failed_since, last_checked_at FROM $TABLE WHERE station_id IN ($placeholders) AND is_removed=0",
                chunk.toTypedArray()
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    result[cursor.getString(0)] = StationHealth(
                        working = cursor.getInt(1) == 1,
                        failedSince = cursor.getLong(2),
                        lastCheckedAt = cursor.getLong(3)
                    )
                }
            }
        }
        return result
    }

    fun saveHealth(health: Map<String, StationHealth>) {
        if (health.isEmpty()) return
        val db = writableDatabase
        db.transaction {
            health.forEach { (id, state) ->
                val values = ContentValues().apply {
                    put("health_working", if (state.working) 1 else 0)
                    put("failed_since", state.failedSince)
                    put("last_checked_at", state.lastCheckedAt)
                }
                db.update(TABLE, values, "station_id=?", arrayOf(id))
            }
        }
    }

    fun removeStationIds(ids: Set<String>) {
        if (ids.isEmpty()) return
        val db = writableDatabase
        db.transaction {
            ids.chunked(400).forEach { chunk ->
                val placeholders = chunk.joinToString(",") { "?" }
                val values = ContentValues().apply { put("is_removed", 1) }
                db.update(TABLE, values, "station_id IN ($placeholders)", chunk.toTypedArray())
            }
        }
    }

    private fun buildFilter(
        countryCode: String?,
        genreTag: String?,
        search: String
    ): Pair<String, List<String>> {
        val clauses = mutableListOf<String>()
        val args = mutableListOf<String>()
        countryCode?.takeIf { it.isNotBlank() }?.let {
            clauses += "country_code=?"
            args += it.uppercase(Locale.ROOT)
        }
        genreTag?.takeIf { it.isNotBlank() }?.let {
            val normalized = it.lowercase(Locale.ROOT)
                .replace("|", "")
                .replace('-', ' ')
                .replace('_', ' ')
                .trim()
            val variants = setOf(
                normalized,
                normalized.replace(' ', '-'),
                normalized.replace(' ', '_')
            ).filter { tag -> tag.isNotBlank() }
            val tagMatches = variants.joinToString(" OR ") { "LOWER(genre_tags) LIKE ?" }
            clauses += "($tagMatches OR LOWER(genre) LIKE ?)"
            variants.forEach { tag -> args += "%|$tag|%" }
            args += "%$normalized%"
        }
        search.takeIf { it.isNotBlank() }?.let {
            clauses += "(name LIKE ? OR country LIKE ? OR genre_tags LIKE ?)"
            val value = "%$it%"
            args += value
            args += value
            args += value
        }
        return (if (clauses.isEmpty()) "" else " AND " + clauses.joinToString(" AND ")) to args
    }

    private fun findByUrl(db: SQLiteDatabase, key: String): ExistingStation? {
        return db.rawQuery(
            "SELECT station_id, url, name, genre, genre_tags, country, country_code, bitrate, codec, source, is_custom, change_uuid, last_change_time, health_working, failed_since, last_checked_at, is_removed FROM $TABLE WHERE url_key=? LIMIT 1",
            arrayOf(key)
        ).use { cursor ->
            if (!cursor.moveToFirst()) null else ExistingStation(
                id = cursor.getString(0),
                url = cursor.getString(1),
                name = cursor.getString(2),
                genre = cursor.getString(3),
                genreTags = decodeTags(cursor.getString(4)),
                country = cursor.getString(5),
                countryCode = cursor.getString(6),
                bitrate = cursor.getInt(7),
                codec = cursor.getString(8),
                source = cursor.getString(9),
                isCustom = cursor.getInt(10) == 1,
                changeUuid = cursor.getString(11),
                lastChangeTime = cursor.getString(12),
                working = cursor.getInt(13) == 1,
                failedSince = cursor.getLong(14),
                lastCheckedAt = cursor.getLong(15),
                isRemoved = cursor.getInt(16) == 1
            )
        }
    }

    private data class ExistingStation(
        val id: String,
        val url: String,
        val name: String,
        val genre: String,
        val genreTags: List<String>,
        val country: String,
        val countryCode: String,
        val bitrate: Int,
        val codec: String,
        val source: String,
        val isCustom: Boolean,
        val changeUuid: String,
        val lastChangeTime: String,
        val working: Boolean,
        val failedSince: Long,
        val lastCheckedAt: Long,
        val isRemoved: Boolean
    )

    private fun merge(old: ExistingStation?, incoming: Station): Station {
        if (old == null) return incoming
        val incomingHasUuid = incoming.id.matches(Regex("(?i)[0-9a-f-]{36}"))
        val oldHasUuid = old.id.matches(Regex("(?i)[0-9a-f-]{36}"))
        val preferred = if (incomingHasUuid && !oldHasUuid) incoming else incoming.copy(
            id = old.id.takeIf { oldHasUuid } ?: incoming.id
        )
        return preferred.copy(
            url = incoming.url.ifBlank { old.url },
            name = preferred.name.ifBlank { old.name },
            genre = preferred.genre.ifBlank { old.genre },
            genreTags = (old.genreTags + incoming.genreTags).distinct(),
            country = preferred.country.ifBlank { old.country },
            countryCode = preferred.countryCode.ifBlank { old.countryCode },
            bitrate = if (preferred.bitrate > 0) preferred.bitrate else old.bitrate,
            codec = preferred.codec.ifBlank { old.codec },
            source = listOf(old.source, incoming.source).filter { it.isNotBlank() }.distinct().joinToString(" + "),
            isCustom = old.isCustom || incoming.isCustom,
            changeUuid = preferred.changeUuid.ifBlank { old.changeUuid },
            lastChangeTime = preferred.lastChangeTime.ifBlank { old.lastChangeTime }
        )
    }

    private fun Cursor.toStation(): Station {
        val tags = decodeTags(getString(getColumnIndexOrThrow("genre_tags")))
        return Station(
            id = getString(getColumnIndexOrThrow("station_id")),
            name = getString(getColumnIndexOrThrow("name")),
            url = getString(getColumnIndexOrThrow("url")),
            genre = getString(getColumnIndexOrThrow("genre")),
            country = getString(getColumnIndexOrThrow("country")),
            countryCode = getString(getColumnIndexOrThrow("country_code")),
            bitrate = getInt(getColumnIndexOrThrow("bitrate")),
            codec = getString(getColumnIndexOrThrow("codec")),
            source = getString(getColumnIndexOrThrow("source")),
            isCustom = getInt(getColumnIndexOrThrow("is_custom")) == 1,
            genreTags = tags,
            changeUuid = getString(getColumnIndexOrThrow("change_uuid")),
            lastChangeTime = getString(getColumnIndexOrThrow("last_change_time"))
        )
    }

    private fun encodeTags(tags: List<String>): String {
        val clean = tags.map { it.lowercase(Locale.ROOT).replace("|", "").trim() }.filter { it.isNotBlank() }.distinct()
        return if (clean.isEmpty()) "|" else "|" + clean.joinToString("|") + "|"
    }

    private fun decodeTags(value: String?): List<String> =
        value.orEmpty().split('|').map { it.trim() }.filter { it.isNotBlank() }

    private fun isHttpUrl(url: String) =
        url.startsWith("http://", true) || url.startsWith("https://", true)

    private fun normalizeUrl(url: String): String = url.trim().lowercase(Locale.ROOT)
}
