package com.mehmetalin.ddizi

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import org.jsoup.nodes.Element

/**
 * DDizi provider written specifically for this repository.
 * The implementation is based on the public page structure of ddizi.tel,
 * not on another CloudStream provider's source code.
 */
class DDiziProvider : MainAPI() {
    override var mainUrl = "https://www.ddizi.tel"
    override var name = "DDizi (Özgün)"
    override var lang = "tr"
    override val hasMainPage = true
    override val hasChromecastSupport = true
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.TvSeries)

    override val mainPage = mainPageOf(
        "$mainUrl/yeni-eklenenler11" to "Yeni Eklenenler",
        "$mainUrl/eski.diziler" to "Eski Diziler",
        "$mainUrl/yabanci-dizi-izle2" to "Yabancı Diziler"
    )

    private fun pageHeaders() = mapOf(
        "Referer" to "$mainUrl/",
        "User-Agent" to "Mozilla/5.0 (Linux; Android 10) AppleWebKit/537.36 Chrome/131.0 Mobile Safari/537.36"
    )

    private fun Element.toDdiziResult(): SearchResponse? {
        val anchor = selectFirst("a[href]") ?: return null
        val href = fixUrl(anchor.attr("href"))
        if (!href.contains("/diziler/") && !href.contains("/izle/")) return null

        val title = (selectFirst("h2, h3, .baslik, .title")?.text()
            ?: anchor.attr("title").takeIf { it.isNotBlank() }
            ?: anchor.text()).trim()
        if (title.isBlank()) return null

        val image = selectFirst("img")
        val imagePath = image?.let {
            it.attr("data-src").ifBlank { it.attr("data-original") }.ifBlank { it.attr("src") }
        }.orEmpty()

        return newTvSeriesSearchResponse(title, href, TvType.TvSeries) {
            posterUrl = imagePath.takeIf { it.isNotBlank() }?.let { fixUrl(it) }
        }
    }

    private fun collectResults(document: org.jsoup.nodes.Document): List<SearchResponse> {
        val selectors = listOf(
            ".dizi-boxpost-cat",
            ".dizi-boxpost",
            ".dizi-listesi li",
            ".yabanci-diziler li",
            ".yerli-diziler li",
            "article"
        )
        val found = linkedMapOf<String, SearchResponse>()
        selectors.forEach { selector ->
            document.select(selector).forEach { element ->
                val item = element.toDdiziResult()
                if (item != null) found[item.url] = item
            }
        }
        return found.values.toList()
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val target = if (page <= 1) request.data else {
            val separator = if (request.data.endsWith("/")) "" else "/"
            "$request.data$separator$page"
        }
        val document = app.get(target, headers = pageHeaders()).document
        val items = collectResults(document)
        val hasNext = document.select("a[href]").any {
            val label = it.text().trim().lowercase()
            label.contains("sonraki") || label == "»" || label == ">"
        }
        return newHomePageResponse(request.name, items, hasNext)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val form = app.post(
            "$mainUrl/arama/",
            data = mapOf("arama" to query),
            headers = pageHeaders()
        ).document
        return collectResults(form)
    }


    /**
     * Keep only episode links belonging to the selected series.
     * DDizi pages also contain a global "Today's Episodes" sidebar,
     * so collecting every /izle/ link mixes unrelated shows (for example O Ses Türkiye).
     */
    private fun getSeriesEpisodeLinks(document: org.jsoup.nodes.Document, seriesUrl: String): List<Pair<String, String>> {
        val seriesSlug = seriesUrl.substringBefore("?").trimEnd('/')
            .substringAfterLast('/')
            .replace(Regex("-hd\\d+$"), "")
            .lowercase()
        if (seriesSlug.isBlank()) return emptyList()

        return document.select("a[href*=/izle/]").mapNotNull { link ->
            val href = fixUrl(link.attr("href"))
            val episodePath = href.substringBefore("?").substringBefore("#").substringAfter("/izle/", "")
            val episodeSlug = episodePath.substringAfter('/', "").substringBefore('/').lowercase()
            if (episodeSlug.isBlank() || !episodeSlug.startsWith(seriesSlug)) return@mapNotNull null

            val title = link.text().trim().ifBlank { link.attr("title").trim() }
            if (title.isBlank()) null else href to title
        }.distinctBy { it.first }
    }

    override suspend fun load(url: String): LoadResponse {
        val document = app.get(url, headers = pageHeaders()).document
        val heading = document.selectFirst("h1")?.text()?.trim()
            ?: document.selectFirst("h2")?.text()?.trim()
            ?: document.title().substringBefore("|").trim()
        val poster = document.selectFirst("meta[property=og:image]")?.attr("content")
            ?: document.selectFirst("img.afis, .dizi-afis img, .poster img")?.let {
                it.attr("data-src").ifBlank { it.attr("src") }
            }
        val description = document.selectFirst("meta[name=description]")?.attr("content")
            ?: document.selectFirst(".dizi-aciklama, .aciklama, .ozet")?.text()

        val episodeLinks = getSeriesEpisodeLinks(document, url)

        val episodes = episodeLinks.map { (episodeUrl, episodeTitle) ->
            val season = Regex("(\\d+)\\s*\\.?\\s*Sezon", RegexOption.IGNORE_CASE)
                .find(episodeTitle)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 1
            val number = Regex("(\\d+)\\s*\\.?\\s*Bölüm", RegexOption.IGNORE_CASE)
                .find(episodeTitle)?.groupValues?.getOrNull(1)?.toIntOrNull()
            newEpisode(episodeUrl) {
                name = episodeTitle
                this.season = season
                episode = number
            }
        }.sortedWith(compareBy<Episode> { it.season ?: 1 }.thenBy { it.episode ?: Int.MAX_VALUE }).toMutableList()

        if (episodes.isEmpty() && url.contains("/izle/")) {
            val season = Regex("(\\d+)\\s*\\.?\\s*Sezon", RegexOption.IGNORE_CASE)
                .find(heading)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 1
            val number = Regex("(\\d+)\\s*\\.?\\s*Bölüm", RegexOption.IGNORE_CASE)
                .find(heading)?.groupValues?.getOrNull(1)?.toIntOrNull()
            episodes.add(newEpisode(url) {
                name = heading
                this.season = season
                episode = number
                this.description = description
            })
        }

        if (episodes.isEmpty()) {
            throw ErrorLoadingException("DDizi sayfasında bölüm bağlantısı bulunamadı.")
        }

        return newTvSeriesLoadResponse(heading, url, TvType.TvSeries, episodes) {
            val availableSeasons = episodes.mapNotNull { it.season }.distinct().sorted()
            addSeasonNames(availableSeasons.map { seasonNumber -> SeasonData(season = seasonNumber, name = "$seasonNumber. Sezon") })
            posterUrl = poster?.takeIf { it.isNotBlank() }?.let { fixUrl(it) }
            plot = description
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val document = app.get(data, headers = pageHeaders()).document
        val candidates = linkedSetOf<String>()

        document.select("iframe[src], iframe[data-src]").forEach {
            val src = it.attr("src").ifBlank { it.attr("data-src") }
            if (src.isNotBlank()) candidates.add(fixUrl(src))
        }
        document.select("video[src], video source[src], source[src]").forEach {
            val src = it.attr("src")
            if (src.isNotBlank()) candidates.add(fixUrl(src))
        }
        document.select("a[href*=/player/oynat/]").forEach {
            val href = it.attr("href")
            if (href.isNotBlank()) candidates.add(fixUrl(href))
        }

        var resolved = false
        for (candidate in candidates) {
            try {
                if (candidate.contains("/player/oynat/")) {
                    val playerDoc = app.get(candidate, headers = pageHeaders()).document
                    val playerSources = linkedSetOf<String>()
                    playerDoc.select("iframe[src], iframe[data-src], video[src], source[src]").forEach {
                        val src = it.attr("src").ifBlank { it.attr("data-src") }
                        if (src.isNotBlank()) playerSources.add(fixUrl(src))
                    }
                    for (source in playerSources) {
                        loadExtractor(source, data, subtitleCallback, callback)
                        resolved = true
                    }
                } else {
                    loadExtractor(candidate, data, subtitleCallback, callback)
                    resolved = true
                }
            } catch (_: Exception) {
                // A page can contain inactive or advertising frames; continue with the next source.
            }
        }
        return resolved
    }
}
