package com.mehmetalin.sezonlukdizi

import android.util.Base64
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import org.json.JSONObject
import org.jsoup.nodes.Element
import org.jsoup.nodes.Document
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

class SezonlukDiziProvider : MainAPI() {
    override var mainUrl = "https://sezonlukdizi.cc"
    override var name = "SezonlukDizi"
    override var lang = "tr"
    override val hasMainPage = true
    override val hasChromecastSupport = true
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.TvSeries)

    override val mainPage = mainPageOf(
        "$mainUrl/diziler.asp?siralama_tipi=id&s=" to "Son Eklenenler",
        "$mainUrl/diziler.asp?kat=1&s=" to "Yabancı Diziler",
        "$mainUrl/diziler.asp?kat=2&s=" to "Yerli Diziler",
        "$mainUrl/diziler.asp?kat=3&s=" to "Asya Dizileri",
        "$mainUrl/diziler.asp?kat=4&s=" to "Animasyonlar",
        "$mainUrl/diziler.asp?kat=5&s=" to "Animeler",
        "$mainUrl/diziler.asp?kat=6&s=" to "Belgeseller"
    )

    private fun headers(referer: String = "$mainUrl/") = mapOf(
        "Referer" to referer,
        "Origin" to mainUrl,
        "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/120.0.0.0 Safari/537.36",
        "Accept-Language" to "tr-TR,tr;q=0.9,en;q=0.8"
    )
    private val seasonRegex = Regex("""(\d+)\.?\s*Sezon""", RegexOption.IGNORE_CASE)
    private val episodeRegex = Regex("""(\d+)\.?\s*Bölüm""", RegexOption.IGNORE_CASE)
    private val slugRegex = Regex("""/(\d+)-sezon-(\d+)-bolum""", RegexOption.IGNORE_CASE)

    private fun Element.toSeriesResult(): SearchResponse? {
        val title = selectFirst("div.description")?.text()?.trim()
            ?: attr("title").trim().takeIf { it.isNotBlank() } ?: return null
        val href = fixUrlNull(attr("href")) ?: return null
        val poster = fixUrlNull(selectFirst("img")?.let {
            it.attr("data-src").ifBlank { it.attr("src") }
        })
        return newTvSeriesSearchResponse(title, href, TvType.TvSeries) { posterUrl = poster }
    }

    private fun collectSeries(document: Document): List<SearchResponse> =
        document.select("div.afis a[href*='/diziler/']").mapNotNull { it.toSeriesResult() }
            .distinctBy { it.url }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val document = app.get(request.data + page, headers = headers()).document
        return newHomePageResponse(request.name, collectSeries(document), false)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val response = app.post("$mainUrl/ajax/arama.asp",
            headers = headers().plus("X-Requested-With" to "XMLHttpRequest"),
            data = mapOf("q" to query))
        val output = mutableListOf<SearchResponse>()
        runCatching {
            val groups = JSONObject(response.text).optJSONObject("results") ?: JSONObject()
            val keys = groups.keys()
            while (keys.hasNext()) {
                val group = groups.optJSONObject(keys.next()) ?: continue
                val rows = group.optJSONArray("results") ?: continue
                for (i in 0 until rows.length()) {
                    val item = rows.optJSONObject(i) ?: continue
                    val href = item.optString("url")
                    val title = item.optString("title")
                        .replace(Regex("""\s*\((?:19|20)\d{2}\)\s*$"""), "").trim()
                    if (href.contains("/diziler/") && title.isNotBlank()) {
                        output.add(newTvSeriesSearchResponse(title, fixUrl(href), TvType.TvSeries) {
                            posterUrl = fixUrlNull(item.optString("image"))
                        })
                    }
                }
            }
        }
        if (output.isNotEmpty()) return output.distinctBy { it.url }
        val document = app.get("$mainUrl/diziler.asp?adi=" +
            java.net.URLEncoder.encode(query, "UTF-8"), headers = headers()).document
        return collectSeries(document)
    }

    private fun episodeListUrl(seriesUrl: String): String =
        "$mainUrl/bolumler/" + seriesUrl.substringAfterLast("/")

    override suspend fun load(url: String): LoadResponse {
        val isEpisode = slugRegex.containsMatchIn(url)
        val requested = app.get(url, headers = headers()).document
        val seriesUrl = if (isEpisode) {
            requested.selectFirst("a[href*='/diziler/']")?.let { fixUrl(it.attr("href")) }
                ?: run {
                    val pathSlug = url.substringAfter("$mainUrl/").substringBefore("/")
                    val marker = Regex("""-\d+-sezon-""").find(pathSlug)?.range?.first
                    val slug = marker?.let { pathSlug.substring(0, it) } ?: pathSlug
                    "$mainUrl/diziler/$slug.html"
                }
        } else url
        val document = if (isEpisode) app.get(seriesUrl, headers = headers(url)).document else requested
        val headingDoc = if (isEpisode) requested else document
        val seriesTitle = document.selectFirst("div.header, h1, h2")?.text()?.trim()
            ?: document.selectFirst("meta[property=og:title]")?.attr("content")?.trim()
            ?: document.title().substringBefore("|").trim()
        val episodeHeading = headingDoc.selectFirst("h1, h2")?.text()?.trim().orEmpty()
        val poster = fixUrlNull(
            document.selectFirst("div.image img")?.let { it.attr("data-src").ifBlank { it.attr("src") } }
                ?: document.selectFirst("meta[property=og:image]")?.attr("content")
        )
        val episodeDoc = app.get(episodeListUrl(seriesUrl), headers = headers(seriesUrl)).document
        val episodes = mutableListOf<Episode>()
        for (table in episodeDoc.select("table.unstackable")) {
            for (row in table.select("tbody tr")) {
                val season = row.selectFirst("td:nth-of-type(2)")?.text()
                    ?.let { Regex("""(\d+)""").find(it)?.groupValues?.get(1)?.toIntOrNull() }
                val episodeNumber = row.selectFirst("td:nth-of-type(3)")?.text()
                    ?.let { Regex("""(\d+)""").find(it)?.groupValues?.get(1)?.toIntOrNull() }
                val anchor = row.selectFirst("td:nth-of-type(4) a[href], td:nth-of-type(3) a[href]")
                    ?: continue
                val href = fixUrl(anchor.attr("href"))
                val episodeName = anchor.text().trim().ifBlank { "Bölüm $episodeNumber" }
                episodes.add(newEpisode(href) {
                    name = episodeName
                    this.season = season
                    this.episode = episodeNumber
                    posterUrl = poster
                })
            }
        }
        if (episodes.isEmpty() && isEpisode) {
            val season = seasonRegex.find(episodeHeading)?.groupValues?.getOrNull(1)?.toIntOrNull()
                ?: slugRegex.find(url)?.groupValues?.getOrNull(1)?.toIntOrNull()
            val number = episodeRegex.find(episodeHeading)?.groupValues?.getOrNull(1)?.toIntOrNull()
                ?: slugRegex.find(url)?.groupValues?.getOrNull(2)?.toIntOrNull()
            episodes.add(newEpisode(url) {
                name = episodeHeading.ifBlank { "Bölüm $number" }
                this.season = season
                episode = number
                posterUrl = poster
            })
        }
        if (episodes.isEmpty()) throw ErrorLoadingException("SezonlukDizi bölüm listesi alınamadı.")
        return newTvSeriesLoadResponse(seriesTitle, seriesUrl, TvType.TvSeries, episodes) {
            posterUrl = poster
            plot = document.selectFirst("span#tartismayorum-konu")?.text()?.trim()
            year = Regex("""\b(19|20)\d{2}\b""").find(document.select("div.extra").text())
                ?.value?.toIntOrNull()
            val seasons = episodes.mapNotNull { it.season }.distinct().sorted()
            addSeasonNames(seasons.map { SeasonData(season = it, name = "$it. Sezon") })
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val response = app.get(data, headers = headers())
        val document = response.document

        // SezonlukDizi exposes the episode ID in #dilsec[data-id] on some
        // page variants, but newer layouts also put it on #topBarBtn[bid].
        // Keep an HTML-source fallback because Jsoup selectors can miss
        // attributes when the site changes the surrounding markup.
        val bid = sequenceOf(
            document.selectFirst("#dilsec")?.attr("data-id"),
            document.selectFirst("#topBarBtn")?.attr("bid"),
            document.selectFirst("[bid]")?.attr("bid"),
            Regex("""\bbid\s*=\s*["'](\d+)["']""", RegexOption.IGNORE_CASE)
                .find(response.text)?.groupValues?.getOrNull(1)
        ).mapNotNull { it?.trim()?.takeIf(String::isNotBlank) }.firstOrNull().orEmpty()
        if (bid.isBlank()) return false
        var found = false
        val pageHtml = response.text
        val languages = buildList {
            if (Regex("""data-dil=["']1["']""").containsMatchIn(pageHtml)) add("1" to "Altyazı")
            if (Regex("""data-dil=["']0["']""").containsMatchIn(pageHtml)) add("0" to "Dublaj")
            if (isEmpty()) { add("1" to "Altyazı"); add("0" to "Dublaj") }
        }
        for (language in languages) {
            val alternatives = runCatching {
                val ajaxResponse = app.post("$mainUrl/ajax/dataAlternatif22.asp",
                    headers = headers(data).plus("X-Requested-With" to "XMLHttpRequest"),
                    data = mapOf("bid" to bid, "dil" to language.first))
                val ajaxBytes = ajaxResponse.body?.bytes() ?: ByteArray(0)
                val ajaxText = String(ajaxBytes, java.nio.charset.Charset.forName("windows-1254"))
                JSONObject(ajaxText)
            }.getOrNull() ?: continue
            // Use the actual source array; the site's status field is not consistent.
            val rows = alternatives.optJSONArray("data") ?: continue
            val orderedRows = (0 until rows.length()).mapNotNull { rows.optJSONObject(it) }
                .filter { it.optString("id").isNotBlank() && it.optString("baslik").isNotBlank() }
                .sortedByDescending { it.optInt("kalite", 0) }
                .filter { row ->
                    val host = row.optString("baslik").lowercase()
                    host.contains("vidmoly") || host.contains("filemoon") || host.contains("sibnet") ||
                    host.contains("videosoft") || host.contains("videoseyred") || host.contains("ok.ru") ||
                    host.contains("okru") || host.contains("odnoklassniki") || host.contains("streamruby") ||
                    host.contains("abstream")
                }.take(4)
            for (row in orderedRows) {
                val hostName = language.second + " - " + row.optString("baslik")
                val embedResponse = runCatching {
                    app.post("$mainUrl/ajax/dataEmbed22.asp",
                        headers = headers(data).plus("X-Requested-With" to "XMLHttpRequest"),
                        data = mapOf("id" to row.optString("id")))
                }.getOrNull() ?: continue
                val embedBytes = embedResponse.body?.bytes() ?: ByteArray(0)
                val embedHtml = String(embedBytes, java.nio.charset.Charset.forName("windows-1254"))
                val src = Regex("""<iframe[^>]+src=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
                    .find(embedHtml)?.groupValues?.getOrNull(1).orEmpty()
                if (src.isBlank() || src.contains("recaptcha", true)) continue
                val iframe = fixUrl(src)
                val host = row.optString("baslik").lowercase()
                val resolved = when {
                    host.contains("vidmoly") -> resolveVidmoly(iframe, hostName, callback)
                    host.contains("sibnet") -> resolveSibnet(iframe, hostName, callback)
                    host.contains("videosoft") || host.contains("videoseyred") -> resolveVideoSoft(iframe, hostName, callback)
                    host.contains("ok.ru") || host.contains("okru") || host.contains("odnoklassniki") -> resolveOkru(iframe, hostName, callback)
                    host.contains("streamruby") -> resolveStreamruby(iframe, hostName, callback)
                    host.contains("abstream") -> resolveAbstream(iframe, hostName, callback)
                    iframe.contains("/e/") -> resolveByse(iframe, hostName, callback)
                    isPixeldrain(iframe) -> resolvePixeldrain(iframe, hostName, callback)
                    else -> false
                }
                if (resolved) {
                    found = true
                    continue
                }
                runCatching {
                    loadExtractor(iframe, data, subtitleCallback) { link ->
                        callback(ExtractorLink(source = hostName, name = hostName, url = link.url,
                            referer = link.referer, quality = link.quality, headers = link.headers,
                            extractorData = link.extractorData, type = link.type))
                    }
                    found = true
                }
            }
        }
        return found
    }

    private fun isPixeldrain(url: String): Boolean =
        runCatching { java.net.URI(url).host?.lowercase()?.endsWith("pixeldrain.com") == true }
            .getOrDefault(false)

    private suspend fun resolvePixeldrain(
        url: String,
        sourceName: String,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val id = Regex("""(?:/u/|/api/file/)([A-Za-z0-9]+)""")
            .find(url)?.groupValues?.getOrNull(1) ?: return false
        val directUrl = "https://pixeldrain.com/api/file/$id"
        callback(newExtractorLink(
            source = "Pixeldrain",
            name = sourceName,
            url = directUrl,
            type = ExtractorLinkType.VIDEO
        ) {
            referer = "https://pixeldrain.com/"
            headers = mapOf(
                "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/120.0.0.0 Safari/537.36",
                "Accept" to "*/*"
            )
        })
        return true
    }

    private suspend fun resolveByse(
        iframe: String,
        sourceName: String,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val code = iframe.substringAfter("/e/").substringBefore("?").substringBefore("#").trimEnd('/')
        val base = iframe.substringBefore("/e/")
        if (code.isBlank() || base.isBlank()) return false
        val metadata = runCatching {
            JSONObject(app.get("$base/api/videos/$code/", headers = headers(iframe)).text)
        }.getOrNull() ?: return false
        val playback = metadata.optJSONObject("playback") ?: return false
        val version = playback.optInt("version", 0)
        val parts = playback.optJSONArray("key_parts") ?: return false
        if (version !in 1..20 || version > parts.length() || 30 - version !in 0 until parts.length()) return false
        fun decode(value: String) = Base64.decode(value,
            Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
        return runCatching {
            val key = decode(parts.getString(version - 1)) + decode(parts.getString(30 - version))
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"),
                GCMParameterSpec(128, decode(playback.getString("iv"))))
            val clear = JSONObject(String(cipher.doFinal(decode(playback.getString("payload"))), Charsets.UTF_8))
            val sources = clear.optJSONArray("sources") ?: return false
            val best = (0 until sources.length()).mapNotNull { sources.optJSONObject(it) }
                .filter { it.optString("mime_type").contains("mpegurl") || it.optString("url").contains(".m3u8") }
                .maxByOrNull { it.optInt("height", 0) } ?: return false
            val video = best.optString("url")
            if (video.isBlank()) return false
            val quality = when (best.optInt("height", 0)) {
                in 1080..Int.MAX_VALUE -> Qualities.P1080.value
                in 720..1079 -> Qualities.P720.value
                in 480..719 -> Qualities.P480.value
                else -> Qualities.Unknown.value
            }
            callback(newExtractorLink(source = "Byse", name = sourceName, url = video,
                type = ExtractorLinkType.M3U8) {
                referer = iframe
                this.quality = quality
                headers = mapOf("Accept" to "*/*")
            })
            true
        }.getOrDefault(false)
    }

    private fun normalizeEmbedUrl(url: String): String = when {
        url.startsWith("//") -> "https:$url"
        url.startsWith("http://", true) -> "https://" + url.substringAfter("://")
        else -> url
    }

    private fun mediaUrl(html: String): String? =
        Regex("""file\s*:\s*["']([^"']+\.m3u8[^"']*)["']""", RegexOption.IGNORE_CASE)
            .find(html)?.groupValues?.getOrNull(1)
            ?: Regex("""["'](https?://[^"']+\.m3u8[^"']*)["']""", RegexOption.IGNORE_CASE)
                .find(html)?.groupValues?.getOrNull(1)

    private suspend fun emitResolved(
        source: String, name: String, url: String, referer: String,
        callback: (ExtractorLink) -> Unit, type: ExtractorLinkType = ExtractorLinkType.M3U8
    ) {
        if (url.isBlank()) return
        callback(newExtractorLink(source = source, name = name, url = url, type = type) {
            this.referer = referer
            headers = mapOf("User-Agent" to headers(referer).getValue("User-Agent"))
        })
    }

    private suspend fun resolveVidmoly(url: String, name: String, callback: (ExtractorLink) -> Unit): Boolean =
        runCatching {
            val embed = normalizeEmbedUrl(url)
            val page = app.get(embed, headers = headers("$mainUrl/"))
            val video = mediaUrl(page.text) ?: return false
            val origin = runCatching { java.net.URI(page.url).let { "${it.scheme}://${it.host}/" } }
                .getOrDefault("https://vidmoly.biz/")
            emitResolved("VidMoly", name, video, origin, callback)
            true
        }.getOrDefault(false)

    private suspend fun resolveSibnet(url: String, name: String, callback: (ExtractorLink) -> Unit): Boolean =
        runCatching {
            val embed = normalizeEmbedUrl(url)
            val html = app.get(embed, headers = headers("$mainUrl/")).text
            val path = Regex("""player\.src\(\[\{\s*src:\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)
                .find(html)?.groupValues?.getOrNull(1) ?: return false
            val video = if (path.startsWith("http")) path else "https://video.sibnet.ru$path"
            emitResolved("Sibnet", name, video, embed, callback, ExtractorLinkType.VIDEO)
            true
        }.getOrDefault(false)

    private suspend fun resolveVideoSoft(url: String, name: String, callback: (ExtractorLink) -> Unit): Boolean =
        runCatching {
            val embed = normalizeEmbedUrl(url)
            val uri = java.net.URI(embed)
            val origin = "${uri.scheme}://${uri.host}"
            val html = app.get(embed, headers = headers("$origin/")).text
            val playlist = Regex("""playlistUrl\s*=\s*["'](/playlist/\d+\.json)["']""", RegexOption.IGNORE_CASE)
                .find(html)?.groupValues?.getOrNull(1) ?: return false
            val json = app.get(origin + playlist, headers = headers(embed)).text
            val root = org.json.JSONArray(json)
            val first = root.optJSONObject(0) ?: return false
            val sources = first.optJSONArray("sources") ?: return false
            var selected: JSONObject? = null
            for (i in 0 until sources.length()) {
                val item = sources.optJSONObject(i) ?: continue
                if (item.optString("type").contains("mpegurl", true)) { selected = item; break }
                if (selected == null) selected = item
            }
            val video = selected?.optString("file").orEmpty()
            if (video.isBlank()) return false
            emitResolved("VideoSoft", name, video, "$origin/", callback)
            true
        }.getOrDefault(false)

    private suspend fun resolveOkru(url: String, name: String, callback: (ExtractorLink) -> Unit): Boolean =
        runCatching {
            val embed = normalizeEmbedUrl(url)
            val html = app.get(embed, headers = headers("$mainUrl/")).text
            val raw = Regex("""data-options=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
                .find(html)?.groupValues?.getOrNull(1) ?: return false
            val decoded = raw.replace("&quot;", "\"").replace("&#34;", "\"")
                .replace("&#039;", "'").replace("&apos;", "'")
                .replace("&lt;", "<").replace("&gt;", ">").replace("&amp;", "&")
            val options = JSONObject(decoded)
            val metadata = options.optJSONObject("flashvars")?.optString("metadata").orEmpty()
            if (metadata.isBlank()) return false
            val meta = JSONObject(metadata)
            var video = meta.optString("hlsManifestUrl")
            if (video.isBlank()) {
                val videos = meta.optJSONArray("videos") ?: return false
                video = videos.optJSONObject(videos.length() - 1)?.optString("url").orEmpty()
            }
            if (video.isBlank()) return false
            emitResolved("OK.ru", name, video, "", callback)
            true
        }.getOrDefault(false)

    private fun unpackPacked(html: String): String? {
        val match = Regex("""\}\('(.+?)',(\d+),(\d+),'(.+?)'\.split\('\|'\)""", setOf(RegexOption.DOT_MATCHES_ALL))
            .find(html) ?: return null
        val payload = match.groupValues[1].replace(Regex("""\\(['"\\/])"""), "$1")
        val radix = match.groupValues[2].toIntOrNull() ?: return null
        val count = match.groupValues[3].toIntOrNull() ?: return null
        if (radix !in 2..62 || count !in 1..10000) return null
        val dict = match.groupValues[4].split("|")
        fun token(n: Int): String {
            if (n < radix) return if (n > 35) (n + 29).toChar().toString() else n.toString(radix)
            return token(n / radix) + if (n % radix > 35) (n % radix + 29).toChar() else (n % radix).toString(radix)
        }
        val table = HashMap<String, String>()
        for (i in 0 until minOf(count, dict.size)) table[token(i)] = dict[i].ifBlank { token(i) }
        return Regex("""\b\w+\b""").replace(payload) { table[it.value] ?: it.value }
    }

    private suspend fun resolveStreamruby(url: String, name: String, callback: (ExtractorLink) -> Unit): Boolean =
        runCatching {
            val embed = normalizeEmbedUrl(url)
            val html = app.get(embed, headers = headers("$mainUrl/")).text
            val video = unpackPacked(html)?.let { mediaUrl(it) } ?: mediaUrl(html) ?: return false
            emitResolved("Streamruby", name, video, "", callback)
            true
        }.getOrDefault(false)

    private suspend fun resolveAbstream(url: String, name: String, callback: (ExtractorLink) -> Unit): Boolean =
        runCatching {
            val embed = normalizeEmbedUrl(url)
            val html = app.get(embed, headers = headers("$mainUrl/")).text
            val video = mediaUrl(html) ?: return false
            emitResolved("ABStream", name, video, "https://abstream.to/", callback)
            true
        }.getOrDefault(false)

}
