package eu.kanade.tachiyomi.animeextension.es.animelatinohd

import android.annotation.SuppressLint
import android.app.Application
import android.os.Handler
import android.os.Looper
import android.preference.ListPreference
import android.preference.PreferenceScreen
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.animesource.online.AnimeHttpLegacySource
import eu.kanade.tachiyomi.lib.doodextractor.DoodExtractor
import eu.kanade.tachiyomi.lib.okruextractor.OkruExtractor
import eu.kanade.tachiyomi.lib.streamtapeextractor.StreamTapeExtractor
import eu.kanade.tachiyomi.lib.streamwishextractor.StreamWishExtractor
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.util.asJsoup
import keiyoushi.source.annotations.Source
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parallelCatchingFlatMapBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import okhttp3.Response
import org.jsoup.Jsoup
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import uy.kohesive.injekt.injectLazy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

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
        return SAnime.create().apply {
            title = document.selectFirst("main h1")?.text()?.trim().orEmpty()
            genre = document.select("main a[href^=/genero/]").joinToString { it.text().trim() }
            description = document.select("main div.max-w-4xl p")
                .map { it.text().trim() }
                .filter { it.isNotBlank() }
                .joinToString("\n\n")
            thumbnail_url = document.selectFirst("main img[src]")?.attr("abs:src")
            val pageText = document.selectFirst("main")?.text().orEmpty()
            status = when {
                pageText.contains("En emisión", ignoreCase = true) -> SAnime.ONGOING
                pageText.contains("Finalizado", ignoreCase = true) -> SAnime.COMPLETED
                else -> SAnime.UNKNOWN
            }
        }
    }

    override fun episodeListParse(response: Response): List<SEpisode> {
        val document = response.asJsoup()
        return document.select("section#episodes a[href^=/ver/]").mapNotNull { element ->
            val href = element.attr("href")
            if (href.isBlank()) return@mapNotNull null
            val epNum = href.substringAfterLast('/').toFloatOrNull() ?: return@mapNotNull null
            val epName = element.selectFirst("h3, h4, span")?.text()?.trim()
                ?.takeIf { it.isNotBlank() }
                ?: "Episodio ${if (epNum % 1f == 0f) epNum.toInt() else epNum}"
            SEpisode.create().apply {
                setUrlWithoutDomain(href)
                episode_number = epNum
                name = epName
            }
        }.sortedByDescending { it.episode_number }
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
                    if (c == '\\') {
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
        val results = mutableListOf<String>()
        val prefix = "self.__next_f.push([1,\""
        var pos = 0

        while (true) {
            val start = html.indexOf(prefix, pos)
            if (start == -1) break
            val contentStart = start + prefix.length

            var end = -1
            var escaped = false
            for (i in contentStart until html.length) {
                val c = html[i]
                if (escaped) {
                    escaped = false
                    continue
                }
                if (c == '\\') {
                    escaped = true
                    continue
                }
                if (c == '"') {
                    end = i
                    break
                }
            }

            if (end == -1) break

            val rawContent = html.substring(contentStart, end)
            val unescaped = runCatching {
                json.decodeFromString<String>("\"$rawContent\"")
            }.getOrDefault(
                rawContent.replace("\\\"", "\"").replace("\\\\", "\\"),
            )

            results.add(unescaped)
            pos = end + 1
        }
        return results
    }

    private fun resolveEmbedUrl(bridgeUrl: String, episodeUrl: String): String = runCatching {
        val request = GET(
            url = bridgeUrl,
            headers = headers.newBuilder()
                .add("Referer", episodeUrl)
                .build(),
        )
        client.newCall(request).execute().use { res ->
            val finalUrl = res.request.url.toString()
            if (finalUrl != bridgeUrl && !finalUrl.contains("animelatinohd") && !finalUrl.contains("website.")) {
                return@runCatching finalUrl
            }
            val body = res.body.string()
            val doc = Jsoup.parse(body, finalUrl)
            val iframeSrc = doc.selectFirst("iframe[src]")?.attr("abs:src")
            if (!iframeSrc.isNullOrBlank() && !iframeSrc.contains("website.") && !iframeSrc.contains("animelatinohd")) {
                iframeSrc
            } else {
                val urlMatch = Regex("""https?://[^\s"'<>\\]+""").findAll(body.replace("\\/", "/"))
                    .map { it.value }
                    .firstOrNull {
                        !it.contains("website.") &&
                            !it.contains("animelatinohd") &&
                            !it.contains("google") &&
                            !it.contains("cloudflare") &&
                            !it.contains("w3.org") &&
                            !it.endsWith(".js") &&
                            !it.endsWith(".css") &&
                            !it.endsWith(".png") &&
                            !it.endsWith(".jpg") &&
                            !it.endsWith(".svg")
                    }
                urlMatch ?: finalUrl
            }
        }
    }.getOrDefault(bridgeUrl)
    private fun unpackPackedJs(html: String): String {
        val match = Regex("""eval\(function\(p,a,c,k,e,[dr]\)\{.*?\}\('(.*?)',\s*(\d+),\s*(\d+),\s*'(.*?)'\.split\('\|'\)""", RegexOption.DOT_MATCHES_ALL)
            .find(html) ?: return ""
        return runCatching {
            val payload = match.groupValues[1]
            val radix = match.groupValues[2].toInt()
            var count = match.groupValues[3].toInt()
            val keywords = match.groupValues[4].split("|")

            fun encodeBase(num: Int, base: Int): String {
                val chars = "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ"
                if (num < base) return chars[num].toString()
                return encodeBase(num / base, base) + chars[num % base]
            }

            var decoded = payload
            while (count-- > 0) {
                if (count < keywords.size && keywords[count].isNotEmpty()) {
                    val token = encodeBase(count, radix)
                    decoded = decoded.replace(Regex("\\b$token\\b"), keywords[count])
                }
            }
            decoded
        }.getOrDefault("")
    }

    private fun extractDirectVideo(pageUrl: String, label: String): List<Video> {
        if (pageUrl.substringBefore("?").endsWith(".mp4", ignoreCase = true)) {
            return listOf(Video(pageUrl, label, pageUrl, headers = headers))
        }
        return runCatching {
            client.newCall(GET(pageUrl, headers)).execute().use { res ->
                val doc = res.asJsoup()
                val videoSrc = doc.selectFirst("video source[src], video[src]")?.attr("abs:src")
                if (!videoSrc.isNullOrBlank()) {
                    listOf(Video(videoSrc, label, videoSrc, headers = headers))
                } else {
                    emptyList()
                }
            }
        }.getOrDefault(emptyList())
    }

    private fun extractFromHls(embedUrl: String, label: String): List<Video> {
        val host = embedUrl.toHttpUrlOrNull()?.host ?: return emptyList()
        val embedHeaders = headers.newBuilder()
            .add("Referer", "https://$host/")
            .add("Origin", "https://$host")
            .build()

        val m3u8Url = if (embedUrl.lowercase().contains(".m3u8")) {
            embedUrl
        } else {
            val html = runCatching {
                client.newCall(GET(embedUrl, embedHeaders)).execute().use { it.body.string() }
            }.getOrNull() ?: return emptyList()

            val unpacked = unpackPackedJs(html)
            Regex("""https?://[^\s"'<>]+\.m3u8[^\s"'<>]*""")
                .find("$html\n$unpacked")
                ?.value
                ?: return emptyList()
        }

        val streamHost = m3u8Url.toHttpUrlOrNull()?.host
        val streamHeaders = if (!streamHost.isNullOrBlank() && streamHost != host) {
            headers.newBuilder()
                .add("Referer", "https://$host/")
                .add("Origin", "https://$host")
                .add("Accept", "*/*")
                .build()
        } else {
            embedHeaders
        }

        return listOf(Video(m3u8Url, label, m3u8Url, headers = streamHeaders))
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun extractFromByse(embedUrl: String, label: String): List<Video> {
        val context = Injekt.get<Application>()
        val latch = CountDownLatch(1)
        var foundM3u8: String? = null
        var lastEmbedHost: String = embedUrl.toHttpUrlOrNull()?.host ?: "ahetxy.org"
        var webView: WebView? = null

        val mainHandler = Handler(Looper.getMainLooper())
        mainHandler.post {
            try {
                webView = WebView(context).apply {
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = true
                    settings.mediaPlaybackRequiresUserGesture = false
                    settings.userAgentString = headers["User-Agent"]

                    webViewClient = object : WebViewClient() {
                        override fun shouldInterceptRequest(
                            view: WebView?,
                            request: WebResourceRequest?,
                        ): WebResourceResponse? {
                            val reqUrl = request?.url?.toString().orEmpty()
                            if (reqUrl.contains("/ukoqs/") || reqUrl.contains("/embed/")) {
                                request?.url?.host?.takeIf { it.isNotBlank() }?.let {
                                    lastEmbedHost = it
                                }
                            }
                            if (reqUrl.contains(".m3u8") && foundM3u8 == null) {
                                foundM3u8 = reqUrl
                                latch.countDown()
                            }
                            return super.shouldInterceptRequest(view, request)
                        }
                    }

                    loadUrl(
                        embedUrl,
                        mapOf("Referer" to "https://website.animelatinohd.com/"),
                    )
                }
            } catch (_: Throwable) {
                latch.countDown()
            }
        }

        latch.await(15, TimeUnit.SECONDS)

        mainHandler.post {
            try {
                webView?.stopLoading()
                webView?.destroy()
            } catch (_: Throwable) {
            }
        }

        val streamUrl = foundM3u8 ?: return emptyList()
        val playHeaders = headers.newBuilder()
            .add("Referer", "https://$lastEmbedHost/")
            .add("Origin", "https://$lastEmbedHost")
            .add("Accept", "*/*")
            .build()

        return listOf(Video(streamUrl, label, streamUrl, headers = playHeaders))
    }

    override fun videoListParse(response: Response): List<Video> {
        val episodeUrl = response.request.url.toString()
        val html = response.body.string()
        val playersArray = extractPlayersJson(html) ?: return emptyList()

        val serverEntries = playersArray.mapNotNull { element ->
            val obj = runCatching { element.jsonObject }.getOrNull() ?: return@mapNotNull null
            val rawBridge = obj["bridge_url"]?.jsonPrimitive?.content.orEmpty().trim()
            if (rawBridge.isBlank()) return@mapNotNull null
            val bridgeUrl = when {
                rawBridge.startsWith("http", ignoreCase = true) -> rawBridge
                rawBridge.startsWith("//") -> "https:$rawBridge"
                rawBridge.startsWith("/") -> "$baseUrl$rawBridge"
                else -> "$baseUrl/$rawBridge"
            }
            val serverName = obj["server_name"]?.jsonPrimitive?.content.orEmpty()
            if (serverName.equals("Gamma", ignoreCase = true)) {
                return@mapNotNull null
            }
            val langRaw = obj["language"]?.jsonPrimitive?.content?.uppercase().orEmpty()
            val language = when {
                langRaw.contains("LAT") -> "[LAT]"
                langRaw.contains("ESP") || langRaw.contains("CAST") -> "[ESP]"
                else -> "[SUB]"
            }
            Triple(bridgeUrl, language, serverName)
        }

        return serverEntries.parallelCatchingFlatMapBlocking { (bridgeUrl, language, serverName) ->
            val url = resolveEmbedUrl(bridgeUrl, episodeUrl)
            val embedUrl = url.lowercase()
            val label = "$language $serverName"

            var hlsAttempted = false

            val extracted = when {
                serverName.equals("Delta", ignoreCase = true) ||
                    embedUrl.contains("filemoon") ||
                    embedUrl.contains("byse") -> {
                    hlsAttempted = true
                    extractFromByse(url, label)
                }

                embedUrl.contains("filelions") ||
                    embedUrl.contains("lion") ||
                    embedUrl.contains("streamwish") -> {
                    StreamWishExtractor(client, headers).videosFromUrl(
                        url,
                        videoNameGen = { quality: String -> "$label ($quality)" },
                    )
                }

                embedUrl.contains("lplaygo") ||
                    embedUrl.contains("lulustream") ||
                    embedUrl.contains("luluvdo") -> {
                    hlsAttempted = true
                    extractFromHls(url, label)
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

                embedUrl.contains("solidfiles") ||
                    embedUrl.contains("od.lk") ||
                    embedUrl.contains("cldup.com") -> {
                    extractDirectVideo(url, label)
                }

                embedUrl.contains("od.lk") || embedUrl.contains("cldup.com") -> {
                    extractDirectVideo(url, label)
                }

                embedUrl.contains(".m3u8") -> {
                    hlsAttempted = true
                    extractFromHls(url, label)
                }

                embedUrl.contains(".mp4") -> {
                    listOf(Video(url, label, url, headers = headers))
                }

                else -> {
                    hlsAttempted = true
                    extractFromHls(url, label)
                }
            }

            if (extracted.isEmpty() && !hlsAttempted) {
                extractFromHls(url, label)
            } else {
                extracted
            }
        }
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val prefQuality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT).orEmpty()
        val prefServer = preferences.getString(PREF_SERVER_KEY, PREF_SERVER_DEFAULT).orEmpty()
        val prefLang = preferences.getString(PREF_LANGUAGE_KEY, PREF_LANGUAGE_DEFAULT).orEmpty()
        val qualityRegex = Regex("""(\d+)p""")

        return this.sortedWith(
            compareBy<Video>(
                { video -> video.videoTitle.contains(prefLang) },
                { video -> video.videoTitle.contains(prefServer, ignoreCase = true) },
                { video ->
                    val videoQuality = qualityRegex.find(video.videoTitle)?.groupValues?.get(1)
                    videoQuality == prefQuality
                },
                { video -> qualityRegex.find(video.videoTitle)?.groupValues?.get(1)?.toIntOrNull() ?: 0 },
            ),
        ).reversed()
    }

    override fun searchAnimeRequest(page: Int, query: String, filters: AnimeFilterList): Request {
        val urlBuilder = "$baseUrl/directorio".toHttpUrl().newBuilder()
            .addQueryParameter("page", page.toString())

        if (query.isBlank()) {
            val filterList = if (filters.isEmpty()) getFilterList() else filters
            val genreFilter = filterList.find { it is GenreFilter } as GenreFilter
            val stateFilter = filterList.find { it is StateFilter } as StateFilter
            val typeFilter = filterList.find { it is TypeFilter } as TypeFilter

            urlBuilder
                .addQueryParameter("genre", genreFilter.toUriPart())
                .addQueryParameter("status", stateFilter.toUriPart())
                .addQueryParameter("type", typeFilter.toUriPart())
        } else {
            urlBuilder.addQueryParameter("search", query)
        }

        return GET(urlBuilder.build())
    }

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        AnimeFilter.Header("La búsqueda por texto ignora los filtros"),
        GenreFilter(),
        StateFilter(),
        TypeFilter(),
    )

    override fun searchAnimeParse(response: Response): AnimesPage {
        val document = response.asJsoup()
        val animeList = document.select("main a[href^=/anime/]").mapNotNull { element ->
            val href = element.attr("href")
            if (href.isBlank()) return@mapNotNull null
            val title = element.selectFirst("h3")?.text()?.trim()
                ?: element.attr("title").trim()
            if (title.isBlank()) return@mapNotNull null
            val poster = element.selectFirst("img[src]")?.attr("abs:src")
            SAnime.create().apply {
                setUrlWithoutDomain(href)
                this.title = title
                thumbnail_url = poster
            }
        }
        val hasNextPage = document.select("nav[aria-label=Paginación] a[rel=next]").any()
        return AnimesPage(animeList, hasNextPage)
    }

    private class GenreFilter :
        UriPartFilter(
            "Géneros",
            arrayOf(
                Pair("<Seleccionar>", ""),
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

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        ListPreference(screen.context).apply {
            key = PREF_LANGUAGE_KEY
            title = "Idioma preferido"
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
            title = "Calidad preferida"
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
            title = "Servidor preferido"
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
