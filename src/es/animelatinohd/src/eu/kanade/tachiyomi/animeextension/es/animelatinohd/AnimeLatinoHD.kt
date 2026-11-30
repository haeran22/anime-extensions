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
import kotlinx.serialization.json.JsonObject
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
            "Gamma",
            "Delta",
            "Epsilon",
            "FileLions",
            "Filemoon",
            "StreamWish",
            "LuluStream",
            "StreamTape",
            "Doodstream",
            "Okru",
            "SolidFiles",
            "Od.lk",
            "CldUp",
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
        anime.genre = document.select("main a[href^=/genero/]").joinToString { it.text() }
        anime.description = document.selectFirst("main div.max-w-4xl p")?.text()
            ?: document.selectFirst("meta[name=description]")?.attr("content").orEmpty()
        val statusText = document.select("main span").joinToString(" ") { it.text() }.lowercase()
        anime.status = when {
            statusText.contains("emisi") -> SAnime.ONGOING
            statusText.contains("finalizado") -> SAnime.COMPLETED
            else -> SAnime.UNKNOWN
        }
        anime.thumbnail_url = document.selectFirst("main img[src*=tmdb.org]")?.attr("abs:src")
            ?: document.selectFirst("meta[property=og:image]")?.attr("content")
        return anime
    }

    override fun episodeListParse(response: Response): List<SEpisode> {
        val document = response.asJsoup()
        val episodeList = mutableListOf<SEpisode>()
        document.select("section#episodes a[href^=/ver/]").forEach { element ->
            val href = element.attr("href")
            val numStr = href.substringAfterLast("/")
            val epNum = numStr.toFloatOrNull() ?: 0f
            val episode = SEpisode.create()
            episode.setUrlWithoutDomain(href)
            episode.episode_number = epNum
            episode.name = "Episodio $numStr"
            episodeList.add(episode)
        }
        return episodeList
    }

    private fun extractPlayersJson(html: String): JsonArray? {
        val q = '"'
        val marker = "${q}players$q:["
        documentScripts(html).forEach { content ->
            val idx = content.indexOf(marker)
            if (idx != -1) {
                val startBracket = idx + marker.length - 1
                var depth = 0
                var inString = false
                var escaped = false
                for (i in startBracket until content.length) {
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
                                val rawArray = content.substring(startBracket, i + 1)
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
                .replace("\\$q", "$q")
                .replace("\\\\", "\\")
            results.add(unescaped)
            pos = end + 3
        }
        return results
    }

    private fun resolveBridgeUrl(bridgeUrl: String, episodeUrl: String): List<String> {
        val foundUrls = mutableListOf<String>()
        runCatching {
            val bridgeHeaders = headers.newBuilder()
                .set("Referer", episodeUrl)
                .build()
            val response = client.newCall(GET(bridgeUrl, bridgeHeaders)).execute()
            val finalUrl = response.request.url.toString()
            if (finalUrl != bridgeUrl && !finalUrl.contains("animelatinohd")) {
                foundUrls.add(finalUrl)
            }
            val html = response.body.string()
            val doc = org.jsoup.Jsoup.parse(html, finalUrl)
            doc.select("iframe[src], source[src], video[src]").forEach { el ->
                val src = el.attr("abs:src")
                if (src.startsWith("http") && !src.contains("animelatinohd")) {
                    foundUrls.add(src)
                }
            }
            if (foundUrls.isEmpty()) {
                val urlRegex = """https?://[^\s"'<>]+""".toRegex()
                urlRegex.findAll(html).forEach { match ->
                    val candidate = match.value.trimEnd(',', ';', ''', '"', ')')
                    if (
                        !candidate.contains("animelatinohd") &&
                        !candidate.contains("google") &&
                        !candidate.contains("cloudflare") &&
                        !candidate.contains(".js") &&
                        !candidate.contains(".css") &&
                        !candidate.contains(".png") &&
                        !candidate.contains(".jpg") &&
                        !candidate.contains(".svg")
                    ) {
                        foundUrls.add(candidate)
                    }
                }
            }
        }
        return foundUrls.distinct()
    }

    override fun videoListParse(response: Response): List<Video> {
        val episodeUrl = response.request.url.toString()
        val html = response.body.string()
        val videoList = mutableListOf<Video>()
        val players = extractPlayersJson(html) ?: return emptyList()

        val items = players.map { it.jsonObject }
        items.parallelCatchingFlatMapBlocking { item ->
            val rawLang = item["language"]?.jsonPrimitive?.content.orEmpty().uppercase()
            val language = when (rawLang) {
                "LAT" -> "[LAT]"
                "ESP" -> "[ESP]"
                else -> "[SUB]"
            }
            val serverName = item["server_name"]?.jsonPrimitive?.content.orEmpty()
            val bridgeUrl = item["bridge_url"]?.jsonPrimitive?.content.orEmpty()
            if (bridgeUrl.isBlank()) return@parallelCatchingFlatMapBlocking emptyList()

            val targetUrls = resolveBridgeUrl(bridgeUrl, episodeUrl)
            val extracted = mutableListOf<Video>()

            targetUrls.forEach { url ->
                val embedUrl = url.lowercase()
                when {
                    embedUrl.contains("filemoon") -> {
                        val vidHeaders = headers.newBuilder()
                            .add("Origin", "https://${url.toHttpUrl().host}")
                            .add("Referer", "https://${url.toHttpUrl().host}/")
                            .build()
                        extracted.addAll(
                            FilemoonExtractor(client).videosFromUrl(
                                url,
                                prefix = "$language $serverName Filemoon:",
                                headers = vidHeaders,
                            ),
                        )
                    }

                    embedUrl.contains("filelions") ||
                        embedUrl.contains("lion") ||
                        embedUrl.contains("wish") ||
                        embedUrl.contains("lplaygo") ||
                        embedUrl.contains("lulustream") ||
                        embedUrl.contains("luluvdo") -> {
                        extracted.addAll(
                            StreamWishExtractor(client, headers).videosFromUrl(
                                url,
                                prefix = "$language $serverName:",
                            ),
                        )
                    }

                    embedUrl.contains("streamtape") -> {
                        StreamTapeExtractor(client).videoFromUrl(url, "$language $serverName Streamtape")
                            ?.let(extracted::add)
                    }

                    embedUrl.contains("dood") -> {
                        DoodExtractor(client).videoFromUrl(url, "$language $serverName")
                            ?.let(extracted::add)
                    }

                    embedUrl.contains("okru") || embedUrl.contains("ok.ru") -> {
                        extracted.addAll(OkruExtractor(client).videosFromUrl(url, "$language $serverName"))
                    }

                    embedUrl.contains("solidfiles") -> {
                        extracted.addAll(SolidFilesExtractor(client).videosFromUrl(url, "$language $serverName"))
                    }

                    embedUrl.contains("od.lk") -> {
                        extracted.add(Video(videoUrl = url, videoTitle = "$language $serverName Od.lk"))
                    }

                    embedUrl.contains("cldup.com") -> {
                        extracted.add(Video(videoUrl = url, videoTitle = "$language $serverName CldUp"))
                    }

                    embedUrl.contains(".m3u8") || embedUrl.contains(".mp4") -> {
                        val vidHeaders = headers.newBuilder()
                            .set("Referer", bridgeUrl)
                            .build()
                        extracted.add(
                            Video(
                                videoUrl = url,
                                videoTitle = "$language $serverName",
                                headers = vidHeaders,
                            ),
                        )
                    }
                }
            }
            extracted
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
            val title = element.selectFirst("h3")?.text().orEmpty()
            if (title.isNotBlank()) {
                val anime = SAnime.create()
                anime.setUrlWithoutDomain(element.attr("href"))
                anime.title = title
                anime.thumbnail_url = element.selectFirst("img[src]")?.attr("abs:src")
                animeList.add(anime)
            }
        }
        return AnimesPage(animeList, hasNextPage)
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
