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


    private fun episodeImageUrl(element: Element?): String? {
        val image = element?.selectFirst("img") ?: element?.parent()?.selectFirst("img")
            ?: element?.parent()?.parent()?.selectFirst("img")
        val raw = image?.let { img ->
            listOf("data-src", "data-original", "data-lazy-src", "data-original-src", "src")
                .firstNotNullOfOrNull { key -> img.attr(key).takeIf { it.isNotBlank() && !it.startsWith("data:") } }
                ?: image.attr("srcset").substringBefore(',').trim().substringBefore(' ').takeIf { it.isNotBlank() }
        }
        return raw?.let { runCatching { fixUrl(it) }.getOrNull() }
    }

    /**
     * Collect episode links from the same dedicated containers used by DDizi-Eski.
     * The container scope already excludes the global episode sidebar, so an
     * additional series-slug filter is unnecessary and can hide valid early seasons.
     */
    private fun getSeriesEpisodeLinks(document: org.jsoup.nodes.Document, seriesUrl: String): List<Triple<String, String, String?>> {
        return document.select(
            "div.bolumler a[href], div.sezonlar a[href], div.dizi-arsiv a[href], div.dizi-boxpost-cat a[href]"
        ).mapNotNull { link ->
            val href = fixUrl(link.attr("href"))
            if (!href.contains("/izle/")) return@mapNotNull null

            val title = link.text().trim().ifBlank { link.attr("title").trim() }
            if (title.isBlank()) null else Triple(href, title, episodeImageUrl(link))
        }.distinctBy { it.first }
    }

    override suspend fun load(url: String): LoadResponse {
        val requestedDocument = app.get(url, headers = pageHeaders()).document
        val isEpisodePage = url.contains("/izle/")

        // A direct episode page has a breadcrumb back to its series archive.
        // Resolve that archive and return its complete Episode list so
        // CloudStream can match the saved episode ID to its season metadata.
        val parentSeriesUrl = if (isEpisodePage) {
            requestedDocument.select("a[href*='/diziler/']")
                .firstOrNull { link ->
                    val label = (link.text() + " " + link.attr("title"))
                        .lowercase()
                    label.contains("dizi sayfasina git") ||
                        label.contains("dizi sayfasına git")
                }
                ?.attr("href")
                ?.takeIf { it.isNotBlank() }
                ?.let { fixUrl(it) }
        } else {
            null
        }

        val seriesUrl = parentSeriesUrl ?: url
        val document = if (parentSeriesUrl != null) {
            runCatching {
                app.get(parentSeriesUrl, headers = pageHeaders()).document
            }.getOrNull() ?: requestedDocument
        } else {
            requestedDocument
        }
        val hasSeriesArchive = parentSeriesUrl != null || !isEpisodePage

        val pageTitle = document.selectFirst("h1, h2, div.dizi-boxpost-cat a")
            ?.text()?.trim().orEmpty().ifBlank {
                document.title().substringBefore("|").trim()
            }
        val episodePageTitle = requestedDocument.selectFirst("h1, h2")
            ?.text()?.trim().orEmpty().ifBlank {
                requestedDocument.title().substringBefore("|").trim()
            }

        val seasonRegex = Regex("""(\d+)\.?\s*Sezon""", RegexOption.IGNORE_CASE)
        val episodeRegex = Regex("""(\d+)\.?\s*Bölüm""", RegexOption.IGNORE_CASE)
        val episodeTitleSeason = seasonRegex.find(episodePageTitle)
            ?.groupValues?.getOrNull(1)?.toIntOrNull()
        val episodeTitleNumber = episodeRegex.find(episodePageTitle)
            ?.groupValues?.getOrNull(1)?.toIntOrNull()
        val currentEpisodeSlug = url.substringBefore("?").substringAfterLast("/")
        val currentEpisodeSlugMatch = Regex(
            """(?:^|[-_])(\d+)[-_]sezon[-_](\d+)[-_]bolum(?:[-_.]|$)""",
            RegexOption.IGNORE_CASE
        ).find(currentEpisodeSlug)
        val currentSeason = episodeTitleSeason
            ?: currentEpisodeSlugMatch?.groupValues?.getOrNull(1)?.toIntOrNull()
        val currentEpisode = episodeTitleNumber
            ?: currentEpisodeSlugMatch?.groupValues?.getOrNull(2)?.toIntOrNull()

        var seriesTitle = pageTitle
        val pageSeasonMatch = seasonRegex.find(pageTitle)
        val pageEpisodeMatch = episodeRegex.find(pageTitle)
        if (pageSeasonMatch != null) {
            seriesTitle = pageTitle.split(seasonRegex).firstOrNull()?.trim().orEmpty()
        } else if (pageEpisodeMatch != null) {
            seriesTitle = pageTitle.split(episodeRegex).firstOrNull()?.trim().orEmpty()
        }
        seriesTitle = seriesTitle.replace(Regex("""^\d+\.?\s*"""), "").trim()
        if (seriesTitle.isBlank()) seriesTitle = pageTitle
        if (isEpisodePage && parentSeriesUrl == null) {
            val cleanedEpisodeTitle = episodePageTitle
            val episodeSeasonMatch = seasonRegex.find(cleanedEpisodeTitle)
            val episodeNumberMatch = episodeRegex.find(cleanedEpisodeTitle)
            if (episodeSeasonMatch != null) {
                seriesTitle = cleanedEpisodeTitle.split(seasonRegex).firstOrNull()?.trim().orEmpty()
            } else if (episodeNumberMatch != null) {
                seriesTitle = cleanedEpisodeTitle.split(episodeRegex).firstOrNull()?.trim().orEmpty()
            }
            seriesTitle = seriesTitle.replace(Regex("""^\d+\.?\s*"""), "").trim()
                .ifBlank { cleanedEpisodeTitle }
        }

        val posterImage = document.selectFirst(
            "div.afis img, img.afis, img.img-back, img.img-back-cat, .dizi-afis img, .poster img, " +
                ".bolumler img, .sezonlar img, .dizi-arsiv img, .dizi-boxpost-cat img, .episode img, .bolum img"
        )
        val poster = sequenceOf(
            posterImage?.let { image ->
                listOf("data-src", "data-original", "data-lazy-src", "data-original-src", "src")
                    .firstNotNullOfOrNull { attribute ->
                        image.attr(attribute).takeIf { it.isNotBlank() && !it.startsWith("data:") }
                    } ?: image.attr("srcset").substringBefore(',').trim().substringBefore(' ')
                        .takeIf { it.isNotBlank() }
            },
            document.selectFirst("meta[property=og:image]")?.attr("content"),
            document.selectFirst("meta[name=twitter:image]")?.attr("content"),
            requestedDocument.selectFirst("meta[property=og:image]")?.attr("content")
        ).filterNotNull().firstOrNull { it.isNotBlank() && !it.startsWith("data:") }
        val description = document.selectFirst("meta[name=description]")?.attr("content")
            ?: document.selectFirst(".dizi-aciklama, .aciklama, .ozet")?.text()
            ?: requestedDocument.selectFirst("meta[name=description]")?.attr("content")

        val seriesDocuments = mutableListOf<org.jsoup.nodes.Document>()
        val pageUrls = document.select("a[href]").mapNotNull { link ->
            val href = link.attr("href")
            val pageNumber = Regex("""/sayfa-(\d+)""")
                .find(href)?.groupValues?.getOrNull(1)?.toIntOrNull()
            if (pageNumber != null && pageNumber > 0) {
                pageNumber to fixUrl(href)
            } else {
                null
            }
        }.distinctBy { it.first }.sortedBy { it.first }

        seriesDocuments.add(document)
        pageUrls.forEach { (_, pageUrl) ->
            runCatching {
                app.get(pageUrl, headers = pageHeaders()).document
            }.getOrNull()?.let(seriesDocuments::add)
        }

        val episodeLinks = if (hasSeriesArchive) {
            seriesDocuments
                .flatMap { getSeriesEpisodeLinks(it, seriesUrl) }
                .distinctBy { it.first }
        } else {
            emptyList()
        }

        val episodes = episodeLinks.map { (episodeUrl, episodeTitle, episodePoster) ->
            val titleSeason = seasonRegex.find(episodeTitle)
                ?.groupValues?.getOrNull(1)?.toIntOrNull()
            val titleEpisode = episodeRegex.find(episodeTitle)
                ?.groupValues?.getOrNull(1)?.toIntOrNull()
            val slug = episodeUrl.substringBefore("?").substringAfterLast("/")
            val slugMatch = Regex(
                """(?:^|[-_])(\d+)[-_]sezon[-_](\d+)[-_]bolum(?:[-_.]|$)""",
                RegexOption.IGNORE_CASE
            ).find(slug)
            val season = titleSeason ?: slugMatch?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 1
            val number = titleEpisode ?: slugMatch?.groupValues?.getOrNull(2)?.toIntOrNull()
            newEpisode(episodeUrl) {
                name = episodeTitle
                this.season = season
                this.episode = number
                posterUrl = episodePoster ?: poster?.takeIf { it.isNotBlank() }?.let { fixUrl(it) }
            }
        }.sortedWith(
            compareBy<Episode> { it.season ?: 1 }
                .thenBy { it.episode ?: Int.MAX_VALUE }
        ).toMutableList()

        if (episodes.isEmpty() && isEpisodePage) {
            episodes.add(newEpisode(url) {
                name = episodePageTitle
                this.season = currentSeason ?: 1
                this.episode = currentEpisode
                this.description = description
                posterUrl = poster?.takeIf { it.isNotBlank() }?.let { fixUrl(it) }
            })
        }

        if (episodes.isEmpty()) {
            throw ErrorLoadingException("DDizi sayfasında bölüm bağlantısı bulunamadı.")
        }

        episodes.forEach { episodeItem ->
            if (episodeItem.posterUrl.isNullOrBlank()) {
                episodeItem.posterUrl = poster?.takeIf { it.isNotBlank() }?.let { fixUrl(it) }
            }
        }

        return newTvSeriesLoadResponse(seriesTitle, seriesUrl, TvType.TvSeries, episodes) {
            val availableSeasons = episodes.mapNotNull { it.season }.distinct().sorted()
            addSeasonNames(
                availableSeasons.map { seasonNumber ->
                    SeasonData(season = seasonNumber, name = "$seasonNumber. Sezon")
                }
            )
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
