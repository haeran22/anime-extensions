package eu.kanade.tachiyomi.animeextension.es.animelatinohd

import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
import aniyomi.lib.doodextractor.DoodExtractor
import aniyomi.lib.filemoonextractor.FilemoonExtractor
import aniyomi.lib.okruextractor.OkruExtractor
import aniyomi.lib.playlistutils.PlaylistUtils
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
            "StreamWish", "Okru", "Doodstream", "StreamTape",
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

        anime.title = document.selectFirst("main h1")?.text()?.trim() ?: ""
        anime.genre = document.select("main a[href^=/genero/]").joinToString { it.text().trim() }
        anime.description = document.selectFirst("main div.max-w-4xl p")?.text()?.trim()
            ?: document.selectFirst("meta[name=description]")?.attr("content")?.trim()
            ?: ""

        val pageText = document.selectFirst("main")?.text().orEmpty()
        anime.status = when {
            pageText.contains("En emisión", ignoreCase = true) -> SAnime.ONGOING
            pageText.contains("Finalizado", ignoreCase = true) -> SAnime.COMPLETED
            else -> SAnime.UNKNOWN
        }

        anime.thumbnail_url = document.selectFirst("main img[src*=tmdb.org]")?.attr("abs:src")
            ?: document.selectFirst("meta[property=og:image]")?.attr("content")

        return anime
    }

    override fun episodeListParse(response: Response): List<SEpisode> {
        val document = response.asJsoup()
        val episodeList = mutableListOf<SEpisode>()
        val links = document.select("section#episodes a[href^=/ver/], main a[href^=/ver/]")
        val seenUrls = mutableSetOf<String>()

        links.forEach { element ->
            val href = element.attr("href").trim()
            if (href.isNotEmpty() && seenUrls.add(href)) {
                val epNumberStr = href.substringAfterLast("/").trim()
                val epNumber = epNumberStr.toFloatOrNull() ?: 0f
                val episode = SEpisode.create()
                episode.setUrlWithoutDomain(href)
                episode.episode_number = epNumber
                episode.name = if (epNumberStr.isNotEmpty()) "Episodio $epNumberStr" else element.text().trim()
                episodeList.add(episode)
            }
        }

        return episodeList.sortedByDescending { it.episode_number }
    }

    private fun extractPlayersJson(html: String): JsonArray? {
        val q = '"'
        val marker = "${q}players$q:["
        documentScripts(html).forEach { content ->
            val idx = content.indexOf(marker)
            if (idx != -1) {
                val startBracket = content.indexOf('[', idx)
                if (startBracket != -1) {
                    val arrayText = extractBalancedArray(content, startBracket)
                    if (arrayText != null) {
                        runCatching {
                            return json.decodeFromString<JsonArray>(arrayText)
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

    private fun extractBalancedArray(text: String, startIndex: Int): String? {
        var depth = 0
        var inString = false
        var escape = false
        for (i in startIndex until text.length) {
            val c = text[i]
            if (escape) {
                escape = false
                continue
            }
            if (c == '\\') {
                escape = true
                continue
            }
            if (c == '"') {
                inString = !inString
                continue
            }
            if (!inString) {
                if (c == '[') depth++
                if (c == ']') {
                    depth--
                    if (depth == 0) {
                        return text.substring(startIndex, i + 1)
                    }
                }
            }
        }
        return null
    }

    private fun resolveBridgeEmbedUrl(bridgeUrl: String, episodeUrl: String): String {
        val bridgeHeaders = headers.newBuilder()
            .set("Referer", episodeUrl)
            .build()
        val response = client.newCall(GET(bridgeUrl, bridgeHeaders)).execute()
        val finalUrl = response.request.url.toString()
        val bodyHtml = response.body.string()

        if (!finalUrl.contains("/v/")) {
            return finalUrl
        }

        val doc = org.jsoup.Jsoup.parse(bodyHtml, finalUrl)
        val iframeSrc = doc.selectFirst("iframe[src]")?.attr("abs:src").orEmpty()
        if (iframeSrc.startsWith("http") && !iframeSrc.contains("/v/")) {
            return iframeSrc
        }

        val urlMatch = Regex("""https?://[^"'\s<>]+""").findAll(bodyHtml)
            .map { it.value }
            .firstOrNull { candidate ->
                candidate.startsWith("http") &&
                    !candidate.contains("animelatinohd") &&
                    !candidate.contains("googletagmanager") &&
                    !candidate.contains("cloudflare") &&
                    !candidate.contains("tmdb.org") &&
                    !candidate.contains("w3.org")
            }

        return urlMatch ?: finalUrl
    }

    override fun videoListParse(response: Response): List<Video> {
        val episodeUrl = response.request.url.toString()
        val html = response.body.string()
        val videoList = mutableListOf<Video>()

        val players = extractPlayersJson(html) ?: return emptyList()

        players.parallelCatchingFlatMapBlocking { playerElement ->
            val item = playerElement.jsonObject
            val langRaw = item["language"]?.jsonPrimitive?.content ?: "SUB"
            val language = "[$langRaw]"
            val serverName = item["server_name"]?.jsonPrimitive?.content ?: "Server"
            val bridgeUrl = item["bridge_url"]?.jsonPrimitive?.content ?: return@parallelCatchingFlatMapBlocking emptyList()

            val targetUrl = resolveBridgeEmbedUrl(bridgeUrl, episodeUrl)
            val embedUrl = targetUrl.lowercase()

            when {
                embedUrl.contains("lplaygo") ||
                    embedUrl.contains("lulustream") ||
                    embedUrl.contains("luluvdo") ||
                    embedUrl.contains("streamwish") ||
                    embedUrl.contains("filelions") ||
                    embedUrl.contains("lion") -> {
                    val extracted = runCatching {
                        StreamWishExtractor(client, headers).videosFromUrl(
                            targetUrl,
                            videoNameGen = { "$language $serverName:$it" },
                        )
                    }.getOrDefault(emptyList())

                    if (extracted.isNotEmpty()) {
                        extracted
                    } else {
                        extractDirectM3u8Fallback(targetUrl, bridgeUrl, "$language $serverName")
                    }
                }

                embedUrl.contains("filemoon") -> {
                    val vidHeaders = headers.newBuilder()
                        .add("Origin", "https://${targetUrl.toHttpUrl().host}")
                        .add("Referer", "https://${targetUrl.toHttpUrl().host}/")
                        .build()
                    FilemoonExtractor(client).videosFromUrl(targetUrl, prefix = "$language $serverName:", headers = vidHeaders)
                }

                embedUrl.contains("streamtape") -> {
                    StreamTapeExtractor(client).videoFromUrl(targetUrl, "$language $serverName")?.let(::listOf).orEmpty()
                }

                embedUrl.contains("dood") -> {
                    DoodExtractor(client).videoFromUrl(targetUrl, "$language $serverName")?.let(::listOf).orEmpty()
                }

                embedUrl.contains("okru") || embedUrl.contains("ok.ru") -> {
                    OkruExtractor(client).videosFromUrl(targetUrl, "$language $serverName")
                }

                embedUrl.contains("solidfiles") -> {
                    SolidFilesExtractor(client).videosFromUrl(targetUrl, "$language $serverName")
                }

                embedUrl.contains("od.lk") -> {
                    listOf(Video(videoUrl = targetUrl, videoTitle = "$language $serverName Od.lk"))
                }

                embedUrl.contains("cldup.com") -> {
                    listOf(Video(videoUrl = targetUrl, videoTitle = "$language $serverName CldUp"))
                }

                embedUrl.contains(".m3u8") -> {
                    val vidHeaders = headers.newBuilder()
                        .set("Referer", bridgeUrl)
                        .build()
                    PlaylistUtils(client, vidHeaders).extractFromHls(
                        targetUrl,
                        videoNameGen = { "$language $serverName - $it" },
                    )
                }

                embedUrl.contains(".mp4") -> {
                    val vidHeaders = headers.newBuilder()
                        .set("Referer", bridgeUrl)
                        .build()
                    listOf(Video(videoUrl = targetUrl, videoTitle = "$language $serverName MP4", headers = vidHeaders))
                }

                else -> {
                    extractDirectM3u8Fallback(targetUrl, bridgeUrl, "$language $serverName")
                }
            }
        }.let(videoList::addAll)

        return videoList
    }

    private fun extractDirectM3u8Fallback(embedUrl: String, referer: String, prefix: String): List<Video> {
        val embedHeaders = headers.newBuilder()
            .set("Referer", referer)
            .build()
        val html = client.newCall(GET(embedUrl, embedHeaders)).execute().body.string()
        val m3u8Url = Regex("""https?://[^"'\s<>]+\.m3u8[^"'\s<>]*""").find(html)?.value ?: return emptyList()
        val hlsHeaders = headers.newBuilder()
            .set("Referer", embedUrl)
            .set("Origin", "https://${embedUrl.toHttpUrl().host}")
            .build()
        return PlaylistUtils(client, hlsHeaders).extractFromHls(
            m3u8Url,
            videoNameGen = { "$prefix - $it" },
        )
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

        val cards = document.select("main a[href^=/anime/]")
        cards.forEach { card ->
            val title = card.selectFirst("h3")?.text()?.trim()
            val href = card.attr("href").trim()
            if (!title.isNullOrEmpty() && href.isNotEmpty()) {
                val anime = SAnime.create()
                anime.setUrlWithoutDomain(href)
                anime.title = title
                anime.thumbnail_url = card.selectFirst("img")?.attr("abs:src")
                animeList.add(anime)
            }
        }

        val hasNextPage = document.selectFirst("nav[aria-label=Paginación] a[rel=next]") != null
        return AnimesPage(animeList, hasNextPage)
    }

    private class GenreFilter :
        UriPartFilter(
            "Géneros",
            arrayOf(
                Pair("<Seleccionar>", ""),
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
                Pair("Vampiros", "vampiros"),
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
                Pair("TV", "TV"),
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
