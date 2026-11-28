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
 * MovieLinkBD – Cloudstream provider
 *
 * === QUICK CONFIG (সাইট ডোমেইন বদলালে শুধু এখানে ছোঁও) ===
 * 1) PRIMARY_MIRRORS  → বর্তমানে কাজ করা হোস্টগুলো (প্রথমে যেটা সবচেয়ে স্টেবল)
 * 2) LANDING_URL      → movielinkbd.com টাইপের গেটওয়ে; সেখান থেকে নতুন লিংক নেয়
 * 3) LANDING_CTA_SEL  → CTA লিংকের CSS selector
 *
 * Player path এখনো: পেজ → iframe#mlbdHdFrame src="/p/TOKEN" → পেজের ভিতরে JSON
 * (master / episodes[] / audio / subs)
 */
class MovieLinkBDProvider : MainAPI() {
    override var name = "MovieLinkBD"
    override val hasMainPage = true
    override var lang = "bn"
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.AsianDrama)

    // ───────────────────────── CONFIG ─────────────────────────
    private val primaryMirrors = listOf(
        "https://k4bdkb.movielinkbd.de",
        "https://movielinkbd.de"
    )
    /** পুরনো / ব্যাকআপ – 403 হলে স্কিপ হবে */
    private val fallbackMirrors = listOf(
        "https://movielinkbd.tv",
        "https://movielinkbd.at",
        "https://movielinkbd.one",
        "https://movielinkbd.shop"
    )
    private val landingUrl = "https://movielinkbd.com"
    private val landingCtaSelector = "a.cta.cta-top, a.cta[href*='movielinkbd']"
    // ─────────────────────────────────────────────────────────

    private val mirrors: List<String> get() = (primaryMirrors + fallbackMirrors).distinct()
    private var workingUrl: String? = null

    private val defaultUa =
        "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"

    private fun resolveUrl(base: String, path: String): String? = runCatching {
        URI(base).resolve(path.replace("\\/", "/").replace("&amp;", "&")).toString()
    }.getOrNull()

    private suspend fun getBase(): String {
        workingUrl?.let { cached ->
            if (isAlive(cached)) return cached
            workingUrl = null
        }

        // 1) primary mirrors first
        for (mirror in primaryMirrors) {
            aliveUrl(mirror)?.let {
                workingUrl = it
                return it
            }
        }

        // 2) landing page (most reliable when they rotate subdomain)
        fetchNewUrlFromLanding()?.let {
            workingUrl = it
            return it
        }

        // 3) remaining fallbacks
        for (mirror in fallbackMirrors) {
            aliveUrl(mirror)?.let {
                workingUrl = it
                return it
            }
        }

        throw IllegalStateException("Unable to find a working MovieLinkBD mirror")
    }

    private suspend fun isAlive(url: String): Boolean = runCatching {
        app.get(url, timeout = 12).isSuccessful
    }.getOrDefault(false)

    private suspend fun aliveUrl(url: String): String? = runCatching {
        val response = app.get(url, timeout = 12)
        if (!response.isSuccessful) return@runCatching null
        val loc = response.document.location().trimEnd('/')
        when {
            loc.startsWith("http") -> loc
            else -> url.trimEnd('/')
        }.takeIf { isAlive(it) || it == url.trimEnd('/') }
    }.getOrNull()

    private suspend fun fetchNewUrlFromLanding(): String? = runCatching {
        val doc = app.get(landingUrl, timeout = 15).document
        val href = doc.select(landingCtaSelector)
            .mapNotNull { it.attr("href")?.trim()?.takeIf { h -> h.startsWith("http") } }
            .firstOrNull()
            ?: return@runCatching null

        val uri = URI(href)
        if (uri.scheme !in listOf("http", "https") || uri.host.isNullOrBlank()) {
            return@runCatching null
        }
        val clean = href.trimEnd('/')
        clean.takeIf { isAlive(it) }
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
        val url = if (page <= 1) {
            "$base$path"
        } else {
            "$base$path${if ('?' in path) "&" else "?"}page=$page"
        }
        val doc = app.get(url).document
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
            { base: String -> "$base/search?q=$encoded" },
            { base: String -> "$base/search?query=$encoded" },
            { base: String -> "$base/?s=$encoded" }
        )
        for (base in bases) {
            for (route in routes) {
                try {
                    val response = app.get(route(base), referer = "$base/")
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
            lower.contains("/download18plus/") || lower.contains("/adult") -> TvType.Movie
            else -> TvType.Movie
        }
        return if (type == TvType.TvSeries || type == TvType.Anime) {
            newTvSeriesSearchResponse(title, url, type) { this.posterUrl = poster }
        } else {
            newMovieSearchResponse(title, url, type) { this.posterUrl = poster }
        }
    }

    private data class EpPick(val master: String, val audio: JSONArray, val subs: JSONArray)

    /**
     * Player iframe (/p/TOKEN) এর ভিতরের JSON config।
     * একাধিক "episodes" থাকলে যেটাতে non-empty episodes আছে সেটা নেয়।
     * ফলাফলে "_player" key এ player URL রাখে (relative resolve এর জন্য)।
     */
    private suspend fun fetchPlayerConfig(pageUrl: String): JSONObject? {
        return try {
            val doc = app.get(pageUrl).document
            val iframeSrc = doc.selectFirst("iframe#mlbdHdFrame, iframe[src*=\"/p/\"]")
                ?.attr("src")?.takeIf { it.isNotBlank() } ?: return null
            val playerUrl = resolveUrl(pageUrl, iframeSrc) ?: return null
            val body = app.get(playerUrl, referer = pageUrl).text

            val best = pickConfigObject(body, "\"episodes\":")
                ?: pickConfigObject(body, "\"master\":")
            best?.put("_player", playerUrl)
            best
        } catch (_: Exception) {
            null
        }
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

    /** master / file / src / url; relative হলে player base দিয়ে resolve */
    private fun pickMaster(o: JSONObject, base: String): String? {
        val raw = listOf("master", "file", "src", "url")
            .asSequence()
            .map { o.optString(it) }
            .firstOrNull { it.isNotBlank() } ?: return null
        return if (raw.startsWith("http")) raw else resolveUrl(base, raw)
    }

    private fun findEpisode(config: JSONObject?, season: Int, number: Int): EpPick? {
        val cfg = config ?: return null
        val eps = cfg.optJSONArray("episodes") ?: return null
        val base = cfg.optString("_player")
        for (i in 0 until eps.length()) {
            val ep = eps.optJSONObject(i) ?: continue
            val epNum = ep.optInt("number", ep.optInt("episode", i + 1))
            if (epNum != number) continue
            // season ফাঁকা / 0 হলে নম্বর ম্যাচই যথেষ্ট
            val epSeason = ep.optInt("season", 0)
            if (season > 0 && epSeason > 0 && epSeason != season) continue
            val master = pickMaster(ep, base) ?: continue
            return EpPick(
                master,
                ep.optJSONArray("audio") ?: JSONArray(),
                ep.optJSONArray("subs") ?: JSONArray()
            )
        }
        return null
    }

    /** DOM .ep-card → data-season-number / data-episode-number */
    private fun parseEpisodeCards(doc: org.jsoup.nodes.Document, pageUrl: String): List<Episode> {
        val seen = HashSet<String>()
        val out = mutableListOf<Episode>()
        doc.select(".ep-card").forEach { card ->
            val num = card.attr("data-episode-number").toIntOrNull() ?: return@forEach
            val seasonRaw = card.attr("data-season-number").trim()
            val season = seasonRaw.toIntOrNull() ?: 0
            if (!seen.add("$season:$num")) return@forEach
            val name = card.selectFirst(".mlbd-episode-title")?.text()?.trim()
                ?.takeIf { it.isNotBlank() } ?: "Episode $num"
            val payload = JSONObject().apply {
                put("pg", pageUrl)
                put("sn", season)
                put("en", num)
            }.toString()
            out.add(newEpisode(payload) {
                this.name = name
                this.episode = num
                this.season = season.takeIf { it > 0 }
            })
        }
        return out
    }

    private fun buildPayload(master: String, audio: JSONArray?, subs: JSONArray?): String {
        return JSONObject().apply {
            put("m", master)
            put("a", audio ?: JSONArray())
            put("s", subs ?: JSONArray())
        }.toString()
    }

    private fun parsePayload(data: String): Triple<String, JSONArray, JSONArray> {
        return try {
            if (data.trimStart().startsWith("{")) {
                val obj = JSONObject(data)
                val master = obj.optString("m").ifBlank { obj.optString("master") }
                Triple(
                    master,
                    obj.optJSONArray("a") ?: obj.optJSONArray("audio") ?: JSONArray(),
                    obj.optJSONArray("s") ?: obj.optJSONArray("subs") ?: JSONArray()
                )
            } else {
                Triple(data, JSONArray(), JSONArray())
            }
        } catch (_: Exception) {
            Triple(data, JSONArray(), JSONArray())
        }
    }

    override suspend fun load(url: String): LoadResponse? {
        val base = getBase()
        val fullUrl = if (url.startsWith("http")) url else resolveUrl(base, url) ?: return null
        val doc = app.get(fullUrl).document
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
            title.contains("S0", true) || title.contains("Season", true) || title.contains("Ep ", true)

        val config = fetchPlayerConfig(fullUrl)

        if (isSeries) {
            val episodes = mutableListOf<Episode>()
            val epsArr = config?.optJSONArray("episodes")
            val playerBase = config?.optString("_player").orEmpty()
            if (epsArr != null) {
                for (i in 0 until epsArr.length()) {
                    val ep = epsArr.optJSONObject(i) ?: continue
                    val master = pickMaster(ep, playerBase) ?: continue
                    val epNum = ep.optInt("number", i + 1).takeIf { it > 0 }
                    val label = ep.optString("label").trim()
                        .ifBlank { "Episode ${epNum ?: (i + 1)}" }
                    val season = ep.optInt("season").takeIf { it > 0 }
                    val payload = buildPayload(
                        master,
                        ep.optJSONArray("audio"),
                        ep.optJSONArray("subs")
                    )
                    episodes.add(newEpisode(payload) {
                        this.name = label
                        this.episode = epNum
                        this.season = season
                    })
                }
            }

            if (episodes.isEmpty()) {
                episodes.addAll(parseEpisodeCards(doc, fullUrl))
            }

            if (episodes.isEmpty()) {
                val master = config?.optString("master")?.takeIf { it.startsWith("http") } ?: fullUrl
                val payload = buildPayload(
                    master,
                    config?.optJSONArray("audio"),
                    config?.optJSONArray("subs")
                )
                episodes.add(newEpisode(payload) {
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
        } else {
            val master = config?.optString("master")?.takeIf { it.startsWith("http") } ?: fullUrl
            val payload = buildPayload(
                master,
                config?.optJSONArray("audio"),
                config?.optJSONArray("subs")
            )
            return newMovieLoadResponse(title, fullUrl, TvType.Movie, payload) {
                this.posterUrl = poster
                this.year = year
                this.plot = plot
                this.tags = tags
                addActors(actors)
                addTrailer(trailer)
            }
        }
    }

    private fun streamUrls(text: String, base: String): List<String> {
        val normalized = text.replace("\\/", "/").replace("\\u002F", "/", ignoreCase = true)
            .replace("&amp;", "&")
        val found = linkedSetOf<String>()
        val keyed = Regex(
            """(?is)[\"']?(?:master|file|src|source|url)[\"']?\s*[:=]\s*[\"']([^\"'<>\s]+)[\"']"""
        )
        keyed.findAll(normalized).forEach { match ->
            val value = match.groupValues[1]
            if (value.contains(".m3u8", true) ||
                Regex("/m/[A-Za-z0-9_-]+", RegexOption.IGNORE_CASE).containsMatchIn(value)
            ) {
                resolveUrl(base, value)?.takeIf { it.startsWith("http") }?.let(found::add)
            }
        }
        Regex(
            """https?://[^\"'<>\s\\]+(?:\.m3u8(?:\?[^\"'<>\s\\]*)?|/m/[A-Za-z0-9_=-]+)""",
            RegexOption.IGNORE_CASE
        ).findAll(normalized).forEach { found.add(it.value) }
        return found.toList()
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        // DOM episode payload: {"pg": page, "sn": season, "en": number}
        val ref = runCatching { JSONObject(data) }.getOrNull()
        if (ref != null && ref.has("pg")) {
            val config = fetchPlayerConfig(ref.getString("pg"))
            val pick = findEpisode(config, ref.optInt("sn"), ref.optInt("en"))
            if (pick != null) {
                emitMedia(pick.master, pick.audio, pick.subs, subtitleCallback, callback)
                return true
            }
            val top = config?.optString("master")?.takeIf { it.startsWith("http") } ?: return false
            emitMedia(
                top,
                config.optJSONArray("audio") ?: JSONArray(),
                config.optJSONArray("subs") ?: JSONArray(),
                subtitleCallback,
                callback
            )
            return true
        }

        val (master, audios, subs) = parsePayload(data)

        // ১) Payload এ সরাসরি HLS master
        if (master.startsWith("http") &&
            (master.contains("/m/") || master.contains(".m3u8", true))
        ) {
            emitMedia(master, audios, subs, subtitleCallback, callback)
            return true
        }

        // ২) পেজ থেকে player config
        val base = getBase()
        val pageUrl = when {
            master.startsWith("http") &&
                !master.contains("/m/") &&
                !master.contains(".m3u8", true) -> master
            data.startsWith("http") -> data
            else -> resolveUrl(base, data) ?: return false
        }
        val doc = app.get(pageUrl).document
        val pageBase = doc.location().takeIf { it.startsWith("http") } ?: pageUrl

        val config = fetchPlayerConfig(pageUrl)
        if (config != null) {
            val cfgMaster = config.optString("master").takeIf { it.startsWith("http") }
            val cfgAudio = config.optJSONArray("audio") ?: JSONArray()
            val cfgSubs = config.optJSONArray("subs") ?: JSONArray()
            if (!cfgMaster.isNullOrBlank()) {
                emitMedia(cfgMaster, cfgAudio, cfgSubs, subtitleCallback, callback)
                return true
            }
            // series: episodes[0] fallback
            val eps = config.optJSONArray("episodes")
            if (eps != null && eps.length() > 0) {
                val ep0 = eps.optJSONObject(0)
                val m = ep0?.let { pickMaster(it, config.optString("_player")) }
                if (!m.isNullOrBlank()) {
                    emitMedia(
                        m,
                        ep0.optJSONArray("audio") ?: cfgAudio,
                        ep0.optJSONArray("subs") ?: cfgSubs,
                        subtitleCallback,
                        callback
                    )
                    return true
                }
            }
        }

        // ৩) Fallback scraper
        val candidates = linkedSetOf<String>()
        doc.select("a[href*=/getWatch/], [href*=/getWatch/]").forEach { el ->
            resolveUrl(pageBase, el.attr("href"))?.let(candidates::add)
        }
        doc.select("iframe, source, video, a[href], [data-src], [data-url]").forEach { el ->
            val value = listOf("src", "data-src", "data-url", "href").asSequence()
                .map { el.attr(it) }.firstOrNull { it.isNotBlank() } ?: return@forEach
            if (el.tagName() == "iframe" ||
                value.contains("/getWatch/", true) ||
                value.contains("/p/", true)
            ) {
                resolveUrl(pageBase, value)?.let(candidates::add)
            }
        }
        if (candidates.isEmpty()) return false

        val visited = mutableSetOf<String>()
        val queue = ArrayDeque(candidates)
        var emitted = false
        while (queue.isNotEmpty() && visited.size < 8) {
            val playerUrl = queue.removeFirst()
            if (!visited.add(playerUrl)) continue
            try {
                val response = app.get(playerUrl, referer = pageBase)
                val body = response.text
                val finalUrl = response.document.location().takeIf { it.startsWith("http") } ?: playerUrl
                val mediaUrls = streamUrls(body, finalUrl)
                val directUrls = if (finalUrl.contains(".m3u8", true)) mediaUrls + finalUrl else mediaUrls
                for (media in directUrls.distinct()) {
                    emitLink(media, finalUrl, "MovieLinkBD", callback)
                    emitted = true
                }
                if (emitted) continue
                response.document.select("iframe[src], video[src], source[src], a[href]").forEach { el ->
                    val next = el.attr("src").ifBlank { el.attr("href") }
                    if (next.isNotBlank() &&
                        (next.contains("/p/") || next.contains("/getWatch/") ||
                            next.contains("player", true) || next.contains(".m3u8", true))
                    ) {
                        resolveUrl(finalUrl, next)?.takeIf { it !in visited }?.let(queue::addLast)
                    }
                }
                for (script in response.document.select("script")) {
                    for (media in streamUrls(script.data() + script.html(), finalUrl)) {
                        emitLink(media, finalUrl, "MovieLinkBD", callback)
                        emitted = true
                    }
                }
            } catch (_: Exception) {
            }
        }
        return emitted
    }

    private suspend fun emitMedia(
        master: String,
        audios: JSONArray,
        subs: JSONArray,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        for (i in 0 until subs.length()) {
            val sub = subs.optJSONObject(i) ?: continue
            val url = sub.optString("url")
                .ifBlank { sub.optString("file") }
                .ifBlank { sub.optString("src") }
            if (!url.startsWith("http")) continue
            val lang = sub.optString("language").ifBlank {
                sub.optString("label").ifBlank { sub.optString("lang") }
            }.ifBlank { "Unknown" }
            subtitleCallback.invoke(SubtitleFile(lang, url))
        }

        if (audios.length() == 0) {
            emitLink(master, master, "MovieLinkBD", callback)
        } else {
            for (i in 0 until audios.length()) {
                val a = audios.optJSONObject(i) ?: continue
                val label = a.optString("label").ifBlank {
                    a.optString("language").ifBlank { "Audio ${i + 1}" }
                }
                emitLink(master, master, "MovieLinkBD • $label", callback)
            }
            emitLink(master, master, "MovieLinkBD", callback)
        }
    }

    private suspend fun emitLink(
        url: String,
        referer: String,
        linkName: String,
        callback: (ExtractorLink) -> Unit
    ) {
        val origin = runCatching {
            URI(referer).let { "${it.scheme}://${it.authority}" }
        }.getOrNull() ?: referer

        // Worker ইচ্ছাকৃতভাবে Content-Type: image/jpeg দেয়; type=M3U8 দিয়ে ফোর্স করি
        callback.invoke(
            newExtractorLink(source = name, name = linkName, url = url) {
                this.referer = referer
                this.quality = Qualities.Unknown.value
                this.type = ExtractorLinkType.M3U8
                this.headers = mapOf(
                    "Referer" to referer,
                    "Origin" to origin,
                    "User-Agent" to defaultUa
                )
            }
        )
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
                        (src.contains("/cdn/poster") || src.contains("poster_") || src.startsWith("http"))
                }
            }

            results.add(createSearchResponse(title, fullUrl, poster))
        }
        return results.distinctBy { it.url }
    }

    private fun fixUrl(url: String): String {
        if (url.startsWith("http://") || url.startsWith("https://")) return url
        val base = workingUrl ?: return url
        return resolveUrl(base, url) ?: url
    }
}
