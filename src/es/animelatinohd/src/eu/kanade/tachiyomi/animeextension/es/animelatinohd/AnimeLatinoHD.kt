package eu.kanade.tachiyomi.animeextension.es.animelatinohd

import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
import aniyomi.lib.doodextractor.DoodExtractor
import aniyomi.lib.filemoonextractor.FilemoonExtractor
import aniyomi.lib.okruextractor.OkruExtractor
import aniyomi.lib.streamtapeextractor.StreamTapeExtractor
import aniyomi.lib.streamwishextractor.StreamWishExtractor
import eu.kanade.tachiyomi.animeextension.es.animelatinohd.extractors.SolidFilesExtractor
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.util.asJsoup
import keiyoushi.annotation.Source
import keiyoushi.utils.AnimeHttpLegacySource
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parallelCatchingFlatMapBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import okhttp3.Response
import uy.kohesive.injekt.injectLazy

@Source
abstract class AnimeLatinoHD :
    AnimeHttpLegacySource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    private val json: Json by injectLazy()

    private val preferences by getPreferencesLazy()

    companion object {
        const val PREF_QUALITY_KEY = "preferred_quality"
        const val PREF_QUALITY_DEFAULT = "1080"
        private val QUALITY_LIST = arrayOf("1080", "720", "480", "360")

        private const val PREF_SERVER_KEY = "preferred_server"
        private const val PREF_SERVER_DEFAULT = "Delta"
        private val SERVER_LIST = arrayOf(
            "Gamma", "Delta", "Epsilon",
            "YourUpload", "BurstCloud", "Voe", "Mp4Upload", "Doodstream",
            "Upload", "Upstream", "StreamTape", "Amazon",
            "Fastream", "Filemoon", "StreamWish", "Okru", "Streamlare",
            "FileLions", "StreamHideVid", "SolidFiles", "Od.lk", "CldUp",
        )

        private const val PREF_LANGUAGE_KEY = "preferred_language"
        private const val PREF_LANGUAGE_DEFAULT = "[LAT]"
        private val LANGUAGE_LIST = arrayOf("[LAT]", "[SUB]", "[ESP]")
    }

    override fun popularAnimeRequest(page: Int): Request = GET("$baseUrl/directorio?page=$page")

    override fun popularAnimeParse(response: Response): AnimesPage = searchAnimeParse(response)

    override fun latestUpdatesRequest(page: Int): Request = GET("$baseUrl/directorio?page=$page&status=1")

    override fun latestUpdatesParse(response: Response): AnimesPage = searchAnimeParse(response)

    override fun searchAnimeRequest(page: Int, query: String, filters: AnimeFilterList): Request {
        val filterList = if (filters.isEmpty()) getFilterList() else filters
        val genreFilter = filterList.find { it is GenreFilter } as GenreFilter
        val stateFilter = filterList.find { it is StateFilter } as StateFilter
        val typeFilter = filterList.find { it is TypeFilter } as TypeFilter

        val filterUrl = if (query.isBlank()) {
            "$baseUrl/directorio?page=$page&genre=${genreFilter.toUriPart()}&status=${stateFilter.toUriPart()}&type=${typeFilter.toUriPart()}"
        } else {
            "$baseUrl/directorio?page=$page&search=$query"
        }

        return GET(filterUrl)
    }

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        AnimeFilter.Header("La busqueda por texto ignora los filtros"),
        GenreFilter(),
        StateFilter(),
        TypeFilter(),
    )

    override fun searchAnimeParse(response: Response): AnimesPage {
        val document = response.asJsoup()
        val animeList = mutableListOf<SAnime>()
        val hasNextPage = document.select("nav[aria-label=Paginación] a[rel=next]").any()

        document.select("main a[href^=/anime/]").forEach { element ->
            val title = element.selectFirst("h3")?.text()?.trim().orEmpty()
            if (title.isBlank()) return@forEach

            val href = element.attr("href")
            val img = element.selectFirst("img")?.attr("src").orEmpty()

            val anime = SAnime.create().apply {
                this.title = title
                setUrlWithoutDomain(externalOrInternalImg(href.removePrefix("/")))
                thumbnail_url = img
            }
            animeList.add(anime)
        }

        return AnimesPage(animeList, hasNextPage)
    }

    override fun animeDetailsParse(response: Response): SAnime {
        val document = response.asJsoup()
        val newAnime = SAnime.create()

        newAnime.title = document.selectFirst("main h1")?.text()?.trim().orEmpty()
        newAnime.genre = document.select("main a[href^=/genero/]").joinToString { it.text().trim() }
        newAnime.description = document.selectFirst("main div.max-w-4xl p")?.text()?.trim().orEmpty()
        val statusText = document.select("main span").firstOrNull {
            val txt = it.text().trim()
            txt.equals("Finalizado", true) || txt.equals("En Emisión", true) || txt.equals("Pausado", true) || txt.equals("Próximamente", true)
        }?.text().orEmpty()
        newAnime.status = parseStatus(statusText)
        newAnime.thumbnail_url = document.selectFirst("main img[src*=/t/p/w300/]")?.attr("src")
            ?: document.selectFirst("meta[property=og:image]")?.attr("content")

        return newAnime
    }

    override fun episodeListParse(response: Response): List<SEpisode> {
        val document = response.asJsoup()
        val episodeList = mutableListOf<SEpisode>()

        document.select("section#episodes a[href^=/ver/]").forEach { element ->
            val href = element.attr("href")
            val numStr = href.substringAfterLast("/").trim()
            val epNum = numStr.toFloatOrNull() ?: 0f

            val episode = SEpisode.create().apply {
                setUrlWithoutDomain(externalOrInternalImg(href.removePrefix("/")))
                episode_number = epNum
                name = "Episodio $numStr"
            }
            episodeList.add(episode)
        }

        return episodeList
    }

    private fun fetchUrls(text: String?): List<String> {
        if (text.isNullOrEmpty()) return listOf()
        val linkRegex = Regex("""(https?://(www\.)?[-a-zA-Z0-9@:%._+~#=]{1,256}\.[a-zA-Z0-9()]{1,6}\b([-a-zA-Z0-9()@:%_+.~#?&/=]*))""")
        return linkRegex.findAll(text).map { it.value.trim().removeSurrounding(""") }.toList()
    }

    private fun extractPlayersJson(html: String): String? {
        val scripts = Regex("""self\.__next_f\.push\(\[1,"(.*?)"\]\)""", RegexOption.DOT_MATCHES_ALL).findAll(html)
        for (match in scripts) {
            val raw = match.groupValues[1]
            if (raw.contains("\\"players\\":")) {
                val unescaped = raw
                    .replace("\\"", """)
                    .replace("\\\\", "\\")
                val playersIdx = unescaped.indexOf(""players":[")
                if (playersIdx != -1) {
                    val startObj = unescaped.lastIndexOf("{", playersIdx)
                    if (startObj != -1) {
                        var depth = 0
                        for (i in startObj until unescaped.length) {
                            when (unescaped[i]) {
                                '{' -> depth++
                                '}' -> {
                                    depth--
                                    if (depth == 0) {
                                        return unescaped.substring(startObj, i + 1)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        return null
    }

    override fun videoListParse(response: Response): List<Video> {
        val html = response.body.string()
        val videoList = mutableListOf<Video>()
        val playersContainerJson = extractPlayersJson(html) ?: return emptyList()

        val rootObj = runCatching { json.decodeFromString<JsonObject>(playersContainerJson) }.getOrNull() ?: return emptyList()
        val playersArray = rootObj["players"]?.jsonArray ?: return emptyList()

        playersArray.parallelCatchingFlatMapBlocking { playerEl ->
            val item = playerEl.jsonObject
            val langCode = item["language"]?.jsonPrimitive?.content.orEmpty()
            val language = when (langCode.uppercase()) {
                "LAT" -> "[LAT]"
                "ESP" -> "[ESP]"
                else -> "[SUB]"
            }
            val serverName = item["server_name"]?.jsonPrimitive?.content.orEmpty()
            val bridgeUrl = item["bridge_url"]?.jsonPrimitive?.content.orEmpty()
            if (bridgeUrl.isBlank()) return@parallelCatchingFlatMapBlocking emptyList()

            val bridgeHeaders = headers.newBuilder()
                .add("Referer", response.request.url.toString())
                .build()

            val bridgeResponse = client.newCall(GET(bridgeUrl, bridgeHeaders)).execute()
            val finalUrl = bridgeResponse.request.url.toString()
            val bodyText = bridgeResponse.body.string()

            val candidateUrls = mutableListOf<String>()
            if (finalUrl != bridgeUrl && !finalUrl.contains("/v/")) {
                candidateUrls.add(finalUrl)
            }
            candidateUrls.addAll(
                fetchUrls(bodyText).filterNot {
                    it.contains("animelatinohd") ||
                        it.contains("googletagmanager") ||
                        it.contains("cloudflare") ||
                        it.contains("tmdb.org") ||
                        it.contains("w3.org") ||
                        it.endsWith(".js") ||
                        it.endsWith(".css") ||
                        it.endsWith(".png") ||
                        it.endsWith(".jpg")
                },
            )

            candidateUrls.distinct().flatMap { url ->
                val embedUrl = url.lowercase()
                val labelPrefix = "$language $serverName".trim()
                when {
                    embedUrl.contains("filemoon") -> {
                        val vidHeaders = headers.newBuilder()
                            .add("Origin", "https://${url.toHttpUrl().host}")
                            .add("Referer", "https://${url.toHttpUrl().host}/")
                            .build()
                        FilemoonExtractor(client).videosFromUrl(url, prefix = "$labelPrefix Filemoon:", headers = vidHeaders)
                    }

                    embedUrl.contains("filelions") || embedUrl.contains("lion") || embedUrl.contains("streamwish") || embedUrl.contains("wish") -> {
                        StreamWishExtractor(client, headers).videosFromUrl(url, videoNameGen = { "$labelPrefix:$it" })
                    }

                    embedUrl.contains("streamtape") -> {
                        StreamTapeExtractor(client).videoFromUrl(url, "$labelPrefix Streamtape")?.let(::listOf).orEmpty()
                    }

                    embedUrl.contains("dood") -> {
                        DoodExtractor(client).videoFromUrl(url, labelPrefix)?.let(::listOf).orEmpty()
                    }

                    embedUrl.contains("okru") || embedUrl.contains("ok.ru") -> {
                        OkruExtractor(client).videosFromUrl(url, labelPrefix)
                    }

                    embedUrl.contains("solidfiles") -> {
                        SolidFilesExtractor(client).videosFromUrl(url, labelPrefix)
                    }

                    embedUrl.contains("od.lk") -> {
                        Video(videoUrl = url, videoTitle = "$labelPrefix Od.lk").let(::listOf)
                    }

                    embedUrl.contains("cldup.com") -> {
                        Video(videoUrl = url, videoTitle = "$labelPrefix CldUp").let(::listOf)
                    }

                    embedUrl.contains(".m3u8") || embedUrl.contains(".mp4") -> {
                        val directHeaders = headers.newBuilder()
                            .add("Referer", bridgeUrl)
                            .build()
                        Video(videoUrl = url, videoTitle = "$labelPrefix Direct", headers = directHeaders).let(::listOf)
                    }

                    else -> emptyList()
                }
            }
        }.let(videoList::addAll)

        return videoList
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)!!
        val server = preferences.getString(PREF_SERVER_KEY, PREF_SERVER_DEFAULT)!!
        val lang = preferences.getString(PREF_LANGUAGE_KEY, PREF_LANGUAGE_DEFAULT)!!
        return this.sortedWith(
            compareBy(
                { it.videoTitle.contains(lang) },
                { it.videoTitle.contains(server, true) },
                { it.videoTitle.contains(quality) },
                { Regex("""(\d+)p""").find(it.videoTitle)?.groupValues?.get(1)?.toIntOrNull() ?: 0 },
            ),
        ).reversed()
    }

    private class GenreFilter :
        UriPartFilter(
            "Géneros",
            arrayOf(
                Pair("<Selecionar>", ""),
                Pair("Acción", "accion"),
                Pair("Artes Marciales", "artes-marciales"),
                Pair("Aventura", "aventura"),
                Pair("Ciencia Ficción", "ciencia-ficcion"),
                Pair("Comedia", "comedia"),
                Pair("Deportes", "deportes"),
                Pair("Detectives", "detectives"),
                Pair("Drama", "drama"),
                Pair("Ecchi", "ecchi"),
                Pair("Escolar", "escolar"),
                Pair("Espacio", "espacio"),
                Pair("Fantasía", "fantasia"),
                Pair("Gore", "gore"),
                Pair("Harem", "harem"),
                Pair("Histórico", "historico"),
                Pair("Horror", "horror"),
                Pair("Isekai", "isekai"),
                Pair("Josei", "josei"),
                Pair("Juegos", "juegos"),
                Pair("Mahou Shoujo", "mahou-shoujo"),
                Pair("Mecha", "mecha"),
                Pair("Militar", "militar"),
                Pair("Misterio", "misterio"),
                Pair("Mitológico", "mitologico"),
                Pair("Musica", "musica"),
                Pair("Parodia", "parodia"),
                Pair("Psicológico", "psicologico"),
                Pair("Recuentos De La Vida", "recuentos-de-la-vida"),
                Pair("Romance", "romance"),
                Pair("Samurais", "samurais"),
                Pair("Seinen", "seinen"),
                Pair("Shoujo", "shoujo"),
                Pair("Shoujo Ai", "shoujo-ai"),
                Pair("Shounen", "shounen"),
                Pair("Shounen Ai", "shounen-ai"),
                Pair("Sobrenatural", "sobrenatural"),
                Pair("Soft Hentai", "soft-hentai"),
                Pair("Super Poderes", "super-poderes"),
                Pair("Suspenso", "suspenso"),
                Pair("Terror", "terror"),
                Pair("Vampiros", "vampiros"),
                Pair("Yaoi", "yaoi"),
                Pair("Yuri", "yuri"),
            ),
        )

    private class StateFilter :
        UriPartFilter(
            "Estado",
            arrayOf(
                Pair("Todos", ""),
                Pair("Finalizado", "0"),
                Pair("En emisión", "1"),
                Pair("Pausado", "2"),
                Pair("Próximamente", "3"),
            ),
        )

    private class TypeFilter :
        UriPartFilter(
            "Tipo",
            arrayOf(
                Pair("Todos", ""),
                Pair("Animes", "TV"),
                Pair("Películas", "Movie"),
                Pair("Especiales", "Special"),
                Pair("OVAS", "OVA"),
                Pair("ONAS", "ONA"),
            ),
        )

    private open class UriPartFilter(displayName: String, val vals: Array<Pair<String, String>>) : AnimeFilter.Select<String>(displayName, vals.map { it.first }.toTypedArray()) {
        fun toUriPart() = vals[state].second
    }

    private fun externalOrInternalImg(url: String) = if (url.contains("https")) url else "$baseUrl/$url"

    private fun parseStatus(statusString: String): Int = when {
        statusString.contains("1") || statusString.equals("En Emisión", true) -> SAnime.ONGOING
        statusString.contains("0") || statusString.equals("Finalizado", true) -> SAnime.COMPLETED
        else -> SAnime.UNKNOWN
    }

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        ListPreference(screen.context).apply {
            key = PREF_LANGUAGE_KEY
            title = "Preferred language"
            entries = LANGUAGE_LIST
            entryValues = LANGUAGE_LIST
            setDefaultValue(PREF_LANGUAGE_DEFAULT)
            summary = "%s"

            setOnPreferenceChangeListener { _, newValue ->
                val selected = newValue as String
                val index = findIndexOfValue(selected)
                val entry = entryValues[index] as String
                preferences.edit().putString(key, entry).commit()
            }
        }.also(screen::addPreference)

        ListPreference(screen.context).apply {
            key = PREF_QUALITY_KEY
            title = "Preferred quality"
            entries = QUALITY_LIST
            entryValues = QUALITY_LIST
            setDefaultValue(PREF_QUALITY_DEFAULT)
            summary = "%s"

            setOnPreferenceChangeListener { _, newValue ->
                val selected = newValue as String
                val index = findIndexOfValue(selected)
                val entry = entryValues[index] as String
                preferences.edit().putString(key, entry).commit()
            }
        }.also(screen::addPreference)

        ListPreference(screen.context).apply {
            key = PREF_SERVER_KEY
            title = "Preferred server"
            entries = SERVER_LIST
            entryValues = SERVER_LIST
            setDefaultValue(PREF_SERVER_DEFAULT)
            summary = "%s"

            setOnPreferenceChangeListener { _, newValue ->
                val selected = newValue as String
                val index = findIndexOfValue(selected)
                val entry = entryValues[index] as String
                preferences.edit().putString(key, entry).commit()
            }
        }.also(screen::addPreference)
    }
}
