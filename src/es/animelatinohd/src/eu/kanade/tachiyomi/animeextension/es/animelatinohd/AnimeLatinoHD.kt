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
            "Gamma", "Delta", "Epsilon", "FileLions", "StreamWish",
            "LuluStream", "Filemoon", "StreamTape", "Doodstream", "Okru",
            "Voe", "SolidFiles", "Od.lk", "CldUp",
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
        anime.description = document.selectFirst("main div.max-w-4xl p")?.text()?.trim().orEmpty()
        anime.genre = document.select("main a[href^=/genero/]").joinToString { it.text().trim() }

        val badgeTexts = document.select("main span").map { it.text().trim() }
        val statusText = badgeTexts.firstOrNull {
            it.equals("En emisión", true) ||
                it.equals("Finalizado", true) ||
                it.equals("Pausado", true) ||
                it.equals("Próximamente", true)
        }.orEmpty()
        anime.status = parseStatus(statusText)

        val posterUrl = document.selectFirst("main img[alt]")?.attr("abs:src").orEmpty()
        if (posterUrl.isNotEmpty()) {
            anime.thumbnail_url = posterUrl
        }

        return anime
    }

    override fun episodeListParse(response: Response): List<SEpisode> {
        val document = response.asJsoup()
        val episodeList = mutableListOf<SEpisode>()

        document.select("section#episodes a[href^=/ver/]").forEach { element ->
            val href = element.attr("abs:href")
            if (href.isBlank()) return@forEach

            val episode = SEpisode.create()
            episode.setUrlWithoutDomain(href)

            val epNumber = href.substringAfterLast("/").toFloatOrNull()
                ?: element.selectFirst("span")?.text()?.filter { it.isDigit() || it == '.' }?.toFloatOrNull()
                ?: 1f
            episode.episode_number = epNumber

            val cleanNum = if (epNumber % 1f == 0f) epNumber.toInt().toString() else epNumber.toString()
            episode.name = "Episodio $cleanNum"

            episodeList.add(episode)
        }

        return episodeList.sortedByDescending { it.episode_number }
    }

    private fun extractPlayersJson(html: String): JsonArray? {
        val q = 34.toChar()
        val bs = 92.toChar()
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
                    if (c == bs && inString) {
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

    private fun resolveBridgeUrl(bridgeUrl: String, episodeUrl: String): String {
        val bridgeHeaders = headers.newBuilder()
            .set("Referer", episodeUrl)
            .build()
        val resp = runCatching {
            client.newCall(GET(bridgeUrl, bridgeHeaders)).execute()
        }.getOrNull() ?: return bridgeUrl

        val finalUrl = resp.request.url.toString()
        val body = runCatching { resp.body.string() }.getOrDefault("")
        resp.close()

        if (!finalUrl.contains("website.") && !finalUrl.contains("/v/")) {
            return finalUrl
        }

        val doc = org.jsoup.Jsoup.parse(body, finalUrl)
        val iframeSrc = doc.selectFirst("iframe[src]")?.attr("abs:src").orEmpty()
        if (iframeSrc.isNotBlank() && !iframeSrc.contains("website.")) {
            return iframeSrc
        }

        val q = 34.toChar()
        val sq = 39.toChar()
        val urlMatch = Regex("""https?://[^\s"'<>]+""").findAll(body)
            .map { it.value.trimEnd(q, sq, ';', ')') }
            .firstOrNull { candidate ->
                !candidate.contains("animelatinohd") &&
                    !candidate.contains("googletagmanager") &&
                    !candidate.contains("cloudflare") &&
                    !candidate.contains("w3.org") &&
                    !candidate.contains("schema.org")
            }

        return urlMatch ?: finalUrl
    }

    private fun extractDirectHls(embedUrl: String, refererUrl: String): List<Video> {
        val reqHeaders = headers.newBuilder()
            .set("Referer", refererUrl)
            .build()
        val html = runCatching {
            client.newCall(GET(embedUrl, reqHeaders)).execute().use { it.body.string() }
        }.getOrDefault("")
        if (html.isBlank()) return emptyList()

        val q = 34.toChar()
        val sq = 39.toChar()
        val m3u8 = Regex("""https?://[^\s"'<>]+\.m3u8[^\s"'<>]*""").find(html)?.value?.trimEnd(q, sq)
        if (!m3u8.isNullOrBlank()) {
            return listOf(Video(videoUrl = m3u8, videoTitle = "HLS"))
        }
        val mp4 = Regex("""https?://[^\s"'<>]+\.mp4[^\s"'<>]*""").find(html)?.value?.trimEnd(q, sq)
        if (!mp4.isNullOrBlank()) {
            return listOf(Video(videoUrl = mp4, videoTitle = "MP4"))
        }
        return emptyList()
    }

    override fun videoListParse(response: Response): List<Video> {
        val episodeUrl = response.request.url.toString()
        val html = response.body.string()
        val playersArray = extractPlayersJson(html) ?: return emptyList()

        val items = mutableListOf<JsonElement>()
        playersArray.forEach { elem ->
            if (elem is JsonArray) {
                items.addAll(elem)
            } else {
                items.add(elem)
            }
        }

        return items.parallelCatchingFlatMapBlocking { elem ->
            val obj = elem.jsonObject
            val bridgeUrl = obj["bridge_url"]?.jsonPrimitive?.content.orEmpty()
            if (bridgeUrl.isBlank()) return@parallelCatchingFlatMapBlocking emptyList()

            val langCode = obj["language"]?.jsonPrimitive?.content ?: "SUB"
            val language = "[$langCode]"
            val serverName = obj["server_name"]?.jsonPrimitive?.content ?: "Server"

            val resolvedUrl = resolveBridgeUrl(bridgeUrl, episodeUrl)
            val embedLower = resolvedUrl.lowercase()

            val extracted = when {
                embedLower.contains("filemoon") -> {
                    val vidHeaders = headers.newBuilder()
                        .add("Origin", "https://${resolvedUrl.toHttpUrl().host}")
                        .add("Referer", "https://${resolvedUrl.toHttpUrl().host}/")
                        .build()
                    FilemoonExtractor(client).videosFromUrl(resolvedUrl, prefix = "$language Filemoon:", headers = vidHeaders)
                }

                embedLower.contains("filelions") ||
                    embedLower.contains("lion") ||
                    embedLower.contains("streamwish") ||
                    embedLower.contains("wish") ||
                    embedLower.contains("lplaygo") ||
                    embedLower.contains("lulustream") ||
                    embedLower.contains("luluvdo") -> {
                    val swVideos = runCatching {
                        StreamWishExtractor(client, headers).videosFromUrl(resolvedUrl, prefix = "$language $serverName:")
                    }.getOrDefault(emptyList())
                    swVideos.ifEmpty {
                        extractDirectHls(resolvedUrl, bridgeUrl).map {
                            Video(videoUrl = it.videoUrl, videoTitle = "$language $serverName (${it.videoTitle})")
                        }
                    }
                }

                embedLower.contains("streamtape") -> {
                    StreamTapeExtractor(client).videoFromUrl(resolvedUrl, "$language Streamtape")?.let(::listOf).orEmpty()
                }

                embedLower.contains("dood") -> {
                    DoodExtractor(client).videoFromUrl(resolvedUrl, language)?.let(::listOf).orEmpty()
                }

                embedLower.contains("okru") || embedLower.contains("ok.ru") -> {
                    OkruExtractor(client).videosFromUrl(resolvedUrl, language)
                }

                embedLower.contains("solidfiles") -> {
                    SolidFilesExtractor(client).videosFromUrl(resolvedUrl, language)
                }

                embedLower.contains("od.lk") -> {
                    listOf(Video(videoUrl = resolvedUrl, videoTitle = "$language Od.lk"))
                }

                embedLower.contains("cldup.com") -> {
                    listOf(Video(videoUrl = resolvedUrl, videoTitle = "$language CldUp"))
                }

                embedLower.contains(".m3u8") || embedLower.contains(".mp4") -> {
                    listOf(Video(videoUrl = resolvedUrl, videoTitle = "$language $serverName"))
                }

                else -> {
                    extractDirectHls(resolvedUrl, bridgeUrl).map {
                        Video(videoUrl = it.videoUrl, videoTitle = "$language $serverName (${it.videoTitle})")
                    }
                }
            }
            extracted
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
            val href = element.attr("abs:href")
            if (href.isBlank() || !seenUrls.add(href)) return@forEach

            val title = element.selectFirst("h3")?.text()?.trim()
                ?: element.selectFirst("img")?.attr("alt")?.trim()
                ?: return@forEach

            val poster = element.selectFirst("img")?.attr("abs:src").orEmpty()

            val anime = SAnime.create()
            anime.setUrlWithoutDomain(href)
            anime.title = title
            if (poster.isNotEmpty()) {
                anime.thumbnail_url = poster
            }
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
        statusString.contains("emisión", true) -> SAnime.ONGOING
        statusString.contains("Finalizado", true) -> SAnime.COMPLETED
        statusString.contains("Pausado", true) -> SAnime.ON_HIATUS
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
