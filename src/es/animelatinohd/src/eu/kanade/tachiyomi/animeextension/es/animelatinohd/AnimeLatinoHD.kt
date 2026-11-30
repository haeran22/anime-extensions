package eu.kanade.tachiyomi.animeextension.es.animelatinohd

import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
import aniyomi.lib.doodextractor.DoodExtractor
import aniyomi.lib.filemoonextractor.FilemoonExtractor
import aniyomi.lib.okruextractor.OkruExtractor
import aniyomi.lib.playlistutils.PlaylistUtils
import aniyomi.lib.streamtapeextractor.StreamTapeExtractor
import aniyomi.lib.streamwishextractor.StreamWishExtractor
import aniyomi.lib.unpacker.Unpacker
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
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.booleanOrNull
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

    private val playlistUtils by lazy { PlaylistUtils(client, headers) }

    companion object {
        const val PREF_QUALITY_KEY = "preferred_quality"
        const val PREF_QUALITY_DEFAULT = "1080"
        private val QUALITY_LIST = arrayOf("1080", "720", "480", "360")

        private const val PREF_SERVER_KEY = "preferred_server"
        private const val PREF_SERVER_DEFAULT = "Delta"
        private val SERVER_LIST = arrayOf(
            "Delta", "Epsilon", "FileLions", "StreamWish", "Filemoon",
            "Doodstream", "Okru", "StreamTape", "SolidFiles", "Od.lk", "CldUp",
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
        val newAnime = SAnime.create()
        newAnime.title = document.selectFirst("main h1")?.text()?.trim().orEmpty()
        newAnime.genre = document.select("main a[href^=/genero/]").joinToString { it.text().trim() }
        newAnime.description = document.selectFirst("main div.max-w-4xl p")?.text()?.trim()
            ?: document.select("main p").firstOrNull { it.text().length > 40 }?.text()?.trim().orEmpty()
        val fullText = document.selectFirst("main")?.text().orEmpty()
        newAnime.status = when {
            fullText.contains("En emisión", ignoreCase = true) -> SAnime.ONGOING
            fullText.contains("Finalizado", ignoreCase = true) -> SAnime.COMPLETED
            else -> SAnime.UNKNOWN
        }
        newAnime.thumbnail_url = document.selectFirst("main img[src*=tmdb]")?.attr("abs:src")
            ?: document.selectFirst("main img")?.attr("abs:src")
        return newAnime
    }

    override fun episodeListParse(response: Response): List<SEpisode> {
        val document = response.asJsoup()
        val episodeList = mutableListOf<SEpisode>()
        document.select("section#episodes a[href^=/ver/], a[href^=/ver/]").forEach { element ->
            val href = element.attr("href")
            if (href.isNotBlank() && episodeList.none { it.url == href }) {
                val epNum = href.substringAfterLast("/").toFloatOrNull() ?: 0f
                val episode = SEpisode.create()
                episode.setUrlWithoutDomain(href)
                episode.episode_number = epNum
                episode.name = element.selectFirst("h3, h4, span")?.text()?.trim()?.takeIf { it.isNotBlank() }
                    ?: "Episodio ${epNum.toInt()}"
                episodeList.add(episode)
            }
        }
        return episodeList.sortedByDescending { it.episode_number }
    }

    private fun extractPlayersJson(html: String): JsonArray? {
        val q = 34.toChar()
        val marker = "${q}players$q:["
        documentScripts(html).forEach { content ->
            val idx = content.indexOf(marker)
            if (idx != -1) {
                val arrayStart = idx + marker.length - 1
                var depth = 0
                var inString = false
                var escape = false
                for (i in arrayStart until content.length) {
                    val c = content[i]
                    if (escape) {
                        escape = false
                        continue
                    }
                    if (c == 92.toChar()) {
                        escape = true
                        continue
                    }
                    if (c == q) {
                        inString = !inString
                        continue
                    }
                    if (!inString) {
                        if (c == '[') {
                            depth++
                        } else if (c == ']') {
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
        val q = 34.toChar()
        val bs = 92.toChar()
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
                .replace("$bs$q", "$q")
                .replace("$bs$bs", "$bs")
            results.add(unescaped)
            pos = end + 3
        }
        return results
    }

    private fun parseJsonArray(jsonElement: JsonElement?): List<JsonElement> {
        val list = mutableListOf<JsonElement>()
        jsonElement?.jsonObject?.entries?.forEach { list.add(it.value) }
        return list
    }

    private fun resolveEmbedUrl(bridgeUrl: String, episodeUrl: String): String {
        val bridgeHeaders = headers.newBuilder()
            .add("Referer", episodeUrl)
            .build()
        val response = runCatching { client.newCall(GET(bridgeUrl, bridgeHeaders)).execute() }.getOrNull()
            ?: return bridgeUrl
        val finalUrl = response.request.url.toString()
        val body = runCatching { response.body.string() }.getOrDefault("")
        if (finalUrl != bridgeUrl && !finalUrl.contains("/v/")) {
            return finalUrl
        }
        val doc = org.jsoup.Jsoup.parse(body, finalUrl)
        val iframeSrc = doc.selectFirst("iframe[src]")?.attr("abs:src").orEmpty()
        if (iframeSrc.startsWith("http") && !iframeSrc.contains("/v/")) {
            return iframeSrc
        }
        val q = 34.toChar()
        val sq = 39.toChar()
        val urlRegex = Regex("""https?://[^\s$q$sq<>]+""")
        val candidate = urlRegex.findAll(body)
            .map { it.value }
            .firstOrNull { u ->
                !u.contains("animelatinohd") &&
                    !u.contains("googleapis") &&
                    !u.contains("gstatic") &&
                    !u.contains("cloudflare") &&
                    !u.contains("w3.org") &&
                    !u.endsWith(".js") &&
                    !u.endsWith(".css") &&
                    !u.endsWith(".png") &&
                    !u.endsWith(".jpg")
            }
        return candidate ?: finalUrl
    }

    private fun extractHlsDirect(embedUrl: String, prefix: String): List<Video> {
        val embedHost = runCatching { embedUrl.toHttpUrl().host }.getOrNull() ?: return emptyList()
        val embedHeaders = headers.newBuilder()
            .add("Referer", embedUrl)
            .add("Origin", "https://$embedHost")
            .build()
        val html = runCatching { client.newCall(GET(embedUrl, embedHeaders)).execute().body.string() }.getOrNull()
            ?: return emptyList()
        val unpacked = runCatching { Unpacker.unpack(html) }.getOrDefault("")
        val combined = "$html
$unpacked"
        val q = 34.toChar()
        val sq = 39.toChar()
        val m3u8Regex = Regex("""https?://[^\s$q$sq<>]+\.m3u8[^\s$q$sq<>]*""")
        val m3u8Url = m3u8Regex.find(combined)?.value ?: return emptyList()
        return runCatching {
            playlistUtils.extractFromHls(
                playlistUrl = m3u8Url,
                referer = "https://$embedHost/",
                videoNameGen = { quality -> "$prefix $quality" },
            )
        }.getOrElse {
            listOf(Video(videoUrl = m3u8Url, videoTitle = "$prefix HLS"))
        }
    }

    override fun videoListParse(response: Response): List<Video> {
        val episodeUrl = response.request.url.toString()
        val html = response.body.string()
        val playersArray = extractPlayersJson(html) ?: return emptyList()
        val videoList = mutableListOf<Video>()

        val serverItems = mutableListOf<JsonElement>()
        playersArray.forEach { group ->
            if (group is JsonArray) {
                group.forEach { serverItems.add(it) }
            } else {
                serverItems.addAll(parseJsonArray(group))
            }
        }

        val filteredServers = serverItems.filter { element ->
            val obj = element.jsonObject
            val serverName = obj["server_name"]?.jsonPrimitive?.content.orEmpty()
            val showDesktop = obj["show_desktop"]?.jsonPrimitive?.booleanOrNull ?: true
            showDesktop && !serverName.equals("Gamma", ignoreCase = true)
        }

        filteredServers.parallelCatchingFlatMapBlocking { element ->
            val item = element.jsonObject
            val langRaw = item["language"]?.jsonPrimitive?.content
                ?: item["languaje"]?.jsonPrimitive?.content
                ?: "1"
            val language = when (langRaw) {
                "1", "LAT" -> "[LAT]"
                "3", "ESP" -> "[ESP]"
                else -> "[SUB]"
            }
            val serverName = item["server_name"]?.jsonPrimitive?.content ?: "Server"
            val bridgeUrl = item["bridge_url"]?.jsonPrimitive?.content.orEmpty()
            if (bridgeUrl.isBlank()) return@parallelCatchingFlatMapBlocking emptyList<Video>()

            val url = resolveEmbedUrl(bridgeUrl, episodeUrl)
            val embedUrl = url.lowercase()
            val prefix = "$language $serverName:"

            when {
                embedUrl.contains("filemoon") -> {
                    val vidHeaders = headers.newBuilder()
                        .add("Origin", "https://${url.toHttpUrl().host}")
                        .add("Referer", "https://${url.toHttpUrl().host}/")
                        .build()
                    FilemoonExtractor(client).videosFromUrl(url, prefix = prefix, headers = vidHeaders)
                }

                embedUrl.contains("lplaygo") ||
                    embedUrl.contains("lulustream") ||
                    embedUrl.contains("luluvdo") ||
                    embedUrl.contains("filelions") ||
                    embedUrl.contains("lion") ||
                    embedUrl.contains("streamwish") ||
                    embedUrl.contains("wishembed") ||
                    embedUrl.contains("strwish") -> {
                    val wishVideos = runCatching {
                        StreamWishExtractor(client, headers).videosFromUrl(url, prefix = prefix)
                    }.getOrDefault(emptyList())
                    wishVideos.ifEmpty { extractHlsDirect(url, prefix) }
                }

                embedUrl.contains("streamtape") -> {
                    StreamTapeExtractor(client).videoFromUrl(url, "$language Streamtape")?.let(::listOf).orEmpty()
                }

                embedUrl.contains("dood") -> {
                    DoodExtractor(client).videoFromUrl(url, language)?.let(::listOf).orEmpty()
                }

                embedUrl.contains("okru") || embedUrl.contains("ok.ru") -> {
                    OkruExtractor(client).videosFromUrl(url, language)
                }

                embedUrl.contains("solidfiles") -> {
                    SolidFilesExtractor(client).videosFromUrl(url, language)
                }

                embedUrl.contains("od.lk") -> {
                    listOf(Video(videoUrl = url, videoTitle = "$language Od.lk"))
                }

                embedUrl.contains("cldup.com") -> {
                    listOf(Video(videoUrl = url, videoTitle = "$language CldUp"))
                }

                embedUrl.contains(".m3u8") -> {
                    runCatching {
                        playlistUtils.extractFromHls(
                            playlistUrl = url,
                            referer = episodeUrl,
                            videoNameGen = { quality -> "$prefix $quality" },
                        )
                    }.getOrElse {
                        listOf(Video(videoUrl = url, videoTitle = "$prefix HLS"))
                    }
                }

                embedUrl.contains(".mp4") -> {
                    listOf(Video(videoUrl = url, videoTitle = "$prefix MP4"))
                }

                else -> extractHlsDirect(url, prefix)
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
            val href = element.attr("href")
            if (title.isNotBlank() && href.isNotBlank()) {
                val anime = SAnime.create()
                anime.setUrlWithoutDomain(href)
                anime.title = title
                anime.thumbnail_url = element.selectFirst("img")?.attr("abs:src")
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
