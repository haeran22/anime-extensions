package eu.kanade.tachiyomi.animeextension.es.animelatinohd

import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
import aniyomi.lib.doodextractor.DoodExtractor
import aniyomi.lib.filemoonextractor.FilemoonExtractor
import aniyomi.lib.okruextractor.OkruExtractor
import aniyomi.lib.playlistutils.PlaylistUtils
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
            "Delta", "Epsilon", "FileLions", "StreamWish", "Filemoon",
            "StreamTape", "Doodstream", "Okru", "SolidFiles", "Od.lk", "CldUp",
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
        return SAnime.create().apply {
            title = document.selectFirst("main h1")?.text()?.trim().orEmpty()
            genre = document.select("main a[href^=/genero/]").joinToString { it.text().trim() }
            description = document.select("main div.max-w-4xl p").joinToString("\n\n") { it.text().trim() }
            thumbnail_url = document.selectFirst("main img[alt]")?.attr("abs:src")
            val statusText = document.select("main span").firstOrNull {
                val t = it.text().lowercase()
                t.contains("emisión") || t.contains("finalizado") || t.contains("pausado") || t.contains("próximamente")
            }?.text().orEmpty()
            status = parseStatus(statusText)
        }
    }

    override fun episodeListParse(response: Response): List<SEpisode> {
        val document = response.asJsoup()
        return document.select("section#episodes a[href^=/ver/]").map { element ->
            SEpisode.create().apply {
                setUrlWithoutDomain(element.attr("abs:href"))
                val numText = element.selectFirst("span")?.text()?.trim().orEmpty()
                val epNum = numText.toFloatOrNull()
                    ?: element.attr("href").substringAfterLast('/').toFloatOrNull()
                    ?: 0f
                episode_number = epNum
                val epTitle = element.selectFirst("p")?.text()?.trim().orEmpty()
                name = if (epTitle.isNotEmpty() && !epTitle.equals("Episodio $numText", true)) {
                    "Episodio $numText - $epTitle"
                } else {
                    "Episodio $numText"
                }
            }
        }.reversed()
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
                    if (c == 92.toChar() && inString) {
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
                                    json.parseToJsonElement(rawArray) as? JsonArray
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

    private fun resolveBridgeUrl(bridgeUrl: String, episodeUrl: String): String {
        val bridgeHeaders = headers.newBuilder()
            .set("Referer", episodeUrl)
            .build()
        val response = runCatching {
            client.newCall(GET(bridgeUrl, bridgeHeaders)).execute()
        }.getOrNull() ?: return bridgeUrl

        val finalUrl = response.request.url.toString()
        val body = runCatching { response.body.string() }.getOrDefault("")
        if (body.isBlank()) return finalUrl

        val doc = org.jsoup.Jsoup.parse(body, finalUrl)
        val iframeSrc = doc.selectFirst("iframe[src]")?.attr("abs:src").orEmpty()
        if (iframeSrc.startsWith("http") && !iframeSrc.contains("website.")) {
            return iframeSrc
        }

        val q = 34.toChar()
        val sq = 39.toChar()
        val urlRegex = Regex("https?://[^$q$sq<>\\s]+")
        val found = urlRegex.findAll(body)
            .map { it.value.trimEnd(q, sq, ';', ')') }
            .firstOrNull { candidate ->
                val lower = candidate.lowercase()
                !lower.contains("website.") &&
                    !lower.contains("animelatinohd") &&
                    !lower.contains("googleapis") &&
                    !lower.contains("gstatic") &&
                    !lower.contains("w3.org") &&
                    !lower.contains("cloudflare") &&
                    (
                        lower.contains("/e/") ||
                            lower.contains("/v/") ||
                            lower.contains("embed") ||
                            lower.contains(".m3u8") ||
                            lower.contains(".mp4")
                        )
            }
        return found ?: finalUrl
    }

    private fun extractDirectHls(embedUrl: String, labelPrefix: String): List<Video> {
        val embedHost = runCatching { embedUrl.toHttpUrl().host }.getOrDefault("")
        val embedHeaders = headers.newBuilder()
            .set("Referer", "https://$embedHost/")
            .set("Origin", "https://$embedHost")
            .build()
        val html = runCatching {
            client.newCall(GET(embedUrl, embedHeaders)).execute().body.string()
        }.getOrDefault("")
        if (html.isBlank()) return emptyList()

        val unpacked = if (html.contains("eval(function(p,a,c,k,e,")) {
            JsUnpacker.unpackAndCombine(html).orEmpty()
        } else {
            ""
        }
        val combined = "$html\n$unpacked"
        val q = 34.toChar()
        val sq = 39.toChar()
        val m3u8Regex = Regex("https?://[^$q$sq<>\\s]+\\.m3u8[^$q$sq<>\\s]*")
        val m3u8Url = m3u8Regex.find(combined)?.value ?: return emptyList()

        return runCatching {
            PlaylistUtils(client, embedHeaders).extractFromHls(
                m3u8Url,
                referer = "https://$embedHost/",
                videoNameGen = { quality -> "$labelPrefix $quality" },
            )
        }.getOrDefault(emptyList())
    }

    override fun videoListParse(response: Response): List<Video> {
        val episodeUrl = response.request.url.toString()
        val html = response.body.string()
        val players = extractPlayersJson(html) ?: return emptyList()
        val serverEntries = mutableListOf<JsonElement>()

        players.forEach { group ->
            if (group is JsonArray) {
                group.forEach { serverEntries.add(it) }
            } else {
                serverEntries.add(group)
            }
        }

        val validEntries = serverEntries.filter { entry ->
            val obj = runCatching { entry.jsonObject }.getOrNull() ?: return@filter false
            val serverName = obj["server_name"]?.jsonPrimitive?.content.orEmpty()
            val showDesktop = obj["show_desktop"]?.jsonPrimitive?.booleanOrNull ?: true
            !serverName.equals("Gamma", ignoreCase = true) && showDesktop
        }

        return validEntries.parallelCatchingFlatMapBlocking { entry ->
            val item = entry.jsonObject
            val langCode = item["language"]?.jsonPrimitive?.content
                ?: item["languaje"]?.jsonPrimitive?.content
                ?: "1"
            val language = when (langCode) {
                "1" -> "[LAT]"
                "2" -> "[SUB]"
                else -> "[ESP]"
            }
            val serverName = item["server_name"]?.jsonPrimitive?.content.orEmpty()
            val bridgeUrl = item["bridge_url"]?.jsonPrimitive?.content.orEmpty()
            if (bridgeUrl.isBlank()) return@parallelCatchingFlatMapBlocking emptyList()

            val url = resolveBridgeUrl(bridgeUrl, episodeUrl)
            val embedUrl = url.lowercase()
            val labelPrefix = "$language $serverName:"

            val extracted = when {
                embedUrl.contains("filemoon") -> {
                    val vidHeaders = headers.newBuilder()
                        .add("Origin", "https://${url.toHttpUrl().host}")
                        .add("Referer", "https://${url.toHttpUrl().host}/")
                        .build()
                    FilemoonExtractor(client).videosFromUrl(url, prefix = labelPrefix, headers = vidHeaders)
                }

                embedUrl.contains("filelions") ||
                    embedUrl.contains("lion") ||
                    embedUrl.contains("streamwish") ||
                    embedUrl.contains("wishembed") ||
                    embedUrl.contains("strwish") -> {
                    StreamWishExtractor(client, headers).videosFromUrl(url, prefix = labelPrefix)
                }

                embedUrl.contains("lplaygo") ||
                    embedUrl.contains("lulustream") ||
                    embedUrl.contains("luluvdo") -> {
                    val wishTry = runCatching {
                        StreamWishExtractor(client, headers).videosFromUrl(url, prefix = labelPrefix)
                    }.getOrDefault(emptyList())
                    wishTry.ifEmpty { extractDirectHls(url, labelPrefix) }
                }

                embedUrl.contains("streamtape") -> {
                    StreamTapeExtractor(client).videoFromUrl(url, labelPrefix)?.let(::listOf).orEmpty()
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

                embedUrl.contains("od.lk") || embedUrl.contains("cldup.com") || embedUrl.contains(".mp4") -> {
                    listOf(Video(videoUrl = url, videoTitle = labelPrefix))
                }

                embedUrl.contains(".m3u8") -> {
                    PlaylistUtils(client, headers).extractFromHls(
                        url,
                        referer = "$baseUrl/",
                        videoNameGen = { quality -> "$labelPrefix $quality" },
                    )
                }

                else -> extractDirectHls(url, labelPrefix)
            }

            extracted.ifEmpty { extractDirectHls(url, labelPrefix) }
        }
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)!!
        val server = preferences.getString(PREF_SERVER_KEY, PREF_SERVER_DEFAULT)!!
        val lang = preferences.getString(PREF_LANGUAGE_KEY, PREF_LANGUAGE_DEFAULT)!!
        return this.sortedWith(
            compareBy<Video>(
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
            val title = element.selectFirst("h3")?.text()?.trim().orEmpty()
            if (title.isEmpty()) return@mapNotNull null
            SAnime.create().apply {
                setUrlWithoutDomain(element.attr("abs:href"))
                this.title = title
                thumbnail_url = element.selectFirst("img")?.attr("abs:src")
            }
        }.distinctBy { it.url }

        val hasNextPage = document.selectFirst("nav[aria-label=Paginación] a[rel=next]") != null ||
            document.select("a[href*=page=]").any { it.text().contains("Siguiente", true) || it.text().contains("»") }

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
                Pair("Maho Shoujo", "mahou-shoujo"),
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
        statusString.contains("emisión", true) -> SAnime.ONGOING
        statusString.contains("finalizado", true) -> SAnime.COMPLETED
        statusString.contains("pausado", true) -> SAnime.ON_HIATUS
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
