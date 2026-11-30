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
import kotlinx.serialization.json.JsonArray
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
            "Gamma", "Delta", "Epsilon", "FileLions", "Filemoon",
            "StreamWish", "LuluStream", "Doodstream", "Okru", "StreamTape",
        )

        private const val PREF_LANGUAGE_KEY = "preferred_language"
        private const val PREF_LANGUAGE_DEFAULT = "[LAT]"
        private val LANGUAGE_LIST = arrayOf("[LAT]", "[SUB]", "[ESP]")
    }

    override fun popularAnimeRequest(page: Int): Request = GET("$baseUrl/directorio?page=$page")

    override fun popularAnimeParse(response: Response): AnimesPage = searchAnimeParse(response)

    override fun latestUpdatesRequest(page: Int): Request = GET("$baseUrl/directorio?page=$page&status=1")

    override fun latestUpdatesParse(response: Response): AnimesPage = searchAnimeParse(response)

    override fun animeDetailsParse(response: Response): SAnime {
        val document = response.asJsoup()
        val anime = SAnime.create()

        anime.title = document.selectFirst("main h1")?.text().orEmpty()
        anime.thumbnail_url = document.selectFirst("main img[src*=tmdb.org/t/p/]")?.absUrl("src")
            ?.replace("/w300/", "/w600_and_h900_bestv2/")
            ?.replace("/w500/", "/w600_and_h900_bestv2/")
        anime.genre = document.select("main a[href^=/genero/]").joinToString { it.text().trim() }

        val fullText = document.select("main").text()
        anime.status = when {
            fullText.contains("En emisión", ignoreCase = true) -> SAnime.ONGOING
            fullText.contains("Finalizado", ignoreCase = true) -> SAnime.COMPLETED
            else -> SAnime.UNKNOWN
        }

        val synopsis = document.select("main div.max-w-4xl p")
            .map { it.text().trim() }
            .firstOrNull { it.length > 40 }
            ?: document.select("main p").map { it.text().trim() }.maxByOrNull { it.length }.orEmpty()
        anime.description = synopsis

        return anime
    }

    override fun episodeListParse(response: Response): List<SEpisode> {
        val document = response.asJsoup()
        val episodes = document.select("section#episodes a[href^=/ver/], a[href^=/ver/]").mapNotNull { element ->
            val href = element.attr("href")
            if (!href.startsWith("/ver/")) return@mapNotNull null

            val epNumStr = href.substringAfterLast("/").trim()
            val epNum = epNumStr.toFloatOrNull() ?: return@mapNotNull null

            SEpisode.create().apply {
                setUrlWithoutDomain(href)
                episode_number = epNum
                name = if (epNum % 1f == 0f) "Episodio ${epNum.toInt()}" else "Episodio $epNum"
            }
        }.distinctBy { it.url }

        return episodes.sortedByDescending { it.episode_number }
    }

    private fun extractPlayersJson(html: String): JsonArray? {
        val q = '"'
        val marker = "${q}players$q:["
        documentScripts(html).forEach { content ->
            val idx = content.indexOf(marker)
            if (idx != -1) {
                val arrayStart = idx + marker.length - 1
                var depth = 0
                var inString = false
                var escaped = false
                for (i in arrayStart until content.length) {
                    val c = content[i]
                    if (escaped) {
                        escaped = false
                        continue
                    }
                    if (c == '\\') {
                        escaped = true
                        continue
                    }
                    if (c == q) {
                        inString = !inString
                        continue
                    }
                    if (!inString) {
                        if (c == '[') depth++
                        if (c == ']') {
                            depth--
                            if (depth == 0) {
                                val rawArray = content.substring(arrayStart, i + 1)
                                return runCatching { json.decodeFromString<JsonArray>(rawArray) }.getOrNull()
                            }
                        }
                    }
                }
            }
        }
        return null
    }

    private fun documentScripts(html: String): List<String> {
        val q = '"'
        val results = mutableListOf<String>()
        val prefix = "self.__next_f.push([1,$q"
        var pos = 0
        while (true) {
            val start = html.indexOf(prefix, pos)
            if (start == -1) break
            val contentStart = start + prefix.length
            val end = html.indexOf("$q])", contentStart)
            if (end == -1) break
            val unescaped = html.substring(contentStart, end)
                .replace(String(charArrayOf(92.toChar(), q)), q.toString())
                .replace(String(charArrayOf(92.toChar(), 92.toChar())), 92.toChar().toString())
            results.add(unescaped)
            pos = end + 3
        }
        return results
    }

    private fun resolveBridgeEmbedUrl(bridgeUrl: String, refererUrl: String): String? {
        return runCatching {
            val bridgeHeaders = headers.newBuilder()
                .add("Referer", refererUrl)
                .build()
            val response = client.newCall(GET(bridgeUrl, bridgeHeaders)).execute()
            val finalUrl = response.request.url.toString()
            val body = response.body.string()

            if (!finalUrl.contains("/v/")) {
                return@runCatching finalUrl
            }

            val doc = org.jsoup.Jsoup.parse(body, finalUrl)
            val iframeSrc = doc.selectFirst("iframe[src]")?.absUrl("src").orEmpty()
            if (iframeSrc.startsWith("http") && !iframeSrc.contains("/v/")) {
                return@runCatching iframeSrc
            }

            val regex = Regex("https?://[^\s"'<>]+")
            regex.findAll(body)
                .map { it.value }
                .firstOrNull { candidate ->
                    !candidate.contains("animelatinohd") &&
                        !candidate.contains("googletagmanager") &&
                        !candidate.contains("cloudflare") &&
                        !candidate.contains("w3.org") &&
                        !candidate.contains("schema.org") &&
                        !candidate.endsWith(".js") &&
                        !candidate.endsWith(".css") &&
                        !candidate.endsWith(".png") &&
                        !candidate.endsWith(".jpg")
                }
        }.getOrNull()
    }

    override fun videoListParse(response: Response): List<Video> {
        val episodeUrl = response.request.url.toString()
        val html = response.body.string()
        val players = extractPlayersJson(html) ?: return emptyList()

        return players.parallelCatchingFlatMapBlocking { element ->
            val item = element.jsonObject
            val langCode = item["language"]?.jsonPrimitive?.content ?: "SUB"
            val language = "[$langCode]"
            val serverName = item["server_name"]?.jsonPrimitive?.content ?: "Server"
            val bridgeUrl = item["bridge_url"]?.jsonPrimitive?.content ?: return@parallelCatchingFlatMapBlocking emptyList()

            val embedUrl = resolveBridgeEmbedUrl(bridgeUrl, episodeUrl) ?: return@parallelCatchingFlatMapBlocking emptyList()
            val lowerUrl = embedUrl.lowercase()

            when {
                lowerUrl.contains("filemoon") -> {
                    val vidHeaders = headers.newBuilder()
                        .add("Origin", "https://${embedUrl.toHttpUrl().host}")
                        .add("Referer", "https://${embedUrl.toHttpUrl().host}/")
                        .build()
                    FilemoonExtractor(client).videosFromUrl(embedUrl, prefix = "$language $serverName:", headers = vidHeaders)
                }

                lowerUrl.contains("filelions") || lowerUrl.contains("lion") ||
                    lowerUrl.contains("streamwish") || lowerUrl.contains("lplaygo") ||
                    lowerUrl.contains("lulustream") || lowerUrl.contains("luluvdo") -> {
                    StreamWishExtractor(client, headers).videosFromUrl(embedUrl, prefix = "$language $serverName:")
                }

                lowerUrl.contains("streamtape") -> {
                    StreamTapeExtractor(client).videoFromUrl(embedUrl, "$language $serverName")?.let(::listOf).orEmpty()
                }

                lowerUrl.contains("dood") -> {
                    DoodExtractor(client).videoFromUrl(embedUrl, "$language $serverName")?.let(::listOf).orEmpty()
                }

                lowerUrl.contains("okru") || lowerUrl.contains("ok.ru") -> {
                    OkruExtractor(client).videosFromUrl(embedUrl, "$language $serverName")
                }

                lowerUrl.contains("solidfiles") -> {
                    SolidFilesExtractor(client).videosFromUrl(embedUrl, "$language $serverName")
                }

                lowerUrl.contains("od.lk") -> {
                    listOf(Video(videoUrl = embedUrl, videoTitle = "$language $serverName (Od.lk)"))
                }

                lowerUrl.contains("cldup.com") -> {
                    listOf(Video(videoUrl = embedUrl, videoTitle = "$language $serverName (CldUp)"))
                }

                lowerUrl.contains(".m3u8") || lowerUrl.contains(".mp4") -> {
                    listOf(Video(videoUrl = embedUrl, videoTitle = "$language $serverName"))
                }

                else -> emptyList()
            }
        }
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
        val animeList = document.select("main a[href^=/anime/]").mapNotNull { element ->
            val href = element.attr("href")
            val title = element.selectFirst("h3")?.text()?.trim().orEmpty()
            val poster = element.selectFirst("img[src]")?.absUrl("src").orEmpty()

            if (href.isBlank() || title.isBlank()) {
                null
            } else {
                SAnime.create().apply {
                    setUrlWithoutDomain(href)
                    this.title = title
                    thumbnail_url = poster
                }
            }
        }.distinctBy { it.url }

        val hasNextPage = document.select("nav[aria-label=Paginación] a[rel=next]").any()
        return AnimesPage(animeList, hasNextPage)
    }

    private class GenreFilter :
        UriPartFilter(
            "Géneros",
            arrayOf(
                Pair("<Selecionar>", ""),
                Pair("Acción", "accion"),
                Pair("Aliens", "aliens"),
                Pair("Artes Marciales", "artes-marciales"),
                Pair("Aventura", "aventura"),
                Pair("Ciencia Ficción", "ciencia-ficcion"),
                Pair("Comedia", "comedia"),
                Pair("Cyberpunk", "cyberpunk"),
                Pair("Demonios", "demonios"),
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
                Pair("Kodomo", "kodomo"),
                Pair("Magia", "magia"),
                Pair("Mahou Shoujo", "mahou-shoujo"),
                Pair("Mecha", "mecha"),
                Pair("Militar", "militar"),
                Pair("Misterio", "misterio"),
                Pair("Mitológico", "mitologico"),
                Pair("Musica", "musica"),
                Pair("Parodia", "parodia"),
                Pair("Policial", "policial"),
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
