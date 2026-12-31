package com.mehmetalin.sezonlukdizi

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import org.jsoup.nodes.Element
import org.jsoup.nodes.Document

class SezonlukDiziProvider : MainAPI() {
    override var mainUrl = "https://sezonlukdizi.cc"
    override var name = "SezonlukDizi"
    override var lang = "tr"
    override val hasMainPage = true
    override val hasChromecastSupport = true
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.TvSeries)

    override val mainPage = mainPageOf(
        "$mainUrl/" to "Son Eklenen Bölümler",
        "$mainUrl/diziler.asp" to "Diziler",
        "$mainUrl/trend" to "Trend"
    )

    private fun headers(referer: String = "$mainUrl/") = mapOf(
        "Referer" to referer,
        "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/131.0.0.0 Safari/537.36"
    )

    private val seasonRegex = Regex("""(\d+)\.?\s*Sezon""", RegexOption.IGNORE_CASE)
    private val episodeRegex = Regex("""(\d+)\.?\s*Bölüm""", RegexOption.IGNORE_CASE)
    private val seasonSlugRegex = Regex("""/(\d+)-sezon-(\d+)-bolum""", RegexOption.IGNORE_CASE)

    private fun imageOf(element: Element?): String? {
        val img = element?.selectFirst("img") ?: element?.parent()?.selectFirst("img")
            ?: element?.parent()?.parent()?.selectFirst("img")
        val raw = img?.let {
            listOf("data-src", "data-original", "data-lazy-src", "src")
                .firstNotNullOfOrNull { key ->
                    it.attr(key).takeIf { value -> value.isNotBlank() && !value.startsWith("data:") }
                }
        }
        return raw?.let { fixUrl(it) }
    }

    private fun Element.toSeriesResult(): SearchResponse? {
        val anchor = if (tagName() == "a") this else selectFirst("a[href]") ?: return null
        val href = fixUrl(anchor.attr("href"))
        if (!href.contains("/diziler/")) return null
        val title = (selectFirst("h2, h3, .baslik, .title")?.text()
            ?: anchor.attr("title").takeIf { it.isNotBlank() }
            ?: anchor.text()).trim()
        if (title.isBlank()) return null
        return newTvSeriesSearchResponse(title, href, TvType.TvSeries) {
            posterUrl = imageOf(this@toSeriesResult)
        }
    }

    private fun collectSeries(document: Document): List<SearchResponse> {
        val found = linkedMapOf<String, SearchResponse>()
        val selectors = listOf(
            ".dizi-boxpost", ".dizi-boxpost-cat", ".dizi-listesi li",
            ".diziler li", "article", ".series-item", ".dizi"
        )
        selectors.forEach { selector ->
            document.select(selector).forEach { element ->
                val item = element.toSeriesResult()
                if (item != null) found[item.url] = item
            }
        }
        document.select("a[href*='/diziler/']").forEach { anchor ->
            val item = anchor.toSeriesResult()
            if (item != null) found[item.url] = item
        }
        return found.values.toList()
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val target = if (page <= 1) request.data else {
            if (request.data.contains("?")) request.data + "&sayfa=" + page
            else request.data.trimEnd('/') + "?sayfa=" + page
        }
        val document = app.get(target, headers = headers()).document
        val items = if (request.data.endsWith("/trend")) {
            collectSeries(document)
        } else {
            val series = collectSeries(document)
            if (series.isNotEmpty()) series else document.select("a[href*='-sezon-'][href*='-bolum']")
                .mapNotNull { anchor ->
                    val href = fixUrl(anchor.attr("href"))
                    val title = anchor.text().trim().ifBlank { anchor.attr("title").trim() }
                    if (title.isBlank()) null else newTvSeriesSearchResponse(
                        title, href, TvType.TvSeries
                    ) { posterUrl = imageOf(anchor) }
                }
        }
        val hasNext = document.select("a[href]").any {
            val text = it.text().trim().lowercase()
            text.contains("sonraki") || text == "»" || text == ">"
        }
        return newHomePageResponse(request.name, items.distinctBy { it.url }, hasNext)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val home = app.get(mainUrl, headers = headers()).document
        val form = home.select("form").firstOrNull { form ->
            form.select("input").any { input ->
                val hint = (input.attr("placeholder") + " " + input.attr("name")).lowercase()
                hint.contains("dizi") || hint.contains("arama") || hint.contains("search")
            }
        }
        if (form != null) {
            val input = form.select("input").firstOrNull { it.attr("type") != "hidden" }
            if (input != null) {
                val field = input.attr("name").ifBlank { "q" }
                val action = form.attr("action").ifBlank { "/" }.let { fixUrl(it) }
                val response = if (form.attr("method").equals("post", true)) {
                    app.post(action, data = mapOf(field to query), headers = headers(action)).document
                } else {
                    app.get(action + (if (action.contains("?")) "&" else "?") + field + "=" +
                        java.net.URLEncoder.encode(query, "UTF-8"), headers = headers(action)).document
                }
                val parsed = collectSeries(response)
                if (parsed.isNotEmpty()) return parsed
            }
        }
        val candidates = listOf(
            "$mainUrl/arama/?q=",
            "$mainUrl/?q=",
            "$mainUrl/?ara="
        )
        for (target in candidates) {
            val document = runCatching {
                app.get(target + java.net.URLEncoder.encode(query, "UTF-8"), headers = headers()).document
            }.getOrNull() ?: continue
            val results = collectSeries(document)
            if (results.isNotEmpty()) return results
        }
        return emptyList()
    }

    override suspend fun load(url: String): LoadResponse {
        val requestedDocument = app.get(url, headers = headers()).document
        val isEpisode = seasonSlugRegex.containsMatchIn(url)
        val parentSeriesUrl = if (isEpisode) {
            requestedDocument.selectFirst("a[href*='/diziler/']")?.attr("href")
                ?.takeIf { it.isNotBlank() }?.let { fixUrl(it) }
        } else null
        val document = if (parentSeriesUrl != null) {
            runCatching { app.get(parentSeriesUrl, headers = headers(url)).document }
                .getOrNull() ?: requestedDocument
        } else requestedDocument
        val headingDocument = if (isEpisode) requestedDocument else document
        val heading = headingDocument.selectFirst("h1, h2")?.text()?.trim().orEmpty()
            .ifBlank { headingDocument.title().substringBefore("|").trim() }
        val seriesHeading = document.selectFirst("h1, h2")?.text()?.trim().orEmpty()
            .ifBlank { document.title().substringBefore("|").trim() }
        val season = seasonRegex.find(heading)?.groupValues?.getOrNull(1)?.toIntOrNull()
            ?: seasonSlugRegex.find(url)?.groupValues?.getOrNull(1)?.toIntOrNull()
        val episode = episodeRegex.find(heading)?.groupValues?.getOrNull(1)?.toIntOrNull()
            ?: seasonSlugRegex.find(url)?.groupValues?.getOrNull(2)?.toIntOrNull()

        val title = if (isEpisode) {
            val seasonStart = seasonRegex.find(seriesHeading)?.range?.first
            val episodeStart = episodeRegex.find(seriesHeading)?.range?.first
            val titleEnd = listOfNotNull(seasonStart, episodeStart).minOrNull()
            titleEnd?.let { seriesHeading.substring(0, it).trim() }
                ?.ifBlank { seriesHeading } ?: seriesHeading
        } else seriesHeading

        val poster = document.selectFirst("meta[property=og:image]")?.attr("content")
            ?.takeIf { it.isNotBlank() }?.let { fixUrl(it) }
            ?: imageOf(document.selectFirst(".poster, .dizi-afis, .dizi-boxpost"))

        val episodeAnchors = document.select(
            "a[href*='-sezon-'][href*='-bolum'], a[href*='-Sezon-'][href*='-Bolum']"
        ).distinctBy { fixUrl(it.attr("href")) }

        val episodes = episodeAnchors.mapNotNull { anchor ->
            val href = fixUrl(anchor.attr("href"))
            val label = anchor.text().trim().ifBlank { anchor.attr("title").trim() }
            if (label.isBlank()) return@mapNotNull null
            val s = seasonRegex.find(label)?.groupValues?.getOrNull(1)?.toIntOrNull()
                ?: seasonSlugRegex.find(href)?.groupValues?.getOrNull(1)?.toIntOrNull()
            val e = episodeRegex.find(label)?.groupValues?.getOrNull(1)?.toIntOrNull()
                ?: seasonSlugRegex.find(href)?.groupValues?.getOrNull(2)?.toIntOrNull()
            newEpisode(href) {
                name = label
                this.season = s
                this.episode = e
                posterUrl = imageOf(anchor) ?: poster
            }
        }.sortedWith(compareBy<Episode> { it.season ?: 1 }.thenBy { it.episode ?: Int.MAX_VALUE })
            .toMutableList()

        if (episodes.isEmpty() && isEpisode) {
            episodes.add(newEpisode(url) {
                name = heading
                this.season = season
                this.episode = episode
                posterUrl = poster
            })
        }
        if (episodes.isEmpty()) {
            throw ErrorLoadingException("SezonlukDizi sayfasında bölüm bağlantısı bulunamadı.")
        }

        val seriesUrl = if (isEpisode) parentSeriesUrl ?: url else url

        return newTvSeriesLoadResponse(title, seriesUrl, TvType.TvSeries, episodes) {
            posterUrl = poster
            plot = document.selectFirst("meta[name=description]")?.attr("content")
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
        val document = app.get(data, headers = headers()).document
        val candidates = linkedSetOf<String>()
        document.select("iframe[src], iframe[data-src], video source[src], video[src]").forEach { element ->
            val raw = element.attr("src").ifBlank { element.attr("data-src") }
            if (raw.isNotBlank()) candidates.add(fixUrl(raw))
        }
        document.select("a[href]").forEach { anchor ->
            val href = anchor.attr("href")
            if (href.contains("player", true) || href.contains("embed", true)) {
                candidates.add(fixUrl(href))
            }
        }
        document.select("meta[property=og:video], meta[property=og:video:url]").forEach {
            val raw = it.attr("content")
            if (raw.isNotBlank()) candidates.add(fixUrl(raw))
        }
        val scripts = document.select("script").joinToString("\n") { it.data() + it.html() }
        val urlRegex = Regex("""https?:\\?/\\?/[^"'\\s<>]+""")
        urlRegex.findAll(scripts).forEach { match ->
            val raw = match.value.replace("\\/", "/").replace("&amp;", "&")
            if (raw.contains("m3u8", true) || raw.contains("embed", true) ||
                raw.contains("player", true) || raw.contains("video", true)) {
                candidates.add(raw)
            }
        }
        candidates.forEach { candidate ->
            runCatching {
                loadExtractor(candidate, data, subtitleCallback, callback)
            }
        }
        return true
    }
}
