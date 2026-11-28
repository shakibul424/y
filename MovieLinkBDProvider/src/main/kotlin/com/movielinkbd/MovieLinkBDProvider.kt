package com.movielinkbd

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import com.lagradost.cloudstream3.LoadResponse.Companion.addActors
import com.lagradost.cloudstream3.LoadResponse.Companion.addTrailer
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.net.URLEncoder

/**
 * MovieLinkBD Cloudstream provider
 *
 * Site flow (2026-11):
 *   list/detail page  ->  iframe#mlbdHdFrame src="/p/TOKEN"
 *   /p/TOKEN HTML     ->  window.__PD2 = { master, episodes[], audio, subs, mp4, ... }
 *   HLS master        ->  https://mlbd-hls.fsldownload-worker.workers.dev/m/...
 *   MP4 fallback      ->  https://fsl-cdn.fsldownload-worker.workers.dev/p/...
 *
 * CONFIG: domain rotate hole shudhu nicher list/landing change koro.
 */
class MovieLinkBDProvider : MainAPI() {
    override var name = "MovieLinkBD"
    override val hasMainPage = true
    override var lang = "bn"
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.AsianDrama)

    // ======================= CONFIG =======================
    
    private val mirrors = listOf(
        "https://k4bdkb.movielinkbd.de",
        "https://movielinkbd.de",
        "https://movielinkbd.tv",
        "https://movielinkbd.at",
        "https://movielinkbd.one",
        "https://movielinkbd.shop"
    )
    
    private val landingUrl = "https://movielinkbd.com"
    
    private val landingCtaSelector =
        "a.cta.cta-top, a.cta[href*='movielinkbd']"
    
    private val hardFallback =
        "https://k4bdkb.movielinkbd.de"
    
    // ======================================================

    private var workingUrl: String? = null

    private val ua =
        "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"

    private fun resolveUrl(base: String, path: String): String? = runCatching {
        URI(base).resolve(path.replace("\\/", "/").replace("&amp;", "&")).toString()
    }.getOrNull()

            
        
    private suspend fun getBase(): String {
    
        when (MovieLinkBDSettings.mode) {
    
            1 -> {
                val cached = workingUrl
                    ?: MovieLinkBDSettings.cachedBase
    
                if (!cached.isNullOrBlank()) {
                    if (quickOk(cached)) {
                        workingUrl = cached
                        return cached
                    }
    
                    workingUrl = null
                    MovieLinkBDSettings.clearBase()
                }
    
                for (mirror in mirrors) {
                    val found = probe(mirror)
                    if (found != null) {
                        workingUrl = found
                        MovieLinkBDSettings.saveBase(found)
                        return found
                    }
                }
    
                val landing = fetchFromLanding()
                if (landing != null) {
                    workingUrl = landing
                    MovieLinkBDSettings.saveBase(landing)
                    return landing
                }
    
                workingUrl = landingUrl
                return landingUrl
            }
    
            2 -> {
                for (mirror in mirrors) {
                    val found = probe(mirror)
                    if (found != null) {
                        workingUrl = found
                        return found
                    }
                }
    
                val landing = fetchFromLanding()
                if (landing != null) {
                    workingUrl = landing
                    return landing
                }
    
                workingUrl = landingUrl
                return landingUrl
            }
    
            3 -> {
                val landing = fetchFromLanding() ?: landingUrl
                workingUrl = landing
                return landing
            }
        }
    
        return landingUrl
    }



    private suspend fun quickOk(url: String): Boolean = runCatching {
        app.get(url, timeout = 10, headers = mapOf("User-Agent" to ua)).isSuccessful
    }.getOrDefault(false)

    private suspend fun probe(url: String): String? = runCatching {
        val res = app.get(url, timeout = 12, headers = mapOf("User-Agent" to ua))
        if (!res.isSuccessful) return@runCatching null
        val loc = res.document.location().trimEnd('/')
        when {
            loc.startsWith("http") -> loc
            else -> url.trimEnd('/')
        }
    }.getOrNull()

    private suspend fun fetchFromLanding(): String? = runCatching {
        val doc = app.get(landingUrl, timeout = 15, headers = mapOf("User-Agent" to ua)).document
        val href = doc.select(landingCtaSelector)
            .mapNotNull { it.attr("href")?.trim()?.takeIf { h -> h.startsWith("http") } }
            .firstOrNull() ?: return@runCatching null
        val uri = URI(href)
        if (uri.scheme !in listOf("http", "https") || uri.host.isNullOrBlank()) return@runCatching null
        href.trimEnd('/')
    }.getOrNull()

    override val mainPage = mainPageOf(
        "/" to "Recently Updated",
        "/type/movies" to "Movies",
        "/type/series" to "Web Series",
        "/drama" to "Drama",
        "/language/bangla" to "Bangla",
        "/language/bangla-dubbed" to "Bangla Dubbed",
        "/language/hindi" to "Hindi",
        "/language/hindi-dubbed" to "Hindi Dubbed",
        "/language/english" to "English",
        "/language/dual-audio" to "Dual Audio",
        "/genre/action" to "Action",
        "/genre/horror" to "Horror",
        "/genre/romance" to "Romance",
        "/genre/thriller" to "Thriller",
        "/ongoing" to "Ongoing",
        "/adult18plus" to "18+ Adult",
        "/anime" to "Anime"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val base = getBase()
        val path = request.data
        val url = if (page <= 1) "$base$path"
        else "$base$path${if ('?' in path) "&" else "?"}page=$page"
        val doc = app.get(url, headers = mapOf("User-Agent" to ua)).document
        val items = parseCardList(doc)
        return newHomePageResponse(
            list = HomePageList(name = request.name, list = items, isHorizontalImages = false),
            hasNext = items.isNotEmpty()
        )
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val encoded = URLEncoder.encode(query.trim(), "UTF-8")
        if (encoded.isBlank()) return emptyList()
        val bases = (listOfNotNull(workingUrl) + mirrors).distinct()
        val routes = listOf(
            { b: String -> "$b/search?q=$encoded" },
            { b: String -> "$b/search?query=$encoded" },
            { b: String -> "$b/?s=$encoded" }
        )
        for (base in bases) {
            for (route in routes) {
                try {
                    val response = app.get(
                        route(base),
                        referer = "$base/",
                        headers = mapOf("User-Agent" to ua)
                    )
                    if (!response.isSuccessful) continue
                    val fromJson = parseJsonCards(response.text, base)
                    if (fromJson.isNotEmpty()) {
                        workingUrl = base
                        return fromJson
                    }
                    val fromHtml = parseCardList(response.document)
                    if (fromHtml.isNotEmpty()) {
                        workingUrl = response.document.location()
                            .substringBefore("/search")
                            .substringBefore("/?s=")
                            .trimEnd('/')
                            .ifBlank { base }
                        return fromHtml
                    }
                } catch (_: Exception) {
                }
            }
        }
        return emptyList()
    }

    private fun parseJsonCards(text: String, base: String): List<SearchResponse> {
        val array = try {
            when {
                text.trimStart().startsWith("[") -> JSONArray(text)
                text.trimStart().startsWith("{") -> {
                    val root = JSONObject(text)
                    root.optJSONArray("results")
                        ?: root.optJSONArray("data")
                        ?: root.optJSONArray("items")
                        ?: JSONArray()
                }
                else -> JSONArray()
            }
        } catch (_: Exception) {
            JSONArray()
        }
        return (0 until array.length()).mapNotNull { index ->
            val item = array.optJSONObject(index) ?: return@mapNotNull null
            val title = item.optString("title").trim()
                .ifBlank { item.optString("name").trim() }
                .takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val rawUrl = item.optString("link").ifBlank {
                item.optString("url").ifBlank { item.optString("permalink") }
            }
            val url = resolveUrl(base, rawUrl) ?: return@mapNotNull null
            val image = item.optString("image").ifBlank { item.optString("poster") }
            val poster = image.takeIf { it.startsWith("http") }
            createSearchResponse(title, url, poster)
        }.distinctBy { it.url }
    }

    private fun createSearchResponse(title: String, url: String, poster: String?): SearchResponse {
        val lower = url.lowercase()
        val type = when {
            lower.contains("/series/") || lower.contains("/drama/") -> TvType.TvSeries
            lower.contains("/anime/") -> TvType.Anime
            else -> TvType.Movie
        }
        return if (type == TvType.TvSeries || type == TvType.Anime) {
            newTvSeriesSearchResponse(title, url, type) { this.posterUrl = poster }
        } else {
            newMovieSearchResponse(title, url, type) { this.posterUrl = poster }
        }
    }

    // --- Player config (window.__PD2) ---

    private suspend fun fetchPlayerConfig(pageUrl: String): JSONObject? {
        return try {
            val pageRes = app.get(
                pageUrl,
                headers = mapOf("User-Agent" to ua),
                timeout = 20
            )
            val doc = pageRes.document
            val iframeSrc = doc.selectFirst("iframe#mlbdHdFrame")?.attr("src")
                ?: doc.selectFirst("iframe[src*=\"/p/\"]")?.attr("src")
                ?: return null
            if (iframeSrc.isBlank()) return null

            val playerUrl = resolveUrl(pageUrl, iframeSrc) ?: return null
            val body = app.get(
                playerUrl,
                referer = pageUrl,
                headers = mapOf(
                    "User-Agent" to ua,
                    "Referer" to pageUrl,
                    "Accept" to "text/html,application/xhtml+xml"
                ),
                timeout = 20
            ).text

            val obj = parsePd2(body) ?: return null
            obj.put("_player", playerUrl)
            obj.put("_page", pageUrl)
            obj
        } catch (_: Exception) {
            null
        }
    }

    private fun parsePd2(body: String): JSONObject? {
        val marker = "window.__PD2"
        val mIdx = body.indexOf(marker)
        if (mIdx >= 0) {
            val brace = body.indexOf('{', mIdx)
            if (brace >= 0) {
                extractJsonObject(body, brace)?.let { return it }
            }
        }
        pickConfigObject(body, "\"episodes\":")?.let { return it }
        return pickConfigObject(body, "\"master\":")
    }

    private fun pickConfigObject(body: String, marker: String): JSONObject? {
        var idx = body.indexOf(marker)
        while (idx >= 0) {
            val start = body.lastIndexOf('{', idx)
            if (start >= 0) {
                val obj = extractJsonObject(body, start)
                if (obj != null) {
                    if (!marker.contains("episodes")) return obj
                    if ((obj.optJSONArray("episodes")?.length() ?: 0) > 0) return obj
                    if (obj.has("master")) return obj
                }
            }
            idx = body.indexOf(marker, idx + marker.length)
        }
        return null
    }

    private fun extractJsonObject(body: String, start: Int): JSONObject? {
        var depth = 0
        var end = -1
        for (i in start until body.length) {
            when (body[i]) {
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) {
                        end = i + 1
                        break
                    }
                }
            }
        }
        if (end <= start) return null
        return try {
            JSONObject(body.substring(start, end))
        } catch (_: Exception) {
            null
        }
    }

    private fun absUrl(raw: String?, base: String): String? {
        if (raw.isNullOrBlank()) return null
        return if (raw.startsWith("http")) raw else resolveUrl(base, raw)
    }

    private fun pickMaster(o: JSONObject, base: String): String? {
        return listOf("master", "file", "src", "url")
            .asSequence()
            .mapNotNull { key ->
                val v = o.optString(key)
                if (v.isNotBlank()) absUrl(v, base) else null
            }
            .firstOrNull()
    }

    private fun pickMp4(o: JSONObject, base: String): String? {
        val v = o.optString("mp4")
        return if (v.isNotBlank()) absUrl(v, base) else null
    }

    private fun pagePayload(pageUrl: String): String =
        JSONObject().put("pg", pageUrl).toString()

    private fun epPayload(pageUrl: String, season: Int, number: Int, index: Int = -1): String =
        JSONObject().apply {
            put("pg", pageUrl)
            put("sn", season)
            put("en", number)
            if (index >= 0) put("ei", index)
        }.toString()

    private fun parseEpisodeCards(doc: org.jsoup.nodes.Document, pageUrl: String): List<Episode> {
        val seen = HashSet<String>()
        val out = mutableListOf<Episode>()
        doc.select(".ep-card").forEach { card ->
            val num = card.attr("data-episode-number").toIntOrNull() ?: return@forEach
            val season = card.attr("data-season-number").trim().toIntOrNull() ?: 0
            if (!seen.add("$season:$num")) return@forEach
            val name = card.selectFirst(".mlbd-episode-title")?.text()?.trim()
                ?.takeIf { it.isNotBlank() } ?: "Episode $num"
            out.add(newEpisode(epPayload(pageUrl, season, num)) {
                this.name = name
                this.episode = num
                this.season = season.takeIf { it > 0 }
            })
        }
        return out
    }

    override suspend fun load(url: String): LoadResponse? {
        val base = getBase()
        val fullUrl = if (url.startsWith("http")) url else resolveUrl(base, url) ?: return null
        val doc = app.get(fullUrl, headers = mapOf("User-Agent" to ua)).document

        val title = doc.selectFirst("h1")?.text()?.trim()
            ?: doc.selectFirst(".mlbd-hdwrap-ttl")?.text()?.trim()
            ?: return null
        val poster = doc.selectFirst("meta[property=og:image]")?.attr("content")
            ?: doc.selectFirst("img[src*=poster], .poster img, img.poster")?.attr("src")
        val plot = doc.selectFirst(".storyline, .plot, [class*=story], .mlbd-story")?.text()?.trim()
            ?: doc.select("p").firstOrNull { it.text().length > 80 }?.text()?.trim()
        val year = Regex("""\((\d{4})\)""").find(title)?.groupValues?.get(1)?.toIntOrNull()
            ?: doc.selectFirst(".released")?.text()?.let {
                Regex("""(\d{4})""").find(it)?.groupValues?.get(1)?.toIntOrNull()
            }
        val tags = doc.select("a[href*=/genre/]").map { it.text().trim() }.filter { it.isNotBlank() }
        val actors = doc.select("a[href*=/cast/]").mapNotNull {
            it.text().trim().takeIf { n -> n.isNotBlank() }?.let { n -> Actor(n) }
        }
        val trailer = doc.selectFirst("[data-mlbd-trailer]")?.attr("data-mlbd-trailer")
            ?.let { "https://www.youtube.com/watch?v=$it" }

        val isSeries = fullUrl.contains("/series/") || fullUrl.contains("/drama/") ||
            fullUrl.contains("/anime/") ||
            title.contains("Season", true) || title.contains("Ep ", true)

        val config = fetchPlayerConfig(fullUrl)
        val playerBase = config?.optString("_player").orEmpty()

        if (isSeries) {
            val episodes = mutableListOf<Episode>()
            val epsArr = config?.optJSONArray("episodes")
            if (epsArr != null) {
                for (i in 0 until epsArr.length()) {
                    val ep = epsArr.optJSONObject(i) ?: continue
                    if (pickMaster(ep, playerBase).isNullOrBlank()) continue
                    val epNum = ep.optInt("number", i + 1).takeIf { it > 0 } ?: (i + 1)
                    val label = ep.optString("label").trim().ifBlank { "Episode $epNum" }
                    val season = ep.optInt("season").takeIf { it > 0 } ?: 0
                    episodes.add(newEpisode(epPayload(fullUrl, season, epNum, i)) {
                        this.name = label
                        this.episode = epNum
                        this.season = season.takeIf { it > 0 }
                    })
                }
            }
            if (episodes.isEmpty()) {
                episodes.addAll(parseEpisodeCards(doc, fullUrl))
            }
            if (episodes.isEmpty()) {
                episodes.add(newEpisode(pagePayload(fullUrl)) {
                    name = "Play"
                    episode = 1
                })
            }

            return newTvSeriesLoadResponse(title, fullUrl, TvType.TvSeries, episodes) {
                this.posterUrl = poster
                this.year = year
                this.plot = plot
                this.tags = tags
                addActors(actors)
                addTrailer(trailer)
            }
        }

        return newMovieLoadResponse(title, fullUrl, TvType.Movie, pagePayload(fullUrl)) {
            this.posterUrl = poster
            this.year = year
            this.plot = plot
            this.tags = tags
            addActors(actors)
            addTrailer(trailer)
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val ref = runCatching { JSONObject(data) }.getOrNull()

        if (ref != null && ref.has("pg")) {
            val pageUrl = ref.getString("pg")
            val config = fetchPlayerConfig(pageUrl)
                ?: return fallbackScrape(pageUrl, subtitleCallback, callback)

            val playerBase = config.optString("_player")
            val sn = ref.optInt("sn", 0)
            val en = ref.optInt("en", -1)
            val ei = ref.optInt("ei", -1)
            val eps = config.optJSONArray("episodes")

            if (ei >= 0 && eps != null && ei < eps.length()) {
                val ep = eps.optJSONObject(ei)
                if (ep != null && emitFromObject(ep, playerBase, config, subtitleCallback, callback)) {
                    return true
                }
            }

            if (en > 0 && eps != null) {
                for (i in 0 until eps.length()) {
                    val ep = eps.optJSONObject(i) ?: continue
                    val num = ep.optInt("number", ep.optInt("episode", -1))
                    if (num != en) continue
                    val epSeason = ep.optInt("season", 0)
                    if (sn > 0 && epSeason > 0 && epSeason != sn) continue
                    if (emitFromObject(ep, playerBase, config, subtitleCallback, callback)) {
                        return true
                    }
                }
            }

            if (emitFromObject(config, playerBase, config, subtitleCallback, callback)) {
                return true
            }

            if (eps != null) {
                for (i in 0 until eps.length()) {
                    val ep = eps.optJSONObject(i) ?: continue
                    if (emitFromObject(ep, playerBase, config, subtitleCallback, callback)) {
                        return true
                    }
                }
            }

            return fallbackScrape(pageUrl, subtitleCallback, callback)
        }

        if (data.startsWith("http")) {
            if (data.contains("/m/") || data.contains(".m3u8", true)) {
                emitLink(data, data, "MovieLinkBD", ExtractorLinkType.M3U8, callback)
                return true
            }
            if (data.contains("fsl-cdn") || data.contains(".mp4", true)) {
                emitLink(data, data, "MovieLinkBD MP4", ExtractorLinkType.VIDEO, callback)
                return true
            }
            return loadLinks(pagePayload(data), isCasting, subtitleCallback, callback)
        }

        if (ref != null) {
            val master = ref.optString("m").ifBlank { ref.optString("master") }
            if (master.startsWith("http")) {
                val audios = ref.optJSONArray("a") ?: ref.optJSONArray("audio") ?: JSONArray()
                val subs = ref.optJSONArray("s") ?: ref.optJSONArray("subs") ?: JSONArray()
                emitSubs(subs, subtitleCallback)
                emitLink(master, master, "MovieLinkBD", ExtractorLinkType.M3U8, callback)
                for (i in 0 until audios.length()) {
                    val a = audios.optJSONObject(i) ?: continue
                    val label = a.optString("label").ifBlank {
                        a.optString("language").ifBlank { "Audio ${i + 1}" }
                    }
                    emitLink(master, master, "MovieLinkBD • $label", ExtractorLinkType.M3U8, callback)
                }
                return true
            }
        }

        return false
    }

    private suspend fun emitFromObject(
        o: JSONObject,
        playerBase: String,
        top: JSONObject,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val base = playerBase.ifBlank { top.optString("_player") }
        val master = pickMaster(o, base) ?: pickMaster(top, base)
        val mp4 = pickMp4(o, base) ?: pickMp4(top, base)
        val subs = o.optJSONArray("subs") ?: top.optJSONArray("subs") ?: JSONArray()
        val audios = o.optJSONArray("audio") ?: top.optJSONArray("audio") ?: JSONArray()

        if (master.isNullOrBlank() && mp4.isNullOrBlank()) return false

        emitSubs(subs, subtitleCallback)

        var ok = false
        if (!master.isNullOrBlank()) {
            val ref = base.ifBlank { master }
            if (audios.length() == 0) {
                emitLink(master, ref, "MovieLinkBD", ExtractorLinkType.M3U8, callback)
            } else {
                for (i in 0 until audios.length()) {
                    val a = audios.optJSONObject(i) ?: continue
                    val label = a.optString("label").ifBlank {
                        a.optString("language").ifBlank { "Audio ${i + 1}" }
                    }
                    emitLink(master, ref, "MovieLinkBD • $label", ExtractorLinkType.M3U8, callback)
                }
                emitLink(master, ref, "MovieLinkBD", ExtractorLinkType.M3U8, callback)
            }
            ok = true
        }
        if (!mp4.isNullOrBlank()) {
            emitLink(mp4, base.ifBlank { mp4 }, "MovieLinkBD MP4", ExtractorLinkType.VIDEO, callback)
            ok = true
        }
        return ok
    }

    private fun emitSubs(subs: JSONArray, subtitleCallback: (SubtitleFile) -> Unit) {
        for (i in 0 until subs.length()) {
            val sub = subs.optJSONObject(i) ?: continue
            val url = sub.optString("cast").takeIf { it.startsWith("http") && it.contains(".vtt", true) }
                ?: sub.optString("url").takeIf { it.startsWith("http") && !it.endsWith(".jpg") }
                ?: sub.optString("file").takeIf { it.startsWith("http") }
                ?: sub.optString("src").takeIf { it.startsWith("http") }
                ?: continue
            val lang = sub.optString("language").ifBlank {
                sub.optString("label").ifBlank { sub.optString("lang") }
            }.ifBlank { "Unknown" }
            subtitleCallback.invoke(SubtitleFile(lang, url))
        }
    }

    private suspend fun emitLink(
        url: String,
        referer: String,
        linkName: String,
        type: ExtractorLinkType,
        callback: (ExtractorLink) -> Unit
    ) {
        val origin = runCatching {
            URI(referer).let { "${it.scheme}://${it.authority}" }
        }.getOrNull() ?: hardFallback

        val ref = if (referer.startsWith("http")) referer else hardFallback
        callback.invoke(
            newExtractorLink(source = name, name = linkName, url = url) {
                this.referer = ref
                this.quality = Qualities.Unknown.value
                this.type = type
                this.headers = mapOf(
                    "Referer" to ref,
                    "Origin" to origin,
                    "User-Agent" to ua
                )
            }
        )
    }

    private suspend fun fallbackScrape(
        pageUrl: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        return try {
            val doc = app.get(pageUrl, headers = mapOf("User-Agent" to ua)).document
            val pageBase = doc.location().takeIf { it.startsWith("http") } ?: pageUrl
            val candidates = linkedSetOf<String>()
            doc.select("iframe#mlbdHdFrame, iframe[src*=\"/p/\"]").forEach {
                resolveUrl(pageBase, it.attr("src"))?.let(candidates::add)
            }
            if (candidates.isEmpty()) return false

            var emitted = false
            for (playerUrl in candidates) {
                val body = app.get(
                    playerUrl,
                    referer = pageBase,
                    headers = mapOf("User-Agent" to ua, "Referer" to pageBase)
                ).text
                val cfg = parsePd2(body)
                if (cfg != null) {
                    cfg.put("_player", playerUrl)
                    if (emitFromObject(cfg, playerUrl, cfg, subtitleCallback, callback)) {
                        emitted = true
                        break
                    }
                }
                Regex(
                    """https?://[^\"'\s\\]+(?:/m/[A-Za-z0-9_=-]+|\.m3u8[^\"'\s\\]*)""",
                    RegexOption.IGNORE_CASE
                ).findAll(body.replace("\\/", "/")).forEach {
                    emitLink(it.value, playerUrl, "MovieLinkBD", ExtractorLinkType.M3U8, callback)
                    emitted = true
                }
                Regex(
                    """https?://fsl-cdn[^\"'\s\\]+""",
                    RegexOption.IGNORE_CASE
                ).findAll(body.replace("\\/", "/")).forEach {
                    emitLink(it.value, playerUrl, "MovieLinkBD MP4", ExtractorLinkType.VIDEO, callback)
                    emitted = true
                }
            }
            emitted
        } catch (_: Exception) {
            false
        }
    }

    private fun parseCardList(doc: org.jsoup.nodes.Document): List<SearchResponse> {
        val results = mutableListOf<SearchResponse>()
        val cards = doc.select(
            "a[href*=/movie/], a[href*=/series/], a[href*=/drama/], a[href*=/anime/], " +
                "a[href*=/download18plus/], a[href*=/download/], " +
                "a.movie-card, a.title, .movie-card a, .image-container a"
        ).distinctBy { it.attr("href") }

        for (a in cards) {
            val href = a.attr("href")
            if (href.isBlank() || href == "#" ||
                href.contains("/language/") || href.contains("/genre/") ||
                href.contains("/type/") || href.contains("/page/") ||
                href.contains("/category/") || href.contains("/collection/")
            ) continue

            val img = a.selectFirst("img")
                ?: a.parent()?.selectFirst("img")
                ?: a.closest(".movie-card, .image-container")?.selectFirst("img")

            val title = (img?.attr("alt")?.trim()?.takeIf { it.isNotBlank() }
                ?: img?.attr("title")?.trim()?.takeIf { it.isNotBlank() }
                ?: a.text().trim().takeIf { it.isNotBlank() })
                ?: continue
            if (title.length < 2) continue

            val fullUrl = fixUrl(href)
            val poster = img?.let {
                it.attr("data-src").ifBlank {
                    it.attr("data-lazy-src").ifBlank { it.attr("src") }
                }.takeIf { src ->
                    src.isNotBlank() &&
                        !src.contains("placeholder", true) &&
                        !src.startsWith("data:image") &&
                        (src.contains("/cdn/poster") || src.contains("poster_") ||
                            src.contains("image.tmdb") || src.startsWith("http"))
                }
            }
            results.add(createSearchResponse(title, fullUrl, poster))
        }
        return results.distinctBy { it.url }
    }

    private fun fixUrl(url: String): String {
        if (url.startsWith("http://") || url.startsWith("https://")) return url
        val base = workingUrl ?: hardFallback
        return resolveUrl(base, url) ?: url
    }
}
