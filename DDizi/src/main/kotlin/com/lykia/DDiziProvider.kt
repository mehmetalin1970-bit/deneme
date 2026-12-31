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

        // Use the same episode containers as DDizi-Eski. Do not scan the whole
        // page: global/sidebar episode links can belong to unrelated series.
        val episodeSelectors = "div.bolumler a[href], div.sezonlar a[href], div.dizi-arsiv a[href], div.dizi-boxpost-cat a[href]"
        return document.select(episodeSelectors).mapNotNull { link ->
            val rawHref = link.attr("href")
            if (!rawHref.contains("/izle/")) return@mapNotNull null

            val href = fixUrl(rawHref)
            val episodePath = href.substringBefore("?").substringBefore("#")
                .substringAfter("/izle/", "")
                .trim('/')
            if (episodePath.isBlank()) return@mapNotNull null

            // DDizi uses both /izle/<series-slug>... and /izle/<id>/<series-slug>...
            // Check every path segment instead of dropping the only segment.
            val belongsToSeries = episodePath.split("/")
                .any { segment -> segment.lowercase().startsWith(seriesSlug) }
            if (!belongsToSeries) return@mapNotNull null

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

        // Match the pagination strategy used by the working DDizi-Eski provider:
        // load the first page, then keep requesting /sayfa-N while the site exposes
        // its "Sonraki" link. This avoids fragile page-number extraction from hrefs.
        val seriesDocuments = mutableListOf(document)
        val seriesBase = url.substringBefore("?").trimEnd('/')
        var currentPage = 0
        var hasMorePages = true

        while (hasMorePages && currentPage < 50) {
            val pageDocument = if (currentPage == 0) {
                document
            } else {
                runCatching {
                    app.get("$seriesBase/sayfa-$currentPage", headers = pageHeaders()).document
                }.getOrNull()
            }

            if (pageDocument == null) {
                hasMorePages = false
            } else {
                if (currentPage > 0) seriesDocuments.add(pageDocument)
                hasMorePages = pageDocument.select(".pagination a").any {
                    it.text().contains("Sonraki", ignoreCase = true)
                }
                currentPage++
            }
        }

        val episodeLinks = seriesDocuments
            .flatMap { getSeriesEpisodeLinks(it, url) }
            .distinctBy { it.first }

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
        
        try {
            val ogVideo = document.selectFirst("meta[property=og:video]")?.attr("content")
            if (!ogVideo.isNullOrEmpty()) {
                
                
                val playerDoc = app.get(
                    ogVideo, 
                    headers = pageHeaders() + mapOf("Referer" to data)
                ).document
                val scripts = playerDoc.select("script")
                
                scripts.forEach { script ->
                    val content = script.html()
                    if (content.contains("jwplayer") && content.contains("sources")) {
                        
                        
                        val sourcesRegex = Regex("""sources:\s*\[\s*\{(.*?)\}\s*,?\s*\]""", RegexOption.DOT_MATCHES_ALL)
                        val sourcesMatch = sourcesRegex.find(content)
                        
                        if (sourcesMatch != null) {
                            val fileRegex = Regex("""file:\s*["'](.*?)["']""")
                            val fileMatch = fileRegex.find(sourcesMatch.groupValues[1])
                            
                            if (fileMatch != null) {
                                val fileUrl = fileMatch.groupValues[1].replace("\\/", "/")
                                
                                
                                val fileType = when {
                                    fileUrl.contains(".m3u8") || fileUrl.contains("hls") || fileUrl.contains("master.txt") -> "hls"
                                    else -> "mp4"
                                }
                                
                                val qualityRegex = Regex("""label:\s*["'](.*?)["']""")
                                val qualityMatch = qualityRegex.find(sourcesMatch.groupValues[1])
                                val quality = qualityMatch?.groupValues?.get(1) ?: "Auto"
                                
                                
                                
                                val videoHeaders = if (fileUrl.contains("master.txt")) {
                                    mapOf(
                                        "accept" to "*/*",
                                        "accept-language" to "tr-TR,tr;q=0.5",
                                        "cache-control" to "no-cache",
                                        "pragma" to "no-cache",
                                        "sec-ch-ua" to "\"Chromium\";v=\"134\", \"Not:A-Brand\";v=\"24\"",
                                        "sec-ch-ua-mobile" to "?0",
                                        "sec-ch-ua-platform" to "\"Windows\"",
                                        "sec-fetch-dest" to "empty",
                                        "sec-fetch-mode" to "cors",
                                        "sec-fetch-site" to "cross-site",
                                        "user-agent" to (pageHeaders()["User-Agent"] ?: "Mozilla/5.0"),
                                        "referer" to ogVideo 
                                    )
                                } else {
                                    pageHeaders() + mapOf("Referer" to ogVideo)
                                }
                                
                                

                                val twimg = fileUrl.contains("video.twimg.com")
                                val linkHeaders = if (twimg) videoHeaders - "referer" else videoHeaders
                                val linkReferer = if (twimg) "" else ogVideo

                                callback.invoke(
                                    ExtractorLink(
                                        source = name,
                                        name = "$name - $quality",
                                        url = fileUrl,
                                        referer = linkReferer,
                                        quality = getQualityFromName(quality),
                                        headers = linkHeaders,
                                        type = if (fileType == "hls") ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                                    )
                                )
                                if (fileType == "hls") {
                                    try {
                                        
                                        M3u8Helper.generateM3u8(
                                            name,
                                            fileUrl,
                                            linkReferer,
                                            headers = linkHeaders
                                        ).forEach(callback)
                                    } catch (e: Exception) {
                                        
                                        
                                        if (fileUrl.contains("master.txt")) {
                                            try {
                                                
                                                val masterContent = app.get(fileUrl, headers = linkHeaders).text
                                                
                                                
                                                val m3u8Regex = Regex("""(https?://.*?\.m3u8[^"\s]*)""")
                                                val m3u8Matches = m3u8Regex.findAll(masterContent)
                                                
                                                m3u8Matches.forEach { m3u8Match ->
                                                    val m3u8Url = m3u8Match.groupValues[1]
                                                    
                                                    
                                                    val m3u8Quality = when {
                                                        m3u8Url.contains("1080") -> "1080p"
                                                        m3u8Url.contains("720") -> "720p"
                                                        m3u8Url.contains("480") -> "480p"
                                                        m3u8Url.contains("360") -> "360p"
                                                        else -> "Auto"
                                                    }
                                                    
                                                    callback.invoke(
                                                        ExtractorLink(
                                                            source = name,
                                                            name = "$name - $m3u8Quality",
                                                            url = m3u8Url,
                                                            referer = linkReferer,
                                                            quality = getQualityFromName(m3u8Quality),
                                                            headers = linkHeaders,
                                                            type = ExtractorLinkType.M3U8
                                                        )
                                                    )
                                                }
                                            } catch (e2: Exception) {
                                                
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                
                loadExtractor(ogVideo, data, subtitleCallback, callback)
            }
        } catch (e: Exception) {
            
        }
        

        return true
    }

}
