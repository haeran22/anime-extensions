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
import kotlinx.serialization.json.JsonElement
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
            "Gamma", "Delta", "Epsilon", "LuluStream", "StreamWish",
            "FileLions", "Filemoon", "StreamTape", "Doodstream", "Okru",
            "SolidFiles", "Od.lk", "CldUp",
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
        anime.thumbnail_url = document.selectFirst("main img[src*=/t/p/]")?.attr("abs:src")
            ?: document.selectFirst("meta[property=og:image]")?.attr("content")

        val genres = document.select("main a[href^=/genero/]").map { it.text().trim() }.filter { it.isNotEmpty() }
        if (genres.isNotEmpty()) {
            anime.genre = genres.joinToString()
        }

        val description = document.selectFirst("main div.max-w-4xl p")?.text()?.trim()
            ?: document.selectFirst("meta[name=description]")?.attr("content")
        anime.description = description

        val badgesText = document.select("main span").joinToString(" ") { it.text().lowercase() }
        anime.status = when {
            badgesText.contains("en emisión") || badgesText.contains("emision") -> SAnime.ONGOING
            badgesText.contains("finalizado") -> SAnime.COMPLETED
            else -> SAnime.UNKNOWN
        }

        return anime
    }

    override fun episodeListParse(response: Response): List<SEpisode> {
        val document = response.asJsoup()
        val episodeList = mutableListOf<SEpisode>()
        val seenUrls = mutableSetOf<String>()

        document.select("section#episodes a[href^=/ver/], main a[href^=/ver/]").forEach { element ->
            val href = element.attr("href").trim()
            if (href.isEmpty() || !seenUrls.add(href)) return@forEach

            val epNum = href.substringAfterLast("/").toFloatOrNull() ?: return@forEach
            val episode = SEpisode.create()
            episode.setUrlWithoutDomain(href)
            episode.episode_number = epNum
            episode.name = if (epNum % 1f == 0f) {
                "Episodio ${epNum.toInt()}"
            } else {
                "Episodio $epNum"
            }
            episodeList.add(episode)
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
                        if (c == '[') depth++
                        else if (c == ']') {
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

    private fun resolveBridgeUrl(bridgeUrl: String, episodeUrl: String): String? {
        val bridgeHeaders = headers.newBuilder()
            .set("Referer", episodeUrl)
            .build()
        val resp = runCatching { client.newCall(GET(bridgeUrl, bridgeHeaders)).execute() }.getOrNull() ?: return null
        val finalUrl = resp.request.url.toString()
        val body = runCatching { resp.body.string() }.getOrNull().orEmpty()
        resp.close()

        if (!finalUrl.contains("/v/") && !finalUrl.endsWith("/")) {
            return finalUrl
        }

        val doc = org.jsoup.Jsoup.parse(body, finalUrl)
        val iframeSrc = doc.selectFirst("iframe[src]")?.attr("abs:src")?.trim().orEmpty()
        if (iframeSrc.startsWith("http") && !iframeSrc.contains("animelatinohd.com")) {
            return iframeSrc
        }

        val q = 34.toChar()
        val sq = 39.toChar()
        val urlRegex = Regex("https?://[^\\s$q$sq<>]+")
        return urlRegex.findAll(body)
            .map { it.value }
            .firstOrNull { candidate ->
                !candidate.contains("animelatinohd.com") &&
                    !candidate.contains("cloudflare") &&
                    !candidate.contains("googletagmanager") &&
                    !candidate.contains("flagcdn.com") &&
                    !candidate.contains("tmdb.org") &&
                    !candidate.endsWith(".js") &&
                    !candidate.endsWith(".css") &&
                    !candidate.endsWith(".png") &&
                    !candidate.endsWith(".jpg") &&
                    !candidate.endsWith(".svg")
            }
    }

    private fun extractDirectHlsOrMp4(embedUrl: String, prefix: String): List<Video> {
        val embedHost = runCatching { embedUrl.toHttpUrl().host }.getOrNull() ?: return emptyList()
        val embedHeaders = headers.newBuilder()
            .set("Referer", "https://$embedHost/")
            .set("Origin", "https://$embedHost")
            .build()
        val body = runCatching {
            client.newCall(GET(embedUrl, embedHeaders)).execute().use { it.body.string() }
        }.getOrNull().orEmpty()
        if (body.isEmpty()) return emptyList()

        val q = 34.toChar()
        val sq = 39.toChar()
        val mediaRegex = Regex("https?://[^\\s$q$sq<>]+\\.(?:m3u8|mp4)(?:\\?[^\\s$q$sq<>]*)?")
        return mediaRegex.findAll(body)
            .map { it.value }
            .distinct()
            .map { mediaUrl ->
                Video(videoUrl = mediaUrl, videoTitle = "$prefix Direct")
            }
            .toList()
    }

    override fun videoListParse(response: Response): List<Video> {
        val episodeUrl = response.request.url.toString()
        val html = response.body.string()
        val players = extractPlayersJson(html) ?: return emptyList()

        return players.parallelCatchingFlatMapBlocking { element: JsonElement ->
            val item = element.jsonObject
            val langCode = item["language"]?.jsonPrimitive?.content?.uppercase().orEmpty()
            val language = when (langCode) {
                "LAT" -> "[LAT]"
                "ESP" -> "[ESP]"
                else -> "[SUB]"
            }
            val serverName = item["server_name"]?.jsonPrimitive?.content.orEmpty()
            val bridgeUrl = item["bridge_url"]?.jsonPrimitive?.content.orEmpty()
            if (bridgeUrl.isEmpty()) return@parallelCatchingFlatMapBlocking emptyList()

            val targetUrl = resolveBridgeUrl(bridgeUrl, episodeUrl) ?: return@parallelCatchingFlatMapBlocking emptyList()
            val lower = targetUrl.lowercase()

            when {
                lower.contains("lplaygo") ||
                    lower.contains("lulustream") ||
                    lower.contains("luluvdo") ||
                    lower.contains("streamwish") ||
                    lower.contains("filelions") ||
                    lower.contains("lion") -> {
                    val extracted = runCatching {
                        StreamWishExtractor(client, headers).videosFromUrl(targetUrl, prefix = "$language $serverName:")
                    }.getOrDefault(emptyList())
                    extracted.ifEmpty { extractDirectHlsOrMp4(targetUrl, "$language $serverName") }
                }

                lower.contains("filemoon") -> {
                    val host = targetUrl.toHttpUrl().host
                    val vidHeaders = headers.newBuilder()
                        .add("Origin", "https://$host")
                        .add("Referer", "https://$host/")
                        .build()
                    FilemoonExtractor(client).videosFromUrl(targetUrl, prefix = "$language $serverName:", headers = vidHeaders)
                }

                lower.contains("streamtape") -> {
                    StreamTapeExtractor(client).videoFromUrl(targetUrl, "$language $serverName")?.let(::listOf).orEmpty()
                }

                lower.contains("dood") -> {
                    DoodExtractor(client).videoFromUrl(targetUrl, "$language $serverName")?.let(::listOf).orEmpty()
                }

                lower.contains("okru") || lower.contains("ok.ru") -> {
                    OkruExtractor(client).videosFromUrl(targetUrl, "$language $serverName")
                }

                lower.contains("solidfiles") -> {
                    SolidFilesExtractor(client).videosFromUrl(targetUrl, "$language $serverName")
                }

                lower.contains("od.lk") -> {
                    listOf(Video(videoUrl = targetUrl, videoTitle = "$language Od.lk"))
                }

                lower.contains("cldup.com") -> {
                    listOf(Video(videoUrl = targetUrl, videoTitle = "$language CldUp"))
                }

                lower.contains(".m3u8") || lower.contains(".mp4") -> {
                    listOf(Video(videoUrl = targetUrl, videoTitle = "$language $serverName"))
                }

                else -> extractDirectHlsOrMp4(targetUrl, "$language $serverName")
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
        val animeList = mutableListOf<SAnime>()
        val seenUrls = mutableSetOf<String>()

        document.select("main a[href^=/anime/]").forEach { element ->
            val href = element.attr("href").trim()
            if (href.isEmpty() || !seenUrls.add(href)) return@forEach

            val title = element.selectFirst("h3")?.text()?.trim()
                ?: element.attr("title").trim()
            if (title.isEmpty()) return@forEach

            val anime = SAnime.create()
            anime.setUrlWithoutDomain(href)
            anime.title = title
            anime.thumbnail_url = element.selectFirst("img")?.attr("abs:src")
                ?.replace("/w154/", "/w300/")
                ?.replace("/w200/", "/w300/")
            animeList.add(anime)
        }

        val hasNextPage = document.select("nav[aria-label=Paginación] a[rel=next]").any()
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

    private fun parseStatus(statusString: String): Int = when {
        statusString.contains("1") -> SAnime.ONGOING
        statusString.contains("0") -> SAnime.COMPLETED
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
