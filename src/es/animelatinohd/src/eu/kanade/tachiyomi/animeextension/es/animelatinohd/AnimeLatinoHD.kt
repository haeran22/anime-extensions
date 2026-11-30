package eu.kanade.tachiyomi.animeextension.es.animelatinohd

import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
import aniyomi.lib.doodextractor.DoodExtractor
import aniyomi.lib.filemoonextractor.FilemoonExtractor
import aniyomi.lib.okruextractor.OkruExtractor
import aniyomi.lib.playlistutils.PlaylistUtils
import aniyomi.lib.streamtapeextractor.StreamTapeExtractor
import aniyomi.lib.streamwishextractor.StreamWishExtractor
import dev.datlag.jsunpacker.JsUnpacker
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

    companion object {
        const val PREF_QUALITY_KEY = "preferred_quality"
        const val PREF_QUALITY_DEFAULT = "1080"
        private val QUALITY_LIST = arrayOf("1080", "720", "480", "360")

        private const val PREF_SERVER_KEY = "preferred_server"
        private const val PREF_SERVER_DEFAULT = "Delta"
        private val SERVER_LIST = arrayOf(
            "Delta",
            "Epsilon",
            "FileLions",
            "Filemoon",
            "StreamWish",
            "Okru",
            "StreamTape",
            "Doodstream",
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
        anime.title = document.selectFirst("main h1")?.text()?.trim().orEmpty()
        anime.genre = document.select("main a[href^=/genero/]").joinToString { it.text().trim() }
        anime.description = document.selectFirst("main div.max-w-4xl p")?.text()?.trim().orEmpty()
        val metaText = document.select("main span").joinToString(" ") { it.text() }
        anime.status = when {
            metaText.contains("En emisión", ignoreCase = true) -> SAnime.ONGOING
            metaText.contains("Finalizado", ignoreCase = true) -> SAnime.COMPLETED
            else -> SAnime.UNKNOWN
        }
        val posterUrl = document.selectFirst("main img[src*=image.tmdb.org]")?.attr("abs:src")
            ?: document.selectFirst("main img[src]")?.attr("abs:src")
        if (!posterUrl.isNullOrBlank()) {
            anime.thumbnail_url = posterUrl.replace("/w300/", "/w600_and_h900_bestv2/")
        }
        return anime
    }

    override fun episodeListParse(response: Response): List<SEpisode> {
        val document = response.asJsoup()
        val episodeLinks = document.select("section#episodes a[href^=/ver/]")
        val fallbackLinks = if (episodeLinks.isEmpty()) {
            document.select("main a[href^=/ver/]")
        } else {
            episodeLinks
        }
        return fallbackLinks.mapNotNull { element ->
            val href = element.attr("href")
            if (href.isBlank()) return@mapNotNull null
            val numStr = href.substringAfterLast("/").trim()
            val epNum = numStr.toFloatOrNull() ?: return@mapNotNull null
            SEpisode.create().apply {
                setUrlWithoutDomain(href)
                episode_number = epNum
                name = if (epNum % 1f == 0f) {
                    "Episodio ${epNum.toInt()}"
                } else {
                    "Episodio $epNum"
                }
            }
        }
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
                                return runCatching {
                                    json.decodeFromString<JsonArray>(rawArray)
                                }.getOrNull()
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
                .replace("${bs}n", "\n")
                .replace("${bs}r", "\r")
                .replace("${bs}t", "\t")
                .replace("$bs$bs", "$bs")
            results.add(unescaped)
            pos = end + 3
        }
        return results
    }

    private fun resolveEmbedUrl(bridgeUrl: String, episodeUrl: String): String {
        val bridgeHeaders = headers.newBuilder()
            .set("Referer", episodeUrl)
            .build()
        val res = client.newCall(GET(bridgeUrl, bridgeHeaders)).execute()
        val finalUrl = res.request.url.toString()
        val bodyHtml = res.body.string()
        if (finalUrl != bridgeUrl && !finalUrl.contains("animelatinohd.com")) {
            return finalUrl
        }
        val doc = org.jsoup.Jsoup.parse(bodyHtml, finalUrl)
        val iframeSrc = doc.selectFirst("iframe[src]")?.attr("abs:src")
        if (!iframeSrc.isNullOrBlank() && !iframeSrc.contains("animelatinohd.com")) {
            return iframeSrc
        }
        val urlRegex = Regex("""https?://[^\s"'<>]+""")
        val found = urlRegex.findAll(bodyHtml)
            .map { it.value.trimEnd(';', ',', ')', ']') }
            .firstOrNull { candidate ->
                val lower = candidate.lowercase()
                !lower.contains("animelatinohd.com") &&
                    !lower.contains("googletagmanager") &&
                    !lower.contains("google-analytics") &&
                    !lower.contains("cloudflare") &&
                    !lower.contains("w3.org") &&
                    !lower.contains("schema.org") &&
                    !lower.endsWith(".js") &&
                    !lower.endsWith(".css") &&
                    !lower.endsWith(".png") &&
                    !lower.endsWith(".jpg") &&
                    !lower.endsWith(".svg")
            }
        return found ?: finalUrl
    }

    private fun extractDirectHlsVideos(embedUrl: String, prefix: String): List<Video> {
        val embedHost = runCatching { embedUrl.toHttpUrl().host }.getOrNull() ?: return emptyList()
        val vidHeaders = headers.newBuilder()
            .set("Referer", "https://$embedHost/")
            .set("Origin", "https://$embedHost")
            .build()
        val html = runCatching {
            client.newCall(GET(embedUrl, vidHeaders)).execute().body.string()
        }.getOrNull().orEmpty()
        if (html.isBlank()) return emptyList()

        val unpacked = runCatching { JsUnpacker.unpackAndCombine(html) }.getOrNull().orEmpty()
        val combined = "$html\n$unpacked"
        val m3u8Regex = Regex("""https?://[^\s"'<>\]+\.m3u8[^\s"'<>\]*""")
        val m3u8Url = m3u8Regex.find(combined)?.value ?: return emptyList()

        return runCatching {
            PlaylistUtils(client, vidHeaders).extractFromHls(
                playlistUrl = m3u8Url,
                videoNameGen = { quality -> "$prefix - $quality" },
            )
        }.getOrNull().orEmpty().ifEmpty {
            listOf(Video(videoUrl = m3u8Url, videoTitle = prefix))
        }
    }

    override fun videoListParse(response: Response): List<Video> {
        val episodeUrl = response.request.url.toString()
        val html = response.body.string()
        val players = extractPlayersJson(html) ?: return emptyList()
        val videoList = mutableListOf<Video>()

        players.parallelCatchingFlatMapBlocking { element: JsonElement ->
            val item = element.jsonObject
            val serverName = item["server_name"]?.jsonPrimitive?.content.orEmpty()
            val showDesktop = item["show_desktop"]?.jsonPrimitive?.booleanOrNull ?: true
            if (!showDesktop || serverName.equals("Gamma", ignoreCase = true)) {
                return@parallelCatchingFlatMapBlocking emptyList()
            }

            val langCode = item["language"]?.jsonPrimitive?.content ?: "SUB"
            val language = "[$langCode]"
            val bridgeUrl = item["bridge_url"]?.jsonPrimitive?.content ?: return@parallelCatchingFlatMapBlocking emptyList()
            val prefix = "$language $serverName"

            val url = resolveEmbedUrl(bridgeUrl, episodeUrl)
            val embedUrl = url.lowercase()

            when {
                embedUrl.contains("filemoon") -> {
                    val vidHeaders = headers.newBuilder()
                        .add("Origin", "https://${url.toHttpUrl().host}")
                        .add("Referer", "https://${url.toHttpUrl().host}/")
                        .build()
                    FilemoonExtractor(client).videosFromUrl(url, prefix = "$prefix:", headers = vidHeaders)
                }

                embedUrl.contains("filelions") || embedUrl.contains("lion") ||
                    embedUrl.contains("streamwish") || embedUrl.contains("wish") -> {
                    val extracted = StreamWishExtractor(client, headers).videosFromUrl(url, prefix = prefix)
                    extracted.ifEmpty { extractDirectHlsVideos(url, prefix) }
                }

                embedUrl.contains("lplaygo") || embedUrl.contains("lulustream") || embedUrl.contains("luluvdo") -> {
                    val extracted = runCatching {
                        StreamWishExtractor(client, headers).videosFromUrl(url, prefix = prefix)
                    }.getOrNull().orEmpty()
                    extracted.ifEmpty { extractDirectHlsVideos(url, prefix) }
                }

                embedUrl.contains("streamtape") -> {
                    StreamTapeExtractor(client).videoFromUrl(url, "$prefix Streamtape")?.let(::listOf).orEmpty()
                }

                embedUrl.contains("dood") -> {
                    DoodExtractor(client).videoFromUrl(url, prefix)?.let(::listOf).orEmpty()
                }

                embedUrl.contains("okru") || embedUrl.contains("ok.ru") -> {
                    OkruExtractor(client).videosFromUrl(url, prefix)
                }

                embedUrl.contains("solidfiles") -> {
                    SolidFilesExtractor(client).videosFromUrl(url, prefix)
                }

                embedUrl.contains("od.lk") -> {
                    listOf(Video(videoUrl = url, videoTitle = "$prefix Od.lk"))
                }

                embedUrl.contains("cldup.com") -> {
                    listOf(Video(videoUrl = url, videoTitle = "$prefix CldUp"))
                }

                embedUrl.contains(".m3u8") -> {
                    runCatching {
                        PlaylistUtils(client, headers).extractFromHls(
                            playlistUrl = url,
                            videoNameGen = { quality -> "$prefix - $quality" },
                        )
                    }.getOrNull().orEmpty().ifEmpty {
                        listOf(Video(videoUrl = url, videoTitle = prefix))
                    }
                }

                embedUrl.contains(".mp4") -> {
                    listOf(Video(videoUrl = url, videoTitle = prefix))
                }

                else -> {
                    extractDirectHlsVideos(url, prefix)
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
        document.select("main a[href^=/anime/]").forEach { element ->
            val href = element.attr("href")
            if (href.isBlank()) return@forEach
            val title = element.selectFirst("h3")?.text()?.trim()
                ?: element.selectFirst("img")?.attr("alt")?.trim()
                ?: return@forEach
            if (title.isBlank()) return@forEach
            val poster = element.selectFirst("img")?.attr("abs:src").orEmpty()
            val anime = SAnime.create().apply {
                setUrlWithoutDomain(href)
                this.title = title
                thumbnail_url = poster
            }
            animeList.add(anime)
        }
        val hasNextPage = document.select("nav[aria-label=Paginación] a[rel=next]").any() ||
            document.select("a[rel=next]").any()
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
