package com.freeradio.slim

import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import java.util.concurrent.TimeUnit

class RadioBrowserRepository {
    private val client = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS).readTimeout(15, TimeUnit.SECONDS).build()
    private val base = "https://de1.api.radio-browser.info/json"

    fun genres(): List<String> = listOf(
        "Поп", "Рок", "Электронная музыка", "EDM", "Джаз", "Блюз",
        "Классика", "Ретро", "Хип-хоп", "R&B", "Рэп", "Шансон",
        "Новости", "Спорт", "Chillout", "Lounge", "Регги", "Метал", "Другое"
    )

    fun loadStations(genre: String? = null, search: String = "", offset: Int = 0): List<Station> {
        val path = when {
            search.isNotBlank() -> "/stations/search?name=${enc(search)}&limit=100&offset=$offset&order=clickcount&reverse=true"
            !genre.isNullOrBlank() && genre != "Все" -> "/stations/search?tag=${enc(genre)}&limit=100&offset=$offset&order=clickcount&reverse=true"
            else -> "/stations/topvote/100?offset=$offset"
        }
        val req = Request.Builder().url(base + path).header("User-Agent", "FreeRadio-Slim/1.0").build()
        client.newCall(req).execute().use { response ->
            if (!response.isSuccessful) error("Каталог радио недоступен: HTTP ${response.code}")
            val arr = JSONArray(response.body?.string().orEmpty())
            return (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val stream = o.optString("url_resolved").ifBlank { o.optString("url") }
                if (!stream.startsWith("http")) return@mapNotNull null
                Station(
                    id = o.optString("stationuuid", stream),
                    name = o.optString("name", "Без названия"),
                    url = stream,
                    genre = o.optString("tags").split(",").firstOrNull()?.trim().orEmpty().ifBlank { genre ?: "Другое" },
                    country = o.optString("country"),
                    bitrate = o.optInt(" bitrate", o.optInt("bitrate", 0)),
                    codec = o.optString("codec")
                )
            }
        }
    }
    private fun enc(s: String) = java.net.URLEncoder.encode(s, "UTF-8")
}
