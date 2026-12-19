package com.freeradio.slim

import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import java.util.Locale
import java.util.concurrent.TimeUnit

class RadioBrowserRepository {
    private val client = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    private val base = "https://de1.api.radio-browser.info/json"

    fun genres(language: String): List<GenreOption> {
        val tags = listOf(
            "pop", "rock", "electronic", "edm", "jazz", "blues",
            "classical", "retro", "hip-hop", "rnb", "rap", "news",
            "sports", "chillout", "lounge", "reggae", "metal"
        )
        val ru = listOf(
            "Поп", "Рок", "Электронная музыка", "EDM", "Джаз", "Блюз",
            "Классика", "Ретро", "Хип-хоп", "R&B", "Рэп", "Новости",
            "Спорт", "Chillout", "Lounge", "Регги", "Метал"
        )
        val en = listOf(
            "Pop", "Rock", "Electronic", "EDM", "Jazz", "Blues",
            "Classical", "Retro", "Hip-hop", "R&B", "Rap", "News",
            "Sports", "Chillout", "Lounge", "Reggae", "Metal"
        )
        val labels = if (language == "en") en else ru
        return listOf(GenreOption("", if (language == "en") "All genres" else "Все жанры")) +
            tags.mapIndexed { index, tag -> GenreOption(tag, labels[index]) }
    }

    fun loadCountries(language: String): List<RadioCountry> {
        val request = Request.Builder()
            .url("$base/countrycodes?order=stationcount&reverse=true&limit=1000")
            .header("User-Agent", "FreeRadio-Slim/1.1")
            .build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) error("Country list unavailable: HTTP ${response.code}")
            val array = JSONArray(response.body?.string().orEmpty())
            val displayLocale = if (language == "en") Locale.ENGLISH else Locale("ru")
            val deviceLocale = Locale.getDefault()
            return (0 until array.length()).mapNotNull { index ->
                val item = array.optJSONObject(index) ?: return@mapNotNull null
                val code = item.optString("name").uppercase(Locale.ROOT)
                if (code.length != 2) return@mapNotNull null
                val name = Locale("", code).getDisplayCountry(displayLocale)
                    .ifBlank { Locale("", code).getDisplayCountry(deviceLocale) }
                    .ifBlank { code }
                RadioCountry(code, name, item.optInt("stationcount", 0))
            }.sortedBy { it.name.lowercase(displayLocale) }
        }
    }

    fun loadStations(
        genre: String? = null,
        search: String = "",
        countryCode: String? = null,
        offset: Int = 0
    ): List<Station> {
        val parameters = mutableListOf(
            "limit=100",
            "offset=$offset",
            "order=clickcount",
            "reverse=true"
        )
        if (!search.isNullOrBlank()) parameters += "name=${enc(search)}"
        if (!genre.isNullOrBlank()) parameters += "tag=${enc(genre)}"
        if (!countryCode.isNullOrBlank()) parameters += "countrycode=${enc(countryCode.uppercase(Locale.ROOT))}"

        val request = Request.Builder()
            .url("$base/stations/search?${parameters.joinToString("&")}")
            .header("User-Agent", "FreeRadio-Slim/1.1")
            .build()

        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) error("Radio catalog unavailable: HTTP ${response.code}")
            val array = JSONArray(response.body?.string().orEmpty())
            return (0 until array.length()).mapNotNull { index ->
                val item = array.optJSONObject(index) ?: return@mapNotNull null
                val stream = item.optString("url_resolved").ifBlank { item.optString("url") }
                if (!(stream.startsWith("http://") || stream.startsWith("https://"))) return@mapNotNull null
                Station(
                    id = item.optString("stationuuid", stream),
                    name = item.optString("name", "Unnamed station"),
                    url = stream,
                    genre = item.optString("tags").split(",").firstOrNull()?.trim().orEmpty(),
                    country = item.optString("country"),
                    bitrate = item.optInt("bitrate", 0),
                    codec = item.optString("codec"),
                    countryCode = item.optString("countrycode").uppercase(Locale.ROOT),
                    lastCheckOk = if (item.has("lastcheckok")) item.optInt("lastcheckok") == 1 else null
                )
            }
        }
    }

    private fun enc(value: String) = java.net.URLEncoder.encode(value, "UTF-8")
}
