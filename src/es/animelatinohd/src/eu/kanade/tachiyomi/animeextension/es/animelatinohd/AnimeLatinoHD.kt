package eu.kanade.tachiyomi.animeextension.es.animelatinohd

import android.annotation.SuppressLint
import android.app.Application
import android.os.Handler
import android.os.Looper
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.preference.PreferenceScreen
import aniyomi.lib.filemoonextractor.FilemoonExtractor
import aniyomi.lib.luluextractor.LuluExtractor
import aniyomi.lib.voeextractor.VoeExtractor
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimeUpdateStrategy
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.source.AniSource
import keiyoushi.source.model.Related
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.addListPreference
import keiyoushi.utils.extractNextJs
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.tryParse
import keiyoushi.utils.useAsJsoup
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jsoup.nodes.Document
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import kotlin.coroutines.resume

@Source
abstract class AnimeLatinoHD :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    override val hasRelatedAnime = true

    private val preferences by getPreferencesLazy()

    // ============================== Popular ===============================
    override suspend fun getPopularAnime(page: Int): AnimesPage = getSearchAnime(page, "", AnimeFilterList())

    // =============================== Latest ===============================
    override suspend fun getLatestUpdates(page: Int): AnimesPage {
        val home = client.get("$baseUrl/").useAsJsoup().extractNextJs<HomeDto> { element ->
            element is JsonObject && (element["episodes"] as? JsonArray)?.firstOrNull()?.let { it is JsonObject && "anime_slug" in it } == true
        } ?: error("No se encontraron episodios recientes")
        val animes = home.episodes.distinctBy { it.animeSlug }.map { it.toSAnime() }
        return AnimesPage(animes, false)
    }

    // =============================== Search ===============================
    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val search = query.trim()
        val language = filters.firstInstanceOrNull<LanguageFilter>()?.toUriPart().orEmpty()
        val url = baseUrl.toHttpUrl().newBuilder().apply {
            // The language listings take no search or filter parameters.
            if (search.isEmpty() && language.isNotEmpty()) {
                addPathSegment(language)
            } else {
                addPathSegment("directorio")
                if (search.isNotEmpty()) addQueryParameter("search", search)
                filters.firstInstanceOrNull<TypeFilter>()?.addTo(this, "type")
                filters.firstInstanceOrNull<StatusFilter>()?.addTo(this, "status")
                filters.firstInstanceOrNull<YearFilter>()?.addTo(this, "year")
                filters.firstInstanceOrNull<GenreFilter>()?.addTo(this, "genre")
            }
            if (page > 1) addQueryParameter("page", page.toString())
        }.build()
        return directoryPage(url)
    }

    private suspend fun directoryPage(url: HttpUrl): AnimesPage {
        val directory = client.get(url).useAsJsoup().extractNextJs<DirectoryDto>()
            ?: error("No se encontró el listado de animes")
        return AnimesPage(directory.data.map { it.toSAnime() }, directory.currentPage < directory.lastPage)
    }

    private fun UriPartFilter.addTo(builder: HttpUrl.Builder, name: String) {
        toUriPart().takeIf(String::isNotEmpty)?.let { builder.addQueryParameter(name, it) }
    }

    override fun getFilterList() = getAnimeLatinoHDFilters()

    // =========================== Anime Details ============================
    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime, episodes)
        val page = animePage(anime)
        return SAnimeUpdate(
            anime = if (fetchDetails) page.anime.toSAnime().apply { url = anime.url } else anime,
            episodes = if (fetchEpisodes) page.episodes.map { it.toSEpisode(page.anime.slug) } else episodes,
        )
    }

    private suspend fun animePage(anime: SAnime): AnimePageDto = client.get(baseUrl + anime.url).useAsJsoup().extractNextJs<AnimePageDto>()
        ?: error("No se encontraron los datos del anime")

    private fun AnimeDto.toSAnime() = SAnime.create().apply {
        title = name
        thumbnail_url = poster?.let { "$IMAGE_URL/w600_and_h900_bestv2$it" }
        genre = genres?.split(",")?.map(String::trim)?.filter(String::isNotEmpty)
            ?.joinToString { slug -> GENRE_NAMES[slug] ?: slug.replace('-', ' ').replaceFirstChar(Char::titlecase) }
            ?.ifEmpty { null }
        this.status = when (this@toSAnime.status) {
            0 -> SAnime.COMPLETED
            1 -> SAnime.ONGOING
            2 -> SAnime.ON_HIATUS
            else -> SAnime.UNKNOWN
        }
        if (type == "Movie" && this@toSAnime.status == 0) update_strategy = AnimeUpdateStrategy.ONLY_FETCH_ONCE
        description = buildString {
            overview?.takeIf(String::isNotBlank)?.let(::append)
            val extras = listOfNotNull(
                nameAlternative?.takeIf(String::isNotBlank)?.let { "Nombres alternativos: $it" },
                type?.let { "Tipo: ${TYPE_NAMES[it] ?: it}" },
                (premiered ?: aired)?.takeIf(String::isNotBlank)?.let { "Estreno: $it" },
                rating?.takeIf(String::isNotBlank)?.let { "Clasificación: $it" },
                voteAverage?.let { "Puntuación: ${"%.1f".format(Locale.ROOT, it)}" },
            )
            if (extras.isNotEmpty()) {
                if (isNotEmpty()) append("\n\n")
                append(extras.joinToString("\n"))
            }
        }.ifEmpty { null }
        initialized = true
    }

    override suspend fun fetchRelatedAnime(anime: SAnime): List<Related> {
        val relations = animePage(anime).relations ?: return emptyList()
        return listOf(
            "Precuela" to relations.prequel,
            "Secuela" to relations.sequel,
            "Relacionados" to relations.related,
        ).filter { it.second.isNotEmpty() }
            .map { (name, animes) -> Related(name, animes.map { it.toSAnime() }) }
    }

    // ============================== Episodes ==============================
    private fun EpisodeDto.toSEpisode(slug: String) = SEpisode.create().apply {
        val numberText = number.toString().removeSuffix(".0")
        url = "/ver/$slug/$numberText"
        name = "Episodio $numberText"
        episode_number = number
        date_upload = dateFormat.tryParse(createdAt?.take(19))
    }

    // ============================ Video Links =============================
    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val doc = client.get(baseUrl + episode.url).useAsJsoup()
        val players = doc.extractNextJs<EpisodePageDto> { element ->
            element is JsonObject && (element["players"] as? JsonArray)?.firstOrNull()?.let {
                it is JsonObject && "bridge_url" in it
            } == true
        }?.players ?: doc.extractPlayersFallback()

        if (players.isEmpty()) error("No se encontraron los servidores")

        val preferredLang = preferences.getString(PREF_LANGUAGE_KEY, PREF_LANGUAGE_DEFAULT)!!
            .removeSurrounding("[", "]")
        val preferredServer = preferences.getString(PREF_SERVER_KEY, PREF_SERVER_DEFAULT)!!
        val filteredPlayers = players.filter { it.language.equals(preferredLang, ignoreCase = true) }
            .ifEmpty { players }

        val hosters = filteredPlayers.map { player ->
            val server = SERVER_NAMES[player.serverName.lowercase()] ?: player.serverName
            Hoster(hosterUrl = player.bridgeUrl, hosterName = "[${player.language}] $server")
        }

        val firstPass = coroutineScope {
            hosters.mapIndexed { index, hoster ->
                async(Dispatchers.IO) {
                    if (index > 0) delay(index * 400L)
                    val server = hoster.hosterName.substringAfter("] ")
                    hoster to runCatching { extractFromBridgeWebView(hoster.hosterUrl, server) }
                        .getOrDefault(emptyList())
                }
            }.awaitAll()
        }

        val resultsByHoster = if (firstPass.any { (_, videos) -> videos.isEmpty() }) {
            coroutineScope {
                firstPass.mapIndexed { index, (hoster, videos) ->
                    async(Dispatchers.IO) {
                        if (videos.isNotEmpty()) {
                            hoster to videos
                        } else {
                            delay(600L + index * 400L)
                            val server = hoster.hosterName.substringAfter("] ")
                            hoster to runCatching { extractFromBridgeWebView(hoster.hosterUrl, server) }
                                .getOrDefault(emptyList())
                        }
                    }
                }.awaitAll()
            }
        } else {
            firstPass
        }

        val validHosters = resultsByHoster
            .filter { (_, videos) -> videos.isNotEmpty() }
            .sortedByDescending { (hoster, _) ->
                hoster.hosterName.substringAfter("] ").equals(preferredServer, ignoreCase = true)
            }

        if (validHosters.isEmpty()) error("No se encontraron videos disponibles")

        validHosters.forEach { (hoster, videos) ->
            resolvedVideosCache[hoster.hosterUrl] = videos
        }

        return validHosters.map { (hoster, _) -> hoster }
    }

    private fun Document.extractPlayersFallback(): List<PlayerDto> {
        val jsonParser = Json { ignoreUnknownKeys = true }
        val scriptData = select("script").joinToString("\n") { it.data() }
        val unescaped = scriptData
            .replace("\\\\", "\\")
            .replace("\\\"", "\"")

        val playersKeyIndex = unescaped.indexOf("\"players\":[")
        if (playersKeyIndex == -1) return emptyList()

        val arrayStart = unescaped.indexOf('[', playersKeyIndex)
        if (arrayStart == -1) return emptyList()

        var depth = 0
        var inString = false
        var escape = false
        var arrayEnd = -1

        for (i in arrayStart until unescaped.length) {
            val c = unescaped[i]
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
                if (c == '[') {
                    depth++
                } else if (c == ']') {
                    depth--
                    if (depth == 0) {
                        arrayEnd = i
                        break
                    }
                }
            }
        }

        if (arrayEnd == -1) return emptyList()
        val rawArray = unescaped.substring(arrayStart, arrayEnd + 1)
        return runCatching {
            jsonParser.decodeFromString<List<PlayerDto>>(rawArray)
        }.getOrDefault(emptyList())
    }

    override fun List<Hoster>.sortHosters(): List<Hoster> {
        val language = preferences.getString(PREF_LANGUAGE_KEY, PREF_LANGUAGE_DEFAULT)!!
        val server = preferences.getString(PREF_SERVER_KEY, PREF_SERVER_DEFAULT)!!
        return sortedWith(
            compareByDescending<Hoster> { it.hosterName.startsWith(language) }
                .thenByDescending { it.hosterName.endsWith(" $server") },
        )
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        val rawVideos = resolvedVideosCache.remove(hoster.hosterUrl) ?: withContext(Dispatchers.IO) {
            val server = hoster.hosterName.substringAfter("] ")
            extractFromBridgeWebView(hoster.hosterUrl, server)
        }
        val qualityNumbers = setOf("1080", "720", "480", "360")
        val preferredQuality = preferences.all.values
            .mapNotNull { it?.toString()?.removeSuffix("p") }
            .firstOrNull { it in qualityNumbers }
            .orEmpty()

        return if (preferredQuality.isNotBlank()) {
            rawVideos.sortedByDescending { video ->
                val labels = video.javaClass.declaredFields.mapNotNull { field ->
                    runCatching {
                        field.isAccessible = true
                        field.get(video)?.toString()
                    }.getOrNull()
                }
                labels.any { it.contains(preferredQuality, ignoreCase = true) }
            }
        } else {
            rawVideos
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun extractFromBridgeWebView(bridgeUrl: String, server: String): List<Video> {
        val context = Injekt.get<Application>()
        val mainHandler = Handler(Looper.getMainLooper())
        var webView: WebView? = null
        var lastEmbedHost = "ahetxy.org"
        var detectedEmbedUrl: String? = null
        var currentPageUrl = bridgeUrl

        val adHosts = listOf(
            "luugy",
            "popads",
            "adsterra",
            "monetag",
            "doubleclick",
            "exoclick",
            "trafficjunky",
            "yandex",
            "google-analytics",
        )

        fun destroyWebViewSafely(target: WebView?) {
            if (target == null) return
            try {
                target.stopLoading()
                target.evaluateJavascript(
                    "document.querySelectorAll('video,audio').forEach(e=>{e.pause();e.muted=true;e.src='';});",
                    null,
                )
                target.loadUrl("about:blank")
                target.onPause()
                target.removeAllViews()
                target.destroy()
            } catch (_: Throwable) {
            }
        }

        val streamUrl = withTimeoutOrNull(25_000L) {
            suspendCancellableCoroutine<String?> { continuation ->
                mainHandler.post {
                    try {
                        var hasLoadedEmbed = false

                        webView = WebView(context).apply {
                            val targetWebView = this
                            layout(0, 0, 1280, 720)
                            android.webkit.CookieManager.getInstance().apply {
                                setAcceptCookie(true)
                                setAcceptThirdPartyCookies(targetWebView, true)
                            }
                            settings.javaScriptEnabled = true
                            settings.domStorageEnabled = true
                            settings.databaseEnabled = true
                            settings.mediaPlaybackRequiresUserGesture = true
                            settings.javaScriptCanOpenWindowsAutomatically = false
                            settings.loadsImagesAutomatically = true
                            settings.blockNetworkImage = false
                            settings.useWideViewPort = true
                            settings.loadWithOverviewMode = true
                            settings.mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                            webChromeClient = android.webkit.WebChromeClient()

                            fun handleDetectedEmbed(rawEmbed: String, runnable: Runnable? = null) {
                                val cleanSrc = rawEmbed.trim('"')
                                if (!cleanSrc.startsWith("http") || cleanSrc.contains("animelatinohd.com")) return
                                if (cleanSrc.contains("/access/")) return
                                detectedEmbedUrl = cleanSrc
                                cleanSrc.toHttpUrlOrNull()?.host?.let { lastEmbedHost = it }

                                if ((server == "VOE" || server == "Lulu") && continuation.isActive) {
                                    runnable?.let { mainHandler.removeCallbacks(it) }
                                    mainHandler.post {
                                        destroyWebViewSafely(webView)
                                        webView = null
                                    }
                                    continuation.resume("EMBED:$cleanSrc")
                                } else if (!hasLoadedEmbed) {
                                    hasLoadedEmbed = true
                                    loadUrl(cleanSrc, mapOf("Referer" to bridgeUrl))
                                }
                            }

                            val tapRunnable = object : Runnable {
                                override fun run() {
                                    if (!continuation.isActive) return
                                    val activeUrl = url.orEmpty()
                                    if (activeUrl.startsWith("http") &&
                                        !activeUrl.contains("animelatinohd.com") &&
                                        !activeUrl.contains("/access/")
                                    ) {
                                        hasLoadedEmbed = true
                                        detectedEmbedUrl = activeUrl
                                        activeUrl.toHttpUrlOrNull()?.host?.let { lastEmbedHost = it }
                                        if ((server == "VOE" || server == "Lulu") && continuation.isActive) {
                                            mainHandler.removeCallbacks(this)
                                            mainHandler.post {
                                                destroyWebViewSafely(webView)
                                                webView = null
                                            }
                                            continuation.resume("EMBED:$activeUrl")
                                            return
                                        }
                                    }

                                    evaluateJavascript(
                                        """
                                        (function() {
                                            document.querySelectorAll('video,audio').forEach(e => {
                                                e.muted = true;
                                                e.volume = 0;
                                                if (e.paused) e.play().catch(function(){});
                                            });
                                            var playBtn = document.querySelector('.jw-display-icon-container, .plyr__control--overlaid, .vjs-big-play-button, button[aria-label*="Play" i], [class*="play"]');
                                            if (playBtn) playBtn.click();
                                            var iframe = document.querySelector('iframe[src]');
                                            if (iframe && iframe.src && !iframe.src.startsWith('about:')) {
                                                return iframe.src;
                                            }
                                            return '';
                                        })();
                                        """.trimIndent(),
                                    ) { result ->
                                        val cleanSrc = result?.trim('"').orEmpty()
                                        if (cleanSrc.isNotEmpty() && (!hasLoadedEmbed || server == "VOE" || server == "Lulu")) {
                                            handleDetectedEmbed(cleanSrc, this)
                                        }
                                    }

                                    val now = android.os.SystemClock.uptimeMillis()
                                    val down = android.view.MotionEvent.obtain(
                                        now,
                                        now,
                                        android.view.MotionEvent.ACTION_DOWN,
                                        640f,
                                        360f,
                                        0,
                                    )
                                    val up = android.view.MotionEvent.obtain(
                                        now,
                                        now + 50,
                                        android.view.MotionEvent.ACTION_UP,
                                        640f,
                                        360f,
                                        0,
                                    )
                                    dispatchTouchEvent(down)
                                    dispatchTouchEvent(up)
                                    down.recycle()
                                    up.recycle()
                                    mainHandler.postDelayed(this, 600L)
                                }
                            }

                            webViewClient = object : WebViewClient() {
                                override fun shouldOverrideUrlLoading(
                                    view: WebView?,
                                    request: WebResourceRequest?,
                                ): Boolean {
                                    val scheme = request?.url?.scheme.orEmpty().lowercase()
                                    val host = request?.url?.host.orEmpty().lowercase()
                                    if (scheme != "http" && scheme != "https") return true
                                    return server != "VOE" && adHosts.any { host.contains(it) }
                                }

                                override fun shouldInterceptRequest(
                                    view: WebView?,
                                    request: WebResourceRequest?,
                                ): WebResourceResponse? {
                                    val reqUrl = request?.url?.toString().orEmpty()
                                    val reqHost = request?.url?.host.orEmpty().lowercase()
                                    val path = request?.url?.path.orEmpty().lowercase()

                                    if (server != "VOE" && adHosts.any { reqHost.contains(it) }) {
                                        return WebResourceResponse(
                                            "text/plain",
                                            "UTF-8",
                                            java.io.ByteArrayInputStream(ByteArray(0)),
                                        )
                                    }

                                    if (reqUrl.contains("/api/videos/") && reqHost.isNotBlank()) {
                                        lastEmbedHost = reqHost.removePrefix("hello.")
                                    }
                                    val isVideoStream = reqUrl.contains(".m3u8") ||
                                        reqUrl.contains("/master.") ||
                                        (path.endsWith(".mp4") && !adHosts.any { reqHost.contains(it) })
                                    if (isVideoStream && continuation.isActive) {
                                        mainHandler.removeCallbacks(tapRunnable)
                                        mainHandler.post {
                                            destroyWebViewSafely(webView)
                                            webView = null
                                        }
                                        continuation.resume(reqUrl)
                                    }
                                    return super.shouldInterceptRequest(view, request)
                                }

                                override fun onPageStarted(
                                    view: WebView?,
                                    url: String?,
                                    favicon: android.graphics.Bitmap?,
                                ) {
                                    super.onPageStarted(view, url, favicon)
                                    view?.evaluateJavascript(
                                        """
                                        (function() {
                                            const origPlay = HTMLMediaElement.prototype.play;
                                            HTMLMediaElement.prototype.play = function() {
                                                this.muted = true;
                                                this.volume = 0;
                                                return origPlay.apply(this, arguments);
                                            };
                                            Object.defineProperty(HTMLMediaElement.prototype, 'muted', {
                                                get: function() { return true; },
                                                set: function() {}
                                            });
                                        })();
                                        """.trimIndent(),
                                        null,
                                    )
                                }

                                override fun onPageFinished(view: WebView?, url: String?) {
                                    super.onPageFinished(view, url)
                                    if (!url.isNullOrBlank()) currentPageUrl = url
                                    view?.evaluateJavascript(
                                        "document.querySelectorAll('video,audio').forEach(e=>{e.muted=true;e.volume=0;});",
                                        null,
                                    )
                                    mainHandler.removeCallbacks(tapRunnable)
                                    mainHandler.postDelayed(tapRunnable, 1_200L)
                                }
                            }

                            loadUrl(
                                bridgeUrl,
                                mapOf("Referer" to "$baseUrl/"),
                            )
                        }
                    } catch (_: Throwable) {
                        if (continuation.isActive) continuation.resume(null)
                    }
                }

                continuation.invokeOnCancellation {
                    mainHandler.post {
                        mainHandler.removeCallbacksAndMessages(null)
                        destroyWebViewSafely(webView)
                        webView = null
                    }
                }
            }
        }

        mainHandler.post {
            mainHandler.removeCallbacksAndMessages(null)
            destroyWebViewSafely(webView)
            webView = null
        }

        if (streamUrl.isNullOrBlank()) {
            val fallbackEmbed = detectedEmbedUrl ?: return emptyList()
            return when (server) {
                "Filemoon" -> filemoonExtractor.videosFromUrl(fallbackEmbed, headers = headers)
                "Lulu" -> luluExtractor.videosFromUrl(fallbackEmbed, bridgeUrl)
                "VOE" -> extractVoeWithAudio(fallbackEmbed, bridgeUrl)
                else -> emptyList()
            }
        }

        if (streamUrl.startsWith("EMBED:")) {
            val embed = streamUrl.removePrefix("EMBED:")
            return when (server) {
                "Lulu" -> luluExtractor.videosFromUrl(embed, bridgeUrl)
                "VOE" -> extractVoeWithAudio(embed, bridgeUrl)
                else -> filemoonExtractor.videosFromUrl(embed, headers = headers)
            }
        }

        if (server == "VOE" && streamUrl.contains(".m3u8")) {
            return emptyList()
        }

        val playHeaders = headers.newBuilder()
            .add("Referer", "https://$lastEmbedHost/")
            .add("Origin", "https://$lastEmbedHost")
            .add("Accept", "*/*")
            .build()

        if (streamUrl.contains(".m3u8") || streamUrl.contains("/master.")) {
            val hlsVideos = runCatching {
                val masterBody = client.get(streamUrl, playHeaders).body.string()
                if (!masterBody.contains("#EXT-X-STREAM-INF")) return@runCatching emptyList()
                val masterHttpUrl = streamUrl.toHttpUrl()
                val variants = mutableListOf<Video>()
                val lines = masterBody.lines()
                for (i in lines.indices) {
                    val line = lines[i].trim()
                    if (line.startsWith("#EXT-X-STREAM-INF")) {
                        val height = Regex("""RESOLUTION=\d+x(\d+)""").find(line)?.groupValues?.get(1)
                        val variantPath = lines.drop(i + 1).firstOrNull {
                            val trimmed = it.trim()
                            trimmed.isNotEmpty() && !trimmed.startsWith("#")
                        }?.trim() ?: continue
                        val variantUrl = masterHttpUrl.resolve(variantPath)?.toString() ?: variantPath
                        val label = if (height != null) "$server - ${height}p" else "$server - Auto"
                        variants.add(Video(variantUrl, label, variantUrl, headers = playHeaders))
                    }
                }
                variants.distinctBy { it.videoUrl }
            }.getOrDefault(emptyList())
            if (hlsVideos.isNotEmpty()) return hlsVideos
        }

        return listOf(Video(streamUrl, "$server - Auto", streamUrl, headers = playHeaders))
    }

    private suspend fun extractVoeWithAudio(embed: String, bridgeUrl: String): List<Video> {
        val webCookies = android.webkit.CookieManager.getInstance().getCookie(embed).orEmpty()
        val voeHeaders = headers.newBuilder()
            .apply { if (webCookies.isNotBlank()) add("Cookie", webCookies) }
            .add("Referer", bridgeUrl)
            .build()
        val localVoe = VoeExtractor(client, voeHeaders)
        val videos = localVoe.videosFromUrl(embed).ifEmpty {
            kotlinx.coroutines.delay(1_500L)
            localVoe.videosFromUrl(embed)
        }
        return videos.filter { !it.videoUrl.contains(".m3u8") }
    }

    private val filemoonExtractor by lazy { FilemoonExtractor(client) }
    private val luluExtractor by lazy { LuluExtractor(client, headers) }
    private val voeExtractor by lazy { VoeExtractor(client, headers) }
    private val resolvedVideosCache = java.util.concurrent.ConcurrentHashMap<String, List<Video>>()
    private val webViewMutex = Mutex()

    // ============================= Preferences ============================
    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        screen.addListPreference(
            key = PREF_LANGUAGE_KEY,
            default = PREF_LANGUAGE_DEFAULT,
            title = "Idioma preferido",
            summary = "%s",
            entries = LANGUAGE_NAMES,
            entryValues = LANGUAGE_VALUES,
        )
        screen.addListPreference(
            key = PREF_SERVER_KEY,
            default = PREF_SERVER_DEFAULT,
            title = "Servidor preferido",
            summary = "%s",
            entries = SERVERS,
            entryValues = SERVERS,
        )
        screen.addListPreference(
            key = PREF_QUALITY_KEY,
            default = PREF_QUALITY_DEFAULT,
            title = "Calidad preferida",
            summary = "%s",
            entries = QUALITIES.map { "${it}p" },
            entryValues = QUALITIES,
        )
    }

    companion object {
        private val dateFormat = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.ROOT).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }

        private val QUALITY_REGEX = Regex("""(\d+)p""")

        private val GENRE_NAMES = GENRES.associate { (name, slug) -> slug to name }

        private val TYPE_NAMES = mapOf(
            "TV" to "Serie",
            "Movie" to "Película",
            "Special" to "Especial",
            "OVA" to "OVA",
            "ONA" to "ONA",
        )

        // The site names its players after Greek letters, each always backed by the same host.
        private val SERVER_NAMES = mapOf(
            "delta" to "Filemoon",
            "epsilon" to "Lulu",
            "gamma" to "VOE",
        )

        private val SERVERS = listOf("Filemoon", "Lulu", "VOE")
        private val QUALITIES = listOf("1080", "720", "480", "360")
        private val LANGUAGE_NAMES = listOf("Latino", "Subtitulado", "Castellano")
        private val LANGUAGE_VALUES = listOf("[LAT]", "[SUB]", "[ESP]")

        private const val PREF_LANGUAGE_KEY = "preferred_language"
        private const val PREF_LANGUAGE_DEFAULT = "[LAT]"
        private const val PREF_SERVER_KEY = "preferred_hoster"
        private const val PREF_SERVER_DEFAULT = "Filemoon"
        private const val PREF_QUALITY_KEY = "preferred_quality"
        private const val PREF_QUALITY_DEFAULT = "1080"
    }
}
