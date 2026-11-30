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
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import okhttp3.Response
import org.jsoup.Jsoup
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
            "Okru", "StreamTape", "Doodstream", "SolidFiles", "Od.lk", "CldUp",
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
        anime.description = document.select("main div.max-w-4xl p")
            .map { it.text().trim() }
            .filter { it.isNotBlank() }
            .joinToString("\n\n")

        val statusText = document.select("main span, main div").firstOrNull {
            val text = it.ownText().trim()
            text.equals("En emisión", ignoreCase = true) ||
                text.equals("Finalizado", ignoreCase = true) ||
                text.equals("Pausado", ignoreCase = true) ||
                text.equals("Próximamente", ignoreCase = true)
        }?.ownText().orEmpty()
        anime.status = parseStatus(statusText)

        val posterImg = document.selectFirst("main img[alt]")?.attr("abs:src").orEmpty()
        if (posterImg.isNotBlank()) {
            anime.thumbnail_url = posterImg
        }

        anime.setUrlWithoutDomain(response.request.url.toString())
        return anime
    }

    override fun episodeListParse(response: Response): List<SEpisode> {
        val document = response.asJsoup()
        val episodeList = mutableListOf<SEpisode>()

        document.select("section#episodes a[href^=/ver/]").forEach { element ->
            val href = element.attr("abs:href")
            if (href.isBlank()) return@forEach

            val numText = element.select("span, div")
                .map { it.ownText().trim() }
                .firstOrNull { it.toFloatOrNull() != null }
                ?: href.substringAfterLast("/")

            val epNum = numText.toFloatOrNull() ?: 1f
            val episode = SEpisode.create().apply {
                setUrlWithoutDomain(href)
                episode_number = epNum
                name = if (epNum % 1f == 0f) {
                    "Episodio ${epNum.toInt()}"
                } else {
                    "Episodio $epNum"
                }
            }
            episodeList.add(episode)
        }

        return episodeList.reversed()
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

    private fun resolveEmbedUrl(bridgeUrl: String, episodeUrl: String): String = runCatching {
        val res = client.newCall(
            GET(
                url = bridgeUrl,
                headers = headers.newBuilder()
                    .add("Referer", episodeUrl)
                    .build(),
            ),
        ).execute()
        val finalUrl = res.request.url.toString()
        val body = res.body.string()
        val doc = Jsoup.parse(body, finalUrl)
        val iframeSrc = doc.selectFirst("iframe[src]")?.attr("abs:src")
        if (!iframeSrc.isNullOrBlank() && !iframeSrc.contains("website.")) {
            iframeSrc
        } else {
            val urlMatch = Regex("https?://[^\\s\"'<>]+").findAll(body)
                .map { it.value }
                .firstOrNull {
                    !it.contains("website.") &&
                        !it.contains("animelatinohd") &&
                        !it.contains("google") &&
                        !it.contains("cloudflare") &&
                        !it.endsWith(".js") &&
                        !it.endsWith(".css") &&
                        !it.endsWith(".png") &&
                        !it.endsWith(".jpg")
                }
            urlMatch ?: finalUrl
        }
    }.getOrDefault(bridgeUrl)

    private fun extractFromHls(embedUrl: String, label: String): List<Video> = runCatching {
        val embedHeaders = headers.newBuilder()
            .add("Referer", embedUrl)
            .add("Origin", "https://${embedUrl.toHttpUrl().host}")
            .build()
        val html = client.newCall(GET(embedUrl, embedHeaders)).execute().body.string()
        val unpacked = Unpacker.unpack(html).ifBlank { html }
        val m3u8Url = Regex("https?://[^\\s\"'<>]+\\.m3u8[^\\s\"'<>]*").find(unpacked)?.value
            ?: Regex("https?://[^\\s\"'<>]+\\.m3u8[^\\s\"'<>]*").find(html)?.value
            ?: return@runCatching emptyList()
        PlaylistUtils(client, embedHeaders).extractFromHls(
            playlistUrl = m3u8Url,
            videoNameGen = { quality: String -> "$label ($quality)" },
        )
    }.getOrDefault(emptyList())

    override fun videoListParse(response: Response): List<Video> {
        val episodeUrl = response.request.url.toString()
        val html = response.body.string()
        val playersArray = extractPlayersJson(html) ?: return emptyList()

        val serverEntries = mutableListOf<Triple<String, String, String>>()
        playersArray.forEach { langGroup ->
            val groupObj = langGroup.jsonObject
            val langName = groupObj["language"]?.jsonPrimitive?.content.orEmpty().lowercase()
            val langTag = when {
                langName.contains("latino") -> "[LAT]"
                langName.contains("castellano") || langName.contains("español") -> "[ESP]"
                else -> "[SUB]"
            }
            val servers = groupObj["servers"] as? JsonArray ?: return@forEach
            servers.forEach { serverEl ->
                val srvObj = serverEl.jsonObject
                val serverName = srvObj["server_name"]?.jsonPrimitive?.content.orEmpty()
                val showDesktop = srvObj["show_desktop"]?.jsonPrimitive?.booleanOrNull ?: true
                if (!showDesktop || serverName.equals("Gamma", ignoreCase = true)) {
                    return@forEach
                }
                val bridgeUrl = srvObj["bridge_url"]?.jsonPrimitive?.content.orEmpty()
                if (bridgeUrl.isNotBlank()) {
                    serverEntries.add(Triple(langTag, serverName, bridgeUrl))
                }
            }
        }

        return serverEntries.parallelCatchingFlatMapBlocking { (language, serverName, bridgeUrl) ->
            val url = resolveEmbedUrl(bridgeUrl, episodeUrl)
            val embedUrl = url.lowercase()
            val label = "$language $serverName"

            when {
                embedUrl.contains("lplaygo") ||
                    embedUrl.contains("lulustream") ||
                    embedUrl.contains("luluvdo") ||
                    embedUrl.contains("streamwish") ||
                    embedUrl.contains("filelions") ||
                    embedUrl.contains("lion") -> {
                    val wishVideos = runCatching {
                        StreamWishExtractor(client, headers).videosFromUrl(url, prefix = "$label:")
                    }.getOrDefault(emptyList())
                    wishVideos.ifEmpty { extractFromHls(url, label) }
                }

                embedUrl.contains("filemoon") -> {
                    val vidHeaders = headers.newBuilder()
                        .add("Origin", "https://${url.toHttpUrl().host}")
                        .add("Referer", "https://${url.toHttpUrl().host}/")
                        .build()
                    FilemoonExtractor(client).videosFromUrl(url, prefix = "$label:", headers = vidHeaders)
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
                    listOf(Video(url, "$label Od.lk", url))
                }

                embedUrl.contains("cldup.com") -> {
                    listOf(Video(url, "$label CldUp", url))
                }

                embedUrl.contains(".m3u8") -> {
                    PlaylistUtils(client, headers).extractFromHls(
                        playlistUrl = url,
                        videoNameGen = { quality: String -> "$label ($quality)" },
                    )
                }

                embedUrl.contains(".mp4") -> {
                    listOf(Video(url, label, url))
                }

                else -> extractFromHls(url, label)
            }
        }
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val preferredQuality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)!!
        val preferredServer = preferences.getString(PREF_SERVER_KEY, PREF_SERVER_DEFAULT)!!
        val preferredLang = preferences.getString(PREF_LANGUAGE_KEY, PREF_LANGUAGE_DEFAULT)!!
        return this.sortedWith(
            compareBy<Video>(
                { video -> video.videoTitle.contains(preferredLang) },
                { video -> video.videoTitle.contains(preferredServer, true) },
                { video -> video.videoTitle.contains(preferredQuality) },
                { video -> Regex("(\\d+)p").find(video.videoTitle)?.groupValues?.get(1)?.toIntOrNull() ?: 0 },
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
            val href = element.attr("abs:href")
            if (href.isBlank()) return@forEach
            val title = element.selectFirst("h3")?.text()?.trim().orEmpty()
            if (title.isBlank()) return@forEach

            val anime = SAnime.create().apply {
                setUrlWithoutDomain(href)
                this.title = title
                thumbnail_url = element.selectFirst("img")?.attr("abs:src")
            }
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
        statusString.contains("En emisión", ignoreCase = true) -> SAnime.ONGOING
        statusString.contains("Finalizado", ignoreCase = true) -> SAnime.COMPLETED
        statusString.contains("Pausado", ignoreCase = true) -> SAnime.ON_HIATUS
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
