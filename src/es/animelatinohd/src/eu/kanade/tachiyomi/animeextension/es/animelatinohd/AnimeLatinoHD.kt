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
            "Delta", "Epsilon", "Gamma", "FileLions", "Filemoon",
            "StreamWish", "StreamTape", "Doodstream", "Okru", "SolidFiles",
            "Od.lk", "CldUp",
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
        newAnime.setUrlWithoutDomain(response.request.url.toString())
        newAnime.title = document.selectFirst("main h1")?.text()?.trim().orEmpty()
        newAnime.genre = document.select("main a[href^=/genero/]").joinToString { it.text().trim() }
        newAnime.description = document.select("main div.max-w-4xl p").joinToString("

") { it.text().trim() }

        val statusText = document.select("main span, main div").firstOrNull { el ->
            val t = el.ownText().trim()
            t == "En emisión" || t == "Finalizado" || t == "Pausado" || t == "Próximamente"
        }?.ownText()?.trim().orEmpty()
        newAnime.status = parseStatus(statusText)

        val posterImg = document.selectFirst("main img[src*=/t/p/], main img[alt*=${newAnime.title}]")
            ?: document.selectFirst("main img")
        newAnime.thumbnail_url = posterImg?.absUrl("src")?.ifEmpty { posterImg.attr("src") }
        return newAnime
    }

    override fun episodeListParse(response: Response): List<SEpisode> {
        val document = response.asJsoup()
        val episodeList = mutableListOf<SEpisode>()
        document.select("section#episodes a[href^=/ver/], main a[href^=/ver/]").forEach { element ->
            val href = element.attr("href")
            if (href.isBlank() || episodeList.any { it.url == href }) return@forEach

            val epNumStr = element.selectFirst("span.text-yellow-400")?.text()?.trim()
                ?: href.substringAfterLast("/")
            val epNum = epNumStr.toFloatOrNull() ?: 0f

            val episode = SEpisode.create()
            episode.setUrlWithoutDomain(href)
            episode.episode_number = epNum
            episode.name = if (epNumStr.isNotEmpty()) "Episodio $epNumStr" else element.text().trim()
            episodeList.add(episode)
        }
        return episodeList.sortedByDescending { it.episode_number }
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
        val q = '"'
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

    private fun resolveBridgeEmbedUrl(bridgeUrl: String, episodeUrl: String): String {
        val q = '"'
        val sq = 39.toChar()
        val bridgeHeaders = headers.newBuilder()
            .add("Referer", episodeUrl)
            .build()
        val res = runCatching {
            client.newCall(GET(bridgeUrl, bridgeHeaders)).execute()
        }.getOrNull() ?: return bridgeUrl

        val finalUrl = res.request.url.toString()
        val body = runCatching { res.body.string() }.getOrDefault("")
        res.close()

        val doc = org.jsoup.Jsoup.parse(body, finalUrl)
        val iframeSrc = doc.select("iframe[src]")
            .map { it.absUrl("src").ifEmpty { it.attr("src") } }
            .firstOrNull { src ->
                src.startsWith("http") && !src.contains("googletagmanager") && !src.contains("facebook") && !src.contains("ads")
            }
        if (!iframeSrc.isNullOrEmpty()) return iframeSrc

        val urlRegex = Regex("https?://[^\\s$q$sq<>]+")
        val embeddedUrl = urlRegex.findAll(body)
            .map { it.value }
            .firstOrNull { url ->
                !url.contains("animelatinohd") &&
                    !url.contains("w3.org") &&
                    !url.contains("google") &&
                    !url.contains("cloudflare") &&
                    !url.endsWith(".js") &&
                    !url.endsWith(".css") &&
                    !url.endsWith(".png") &&
                    !url.endsWith(".jpg")
            }
        return embeddedUrl ?: finalUrl
    }

    private fun extractFallbackHls(embedUrl: String, referer: String): List<Video> {
        val q = '"'
        val sq = 39.toChar()
        val reqHeaders = headers.newBuilder()
            .add("Referer", referer)
            .build()
        val body = runCatching {
            client.newCall(GET(embedUrl, reqHeaders)).execute().use { it.body.string() }
        }.getOrNull() ?: return emptyList()

        val unpacked = JsUnpacker.unpackAndCombine(body).orEmpty()
        val fullText = body + "
" + unpacked
        val m3u8Regex = Regex("https?://[^\\s$q$sq<>]+\\.m3u8[^\\s$q$sq<>]*")
        val m3u8Url = m3u8Regex.find(fullText)?.value ?: return emptyList()

        val videoHeaders = headers.newBuilder()
            .add("Referer", embedUrl)
            .add("Origin", "https://${embedUrl.toHttpUrl().host}")
            .build()
        return playlistUtils.extractFromHls(m3u8Url, videoHeaders = videoHeaders)
    }

    private fun parseJsonArray(json: JsonElement?): List<JsonElement> {
        val list = mutableListOf<JsonElement>()
        json?.jsonObject?.entries?.forEach { list.add(it.value) }
        return list
    }

    override fun videoListParse(response: Response): List<Video> {
        val episodeUrl = response.request.url.toString()
        val html = response.body.string()
        val videoList = mutableListOf<Video>()

        val playersElement = extractPlayersJson(html) ?: return emptyList()
        val groups = if (playersElement is JsonArray) {
            playersElement
        } else {
            JsonArray(parseJsonArray(playersElement))
        }

        groups.forEach { group ->
            val servers = runCatching { group.jsonArray }.getOrNull() ?: return@forEach
            servers.forEach { serverElement ->
                val item = runCatching { serverElement.jsonObject }.getOrNull() ?: return@forEach
                val serverName = item["server_name"]?.jsonPrimitive?.content ?: "Server"
                val showDesktop = item["show_desktop"]?.jsonPrimitive?.content?.toBooleanStrictOrNull() ?: true
                if (!showDesktop || serverName.equals("Gamma", ignoreCase = true)) {
                    return@forEach
                }

                val langCode = item["language"]?.jsonPrimitive?.content
                    ?: item["languaje"]?.jsonPrimitive?.content
                    ?: "1"
                val language = when (langCode) {
                    "1" -> "[LAT]"
                    "2" -> "[SUB]"
                    "3" -> "[ESP]"
                    else -> "[$langCode]"
                }
                val bridgeUrl = item["bridge_url"]?.jsonPrimitive?.content ?: return@forEach

                listOf(bridgeUrl).parallelCatchingFlatMapBlocking { rawBridge ->
                    val url = resolveBridgeEmbedUrl(rawBridge, episodeUrl)
                    val embedUrl = url.lowercase()
                    val label = "$language $serverName"

                    val extracted = when {
                        embedUrl.contains("filemoon") -> {
                            val vidHeaders = headers.newBuilder()
                                .add("Origin", "https://${url.toHttpUrl().host}")
                                .add("Referer", "https://${url.toHttpUrl().host}/")
                                .build()
                            FilemoonExtractor(client).videosFromUrl(url, prefix = "$label:", headers = vidHeaders)
                        }

                        embedUrl.contains("filelions") || embedUrl.contains("lion") ||
                            embedUrl.contains("streamwish") || embedUrl.contains("wish") ||
                            embedUrl.contains("lplaygo") || embedUrl.contains("lulustream") ||
                            embedUrl.contains("luluvdo") -> {
                            StreamWishExtractor(client, headers).videosFromUrl(url, prefix = "$label:")
                        }

                        embedUrl.contains("streamtape") -> {
                            StreamTapeExtractor(client).videoFromUrl(url, label)?.let(::listOf).orEmpty()
                        }

                        embedUrl.contains("dood") -> {
                            DoodExtractor(client).videoFromUrl(url, label)?.let(::listOf).orEmpty()
                        }

                        embedUrl.contains("okru") || embedUrl.contains("ok.ru") -> {
                            OkruExtractor(client).videosFromUrl(url, label)
                        }

                        embedUrl.contains("solidfiles") -> {
                            SolidFilesExtractor(client).videosFromUrl(url, label)
                        }

                        embedUrl.contains("od.lk") -> {
                            Video(videoUrl = url, videoTitle = label).let(::listOf)
                        }

                        embedUrl.contains("cldup.com") -> {
                            Video(videoUrl = url, videoTitle = label).let(::listOf)
                        }

                        embedUrl.contains(".m3u8") || embedUrl.contains(".mp4") -> {
                            Video(videoUrl = url, videoTitle = label).let(::listOf)
                        }

                        else -> emptyList()
                    }

                    if (extracted.isNotEmpty()) {
                        extracted
                    } else {
                        extractFallbackHls(url, rawBridge).map { video ->
                            Video(
                                videoUrl = video.videoUrl,
                                videoTitle = "$label ${video.videoTitle}",
                                headers = video.headers,
                            )
                        }
                    }
                }.let(videoList::addAll)
            }
        }
        return videoList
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
        val animeList = mutableListOf<SAnime>()
        val hasNextPage = document.select("nav[aria-label=Paginación] a[rel=next]").any()
        document.select("main a[href^=/anime/]").forEach { element ->
            val title = element.selectFirst("h3")?.text()?.trim().orEmpty()
            val href = element.attr("href")
            if (title.isEmpty() || href.isEmpty()) return@forEach

            val anime = SAnime.create()
            anime.setUrlWithoutDomain(href)
            val img = element.selectFirst("img")
            anime.thumbnail_url = img?.absUrl("src")?.ifEmpty { img.attr("src") }
            anime.title = title
            animeList.add(anime)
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
                Pair("Maho Shoujo", "mahou-shoujo"),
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

    private fun parseStatus(statusString: String): Int = when {
        statusString.contains("En emisión", ignoreCase = true) || statusString == "1" -> SAnime.ONGOING
        statusString.contains("Finalizado", ignoreCase = true) || statusString == "0" -> SAnime.COMPLETED
        statusString.contains("Pausado", ignoreCase = true) || statusString == "2" -> SAnime.ON_HIATUS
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
