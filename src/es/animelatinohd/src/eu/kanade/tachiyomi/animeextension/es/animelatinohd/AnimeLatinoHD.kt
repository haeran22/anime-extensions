package eu.kanade.tachiyomi.animeextension.es.animelatinohd

import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
import aniyomi.lib.doodextractor.DoodExtractor
import aniyomi.lib.filemoonextractor.FilemoonExtractor
import aniyomi.lib.okruextractor.OkruExtractor
import aniyomi.lib.streamtapeextractor.StreamTapeExtractor
import aniyomi.lib.streamwishextractor.StreamWishExtractor
import aniyomi.lib.unpacker.JsUnpacker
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
            "Delta", "Epsilon", "FileLions", "Filemoon", "StreamWish",
            "StreamTape", "Doodstream", "Okru", "SolidFiles", "Od.lk",
            "CldUp", "YourUpload", "BurstCloud", "Mp4Upload", "Upstream",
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
        newAnime.description = document.select("main div.max-w-4xl p")
            .map { it.text().trim() }
            .filter { it.isNotEmpty() }
            .joinToString("\n\n")
        val statusText = document.select("main span, main div")
            .firstOrNull { it.ownText().contains("En emisión", true) || it.ownText().contains("Finalizado", true) }
            ?.ownText()
            .orEmpty()
        newAnime.status = parseStatus(statusText)
        newAnime.thumbnail_url = document.selectFirst("main img[src*=/t/p/], main img[alt]")?.absUrl("src")
        return newAnime
    }

    override fun episodeListParse(response: Response): List<SEpisode> {
        val document = response.asJsoup()
        val episodeList = mutableListOf<SEpisode>()
        document.select("section#episodes a[href^=/ver/], main a[href^=/ver/]").forEach { element ->
            val href = element.attr("href")
            if (href.isBlank()) return@forEach
            val num = href.substringAfterLast('/').toFloatOrNull() ?: return@forEach
            val episode = SEpisode.create()
            episode.setUrlWithoutDomain(href)
            episode.episode_number = num
            val epLabel = if (num % 1f == 0f) num.toInt().toString() else num.toString()
            episode.name = "Episodio $epLabel"
            episodeList.add(episode)
        }
        return episodeList.distinctBy { it.url }.sortedByDescending { it.episode_number }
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
                var escaped = false
                for (i in arrayStart until content.length) {
                    val c = content[i]
                    if (escaped) {
                        escaped = false
                        continue
                    }
                    if (c == 92.toChar()) {
                        escaped = true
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
                .replace("$bs$bs", "$bs")
            results.add(unescaped)
            pos = end + 3
        }
        return results
    }

    private fun resolveEmbedUrl(bridgeUrl: String, episodeUrl: String): String {
        val bridgeHeaders = headers.newBuilder()
            .add("Referer", episodeUrl)
            .build()
        val res = client.newCall(GET(bridgeUrl, bridgeHeaders)).execute()
        val finalUrl = res.request.url.toString()
        val body = res.body.string()
        res.close()
        if (!finalUrl.contains("website.")) {
            return finalUrl
        }
        val doc = org.jsoup.Jsoup.parse(body, finalUrl)
        val iframeSrc = doc.selectFirst("iframe[src]")?.absUrl("src")
        if (!iframeSrc.isNullOrBlank() && !iframeSrc.contains("website.")) {
            return iframeSrc
        }
        val q = 34.toChar()
        val sq = 39.toChar()
        val urlRegex = Regex("""https?://[^\s$q$sq<>]+""")
        return urlRegex.findAll(body)
            .map { it.value }
            .firstOrNull { candidate ->
                !candidate.contains("website.") &&
                    !candidate.contains("animelatinohd") &&
                    !candidate.contains("googleapis") &&
                    !candidate.contains("gstatic") &&
                    !candidate.contains("w3.org")
            } ?: finalUrl
    }

    private fun extractHlsFallback(embedUrl: String, prefix: String): List<Video> {
        val embedHost = embedUrl.toHttpUrl().host
        val embedHeaders = headers.newBuilder()
            .add("Referer", "https://$embedHost/")
            .add("Origin", "https://$embedHost")
            .build()
        val body = runCatching {
            client.newCall(GET(embedUrl, embedHeaders)).execute().use { it.body.string() }
        }.getOrNull().orEmpty()
        if (body.isBlank()) return emptyList()

        val unpacked = runCatching { JsUnpacker.unpackAndCombine(body) }.getOrNull().orEmpty()
        val searchSpace = "$body\n$unpacked"
        val q = 34.toChar()
        val sq = 39.toChar()
        val m3u8Regex = Regex("""https?://[^\s$q$sq<>]+\.m3u8[^\s$q$sq<>]*""")
        val m3u8Url = m3u8Regex.find(searchSpace)?.value ?: return emptyList()
        return listOf(Video(m3u8Url, "$prefix HLS", headers = embedHeaders))
    }

    override fun videoListParse(response: Response): List<Video> {
        val episodeUrl = response.request.url.toString()
        val html = response.body.string()
        val videoList = mutableListOf<Video>()
        val players = extractPlayersJson(html) ?: return emptyList()

        val serverItems = mutableListOf<JsonElement>()
        players.forEach { entry ->
            if (entry is JsonArray) {
                entry.forEach { serverItems.add(it) }
            } else {
                serverItems.add(entry)
            }
        }

        serverItems.parallelCatchingFlatMapBlocking { element ->
            val item = element.jsonObject
            val serverName = item["server_name"]?.jsonPrimitive?.content.orEmpty()
            val showDesktop = item["show_desktop"]?.jsonPrimitive?.content?.toBooleanStrictOrNull() ?: true
            if (!showDesktop || serverName.equals("Gamma", ignoreCase = true)) {
                return@parallelCatchingFlatMapBlocking emptyList()
            }

            val langRaw = item["language"]?.jsonPrimitive?.content
                ?: item["languaje"]?.jsonPrimitive?.content
                ?: "1"
            val language = when (langRaw.uppercase()) {
                "1", "LAT" -> "[LAT]"
                "2", "SUB" -> "[SUB]"
                "3", "ESP" -> "[ESP]"
                else -> "[$langRaw]"
            }

            val bridgeUrl = item["bridge_url"]?.jsonPrimitive?.content.orEmpty()
            if (bridgeUrl.isBlank()) return@parallelCatchingFlatMapBlocking emptyList()

            val url = resolveEmbedUrl(bridgeUrl, episodeUrl)
            val embedUrl = url.lowercase()
            val labelPrefix = if (serverName.isNotBlank()) "$language $serverName:" else "$language"

            val extracted = when {
                embedUrl.contains("filemoon") -> {
                    val vidHeaders = headers.newBuilder()
                        .add("Origin", "https://${url.toHttpUrl().host}")
                        .add("Referer", "https://${url.toHttpUrl().host}/")
                        .build()
                    FilemoonExtractor(client).videosFromUrl(url, prefix = "$labelPrefix Filemoon:", headers = vidHeaders)
                }

                embedUrl.contains("filelions") ||
                    embedUrl.contains("lion") ||
                    embedUrl.contains("streamwish") ||
                    embedUrl.contains("wishembed") ||
                    embedUrl.contains("lplaygo") ||
                    embedUrl.contains("lulustream") ||
                    embedUrl.contains("luluvdo") -> {
                    StreamWishExtractor(client, headers).videosFromUrl(url, prefix = labelPrefix)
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
                    listOf(Video(url, "$labelPrefix Od.lk"))
                }

                embedUrl.contains("cldup.com") -> {
                    listOf(Video(url, "$labelPrefix CldUp"))
                }

                embedUrl.contains(".m3u8") || embedUrl.contains(".mp4") -> {
                    listOf(Video(url, "$labelPrefix Direct"))
                }

                else -> emptyList()
            }

            extracted.ifEmpty {
                extractHlsFallback(url, labelPrefix)
            }
        }.let(videoList::addAll)

        return videoList
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)!!
        val server = preferences.getString(PREF_SERVER_KEY, PREF_SERVER_DEFAULT)!!
        val lang = preferences.getString(PREF_LANGUAGE_KEY, PREF_LANGUAGE_DEFAULT)!!
        return this.sortedWith(
            compareBy<Video>(
                { video -> video.videoTitle.contains(lang) },
                { video -> video.videoTitle.contains(server, true) },
                { video -> video.videoTitle.contains(quality) },
                { video -> Regex("""(\d+)p""").find(video.videoTitle)?.groupValues?.get(1)?.toIntOrNull() ?: 0 },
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
            val href = element.attr("href")
            if (href.isBlank()) return@forEach
            val title = element.selectFirst("h3")?.text()?.trim()
                ?: element.attr("title").trim()
            if (title.isBlank()) return@forEach
            val anime = SAnime.create()
            anime.setUrlWithoutDomain(href)
            anime.title = title
            anime.thumbnail_url = element.selectFirst("img[src]")?.absUrl("src")
            animeList.add(anime)
        }
        return AnimesPage(animeList.distinctBy { it.url }, hasNextPage)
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
                Pair("Música", "musica"),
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

    private fun parseStatus(statusString: String): Int = when {
        statusString.contains("En emisión", true) || statusString.contains("1") -> SAnime.ONGOING
        statusString.contains("Finalizado", true) || statusString.contains("0") -> SAnime.COMPLETED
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
