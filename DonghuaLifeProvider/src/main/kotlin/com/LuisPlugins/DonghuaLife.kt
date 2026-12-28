package com.LuisPlugins

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

class DonghuaLifeProvider : MainAPI() {

    override var mainUrl = "https://donghualife.com"
    override var name = "DonghuaLife"
    override val hasMainPage = true
    override var lang = "es-mx"
    override val hasDownloadSupport = true
    override val hasQuickSearch = true
    override val supportedTypes = setOf(TvType.Anime, TvType.AnimeMovie, TvType.OVA)

    private val mapper = ObjectMapper()
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()
    private val seasonEpisodeRegex = Regex("""-(\d+)-(\d+)$""")
    private val yearRegex = Regex("""\b(19|20)\d{2}\b""")
    private val tokenRegex = Regex("""\\?"token\\?"\s*:\s*\\?"(eyJ[^"\\]+)\\?"""")
    private val seasonObjRegex =
        Regex("""\{"id":"[^"]+","slug":"([^"]+)","label":"([^"]+)","coverImage":"[^"]*","isSpecial":(true|false),"episodeCount":(\d+)""")

    // ===== PÁGINA PRINCIPAL =====
    override val mainPage =
        mainPageOf(
            "series?page=" to "Donghuas",
            "series?status=finalizadas&page=" to "Finalizados",
            "peliculas?page=" to "Películas",
        )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        // La paginación de Next.js en donghualife.com es base 1 (page=1, page=2, ...)
        val url = "$mainUrl/${request.data}$page"
        val document = app.get(url).document

        val home = document.select(".poster-grid a.poster-card").mapNotNull { it.animeFromElement() }

        // Si se pide una página > última, el sitio repite la última página;
        // comprobamos el enlace "Sig" dentro de <nav aria-label="Paginación">.
        val hasNext =
            document.selectFirst("nav[aria-label='Paginación'] a:contains(Sig)") != null ||
                document.select("nav[aria-label='Paginación'] a").any {
                    it.attr("href").contains("page=${page + 1}")
                }

        return newHomePageResponse(
            list = HomePageList(name = request.name, list = home, isHorizontalImages = false),
            hasNext = hasNext,
        )
    }

    private fun decodeImageUrl(rawSrc: String?): String? {
        if (rawSrc.isNullOrBlank()) return null
        val cleaned =
            if (rawSrc.contains("/_next/image") && rawSrc.contains("url=")) {
                val encoded = rawSrc.substringAfter("url=").substringBefore("&")
                runCatching { URLDecoder.decode(encoded, "UTF-8") }.getOrDefault(encoded)
            } else {
                rawSrc
            }
        return fixUrlNull(cleaned)
    }

    private fun Element.animeFromElement(): SearchResponse? {
        val rawHref = this.attr("href").trim()
        if (rawHref.isBlank()) return null

        val img = this.selectFirst("img")
        val title =
            this.selectFirst("p.font-black")?.text()?.trim()
                ?: img?.attr("alt")?.trim()
                ?: ""
        if (title.isBlank()) return null

        val posterUrl = decodeImageUrl(img?.attr("src")?.trim())
        val type = if (rawHref.contains("/peliculas/")) TvType.AnimeMovie else TvType.Anime
        val isDub =
            title.contains("Latino", ignoreCase = true) ||
                title.contains("Castellano", ignoreCase = true)

        return newAnimeSearchResponse(title, fixUrl(rawHref), type) {
            this.posterUrl = posterUrl
            addDubStatus(isDub)
        }
    }

    // ===== BÚSQUEDA =====
    override suspend fun search(query: String): List<SearchResponse> {
        val document =
            app.get(
                url = "$mainUrl/series",
                params = mapOf("q" to query),
            ).document
        return document.select(".poster-grid a.poster-card").mapNotNull { it.animeFromElement() }
    }

    // ===== DETALLES =====
    private fun parseJsonOrNull(raw: String): JsonNode? =
        runCatching { mapper.readTree(raw) }.getOrNull()

    private fun extractLdJson(document: Document): JsonNode? {
        return document.select("script[type='application/ld+json']")
            .mapNotNull { script ->
                val node = parseJsonOrNull(script.data().trim()) ?: return@mapNotNull null
                val type = node.path("@type").asText("")
                if (type == "TVSeries" || type == "Movie") node else null
            }
            .firstOrNull()
    }

    private fun JsonNode.textOrNull(field: String): String? =
        path(field).takeIf { !it.isMissingNode && !it.isNull }?.asText()?.trim()?.takeIf { it.isNotBlank() }

    private fun encodePathSegment(segment: String): String =
        URLEncoder.encode(segment, "UTF-8").replace("+", "%20")

    override suspend fun load(url: String): LoadResponse {
        val fixedUrl = fixUrl(url)
        val response = app.get(fixedUrl)
        val html = response.text
        val document = response.document
        val ldJson = extractLdJson(document)

        val title =
            ldJson?.textOrNull("name")
                ?: document.selectFirst("h1")?.text()?.trim()
                ?: document.selectFirst("meta[property='og:title']")
                    ?.attr("content")
                    ?.substringBefore("|")
                    ?.trim()
                ?: "Desconocido"

        val poster =
            fixUrlNull(ldJson?.textOrNull("image"))
                ?: fixUrlNull(document.selectFirst("meta[property='og:image']")?.attr("content"))

        val description =
            ldJson?.textOrNull("description")
                ?: document.selectFirst("meta[property='og:description']")?.attr("content")?.trim()
                ?: document.selectFirst("h3:contains(Sinopsis) + p")?.text()?.trim()

        val ldGenres =
            ldJson?.path("genre")
                ?.takeIf { it.isArray }
                ?.mapNotNull { it.asText().trim().takeIf { g -> g.isNotBlank() } }
                ?.distinct()
        val genreTags =
            ldGenres?.takeIf { it.isNotEmpty() }
                ?: document.select("a[href*='/genres/']")
                    .map { it.text().trim() }
                    .filter { it.isNotBlank() }
                    .distinct()

        val fecha =
            ldJson?.textOrNull("datePublished")?.take(4)?.toIntOrNull()
                ?: yearRegex.find(
                    document.select("span.uppercase").joinToString(" ") { it.text() }
                )?.value?.toIntOrNull()

        if (fixedUrl.contains("/peliculas/")) {
            return newMovieLoadResponse(title, fixedUrl, TvType.AnimeMovie, fixedUrl) {
                posterUrl = poster
                plot = description
                tags = genreTags
                year = fecha
            }
        }

        val statusText =
            document.select("span")
                .firstOrNull {
                    val t = it.text().trim()
                    t.equals("En Emisión", ignoreCase = true) ||
                        t.equals("Finalizado", ignoreCase = true)
                }?.text()?.trim()

        val status =
            when {
                statusText?.contains("En Emisión", ignoreCase = true) == true -> ShowStatus.Ongoing
                statusText?.contains("Finalizado", ignoreCase = true) == true -> ShowStatus.Completed
                else -> null
            }

        val seriesSlug = fixedUrl.substringAfter("/series/").substringBefore("?").substringBefore("/")
        val unescapedRsc = html.replace("\\\"", "\"")
        val seasons =
            seasonObjRegex.findAll(unescapedRsc)
                .map { m ->
                    Triple(
                        m.groupValues[1], // season slug
                        m.groupValues[2], // label
                        m.groupValues[4].toIntOrNull() ?: 0,
                    )
                }
                .distinctBy { it.first }
                .toList()

        val seenEpUrls = mutableSetOf<String>()
        val episodes = mutableListOf<Episode>()
        val seasonNames = mutableListOf<SeasonData>()

        if (seasons.size > 1 && seriesSlug.isNotBlank()) {
            val fetchedBySeason =
                seasons.mapIndexed { index, (seasonSlug, label, _) ->
                    val seasonIndex = index + 1
                    val apiUrl =
                        "$mainUrl/api/series/${encodePathSegment(seriesSlug)}/seasons/${encodePathSegment(seasonSlug)}/episodes"
                    val json = runCatching { app.get(apiUrl).text }.getOrNull()
                    val epArray = json?.let { parseJsonOrNull(it)?.path("episodes") }
                    Triple(seasonIndex, Triple(seasonSlug, label, epArray), index)
                }

            fetchedBySeason.forEach { (seasonIndex, data, _) ->
                val (seasonSlug, label, epArray) = data
                seasonNames.add(SeasonData(seasonIndex, label))
                if (epArray != null && epArray.isArray) {
                    epArray.forEach { epNode ->
                        val epNum = epNode.path("number").asInt(-1).takeIf { it >= 0 } ?: return@forEach
                        val epUrl = fixUrl("/watch/$seasonSlug-$epNum")
                        if (!seenEpUrls.add(epUrl)) return@forEach
                        val epTitle = epNode.textOrNull("title")
                        val epPoster = decodeImageUrl(epNode.textOrNull("image"))
                        episodes.add(
                            newEpisode(epUrl) {
                                this.name = epTitle
                                this.season = seasonIndex
                                this.episode = epNum
                                this.posterUrl = epPoster
                            }
                        )
                    }
                }
            }
        }

        // Fallback o series de una sola temporada: enlaces <a href="/watch/..."> del HTML
        if (episodes.isEmpty()) {
            document.select("a[href^='/watch/']").forEach { link ->
                val rawHref = link.attr("href").trim()
                if (rawHref.isBlank()) return@forEach

                val epUrl = fixUrl(rawHref)
                if (!seenEpUrls.add(epUrl)) return@forEach

                val match = seasonEpisodeRegex.find(rawHref)
                val seasonNum = match?.groupValues?.get(1)?.toIntOrNull() ?: 1
                val epNum = match?.groupValues?.get(2)?.toIntOrNull()

                episodes.add(
                    newEpisode(epUrl) {
                        this.season = seasonNum
                        this.episode = epNum
                    }
                )
            }
        }

        episodes.sortWith(compareBy({ it.season ?: 1 }, { it.episode ?: Int.MAX_VALUE }))

        return newAnimeLoadResponse(title, fixedUrl, TvType.Anime) {
            addEpisodes(DubStatus.Subbed, episodes)
            if (seasonNames.size > 1) {
                this.seasonNames = seasonNames
            }
            posterUrl = poster
            plot = description
            tags = genreTags
            year = fecha
            showStatus = status
        }
    }

    // ===== EXTRACCIÓN DE VIDEOS =====
    private suspend fun resolveTokenUrl(
        token: String,
        headers: Map<String, String>,
    ): String? {
        suspend fun requestSource(tok: String): String? {
            val body = """{"token":"$tok"}""".toRequestBody(jsonMediaType)
            val resp =
                app.post(
                    url = "$mainUrl/api/player/source",
                    headers = headers,
                    requestBody = body,
                )
            return if (resp.isSuccessful) {
                parseJsonOrNull(resp.text)?.textOrNull("url")
            } else {
                null
            }
        }

        requestSource(token)?.let { return it }

        // Si el token expiró, intenta refrescarlo igual que el reproductor del sitio
        val refreshBody = """{"token":"$token"}""".toRequestBody(jsonMediaType)
        val refreshResp =
            app.post(
                url = "$mainUrl/api/player/refresh",
                headers = headers,
                requestBody = refreshBody,
            )
        val newToken =
            if (refreshResp.isSuccessful) {
                parseJsonOrNull(refreshResp.text)?.textOrNull("token")
            } else {
                null
            }
        if (!newToken.isNullOrBlank()) {
            return requestSource(newToken)
        }
        return null
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val dataFix = data.replace("ñ", "%C3%B1").replace("Ñ", "%C3%91")
        val pageHeaders =
            mapOf(
                "User-Agent" to USER_AGENT,
                "Referer" to mainUrl,
            )
        val apiHeaders =
            mapOf(
                "User-Agent" to USER_AGENT,
                "Content-Type" to "application/json",
                "Origin" to mainUrl,
                "Referer" to dataFix,
            )

        val html = app.get(dataFix, headers = pageHeaders).text
        val tokens = tokenRegex.findAll(html).map { it.groupValues[1] }.distinct().toList()

        val foundAny = AtomicBoolean(false)
        val emittedUrls = ConcurrentHashMap<String, Boolean>()
        val emit: (ExtractorLink) -> Unit = { link ->
            foundAny.set(true)
            callback(link)
        }

        tokens.amap { token ->
            val rawUrl = resolveTokenUrl(token, apiHeaders) ?: return@amap
            val videoUrl = rawUrl.replace("\\/", "/").replace("\\u0026", "&").trim()
            if (!videoUrl.startsWith("http") || emittedUrls.putIfAbsent(videoUrl, true) != null) {
                return@amap
            }

            when {
                videoUrl.contains("rumble.com", ignoreCase = true) ->
                    RumbleExtractor().getUrl(videoUrl, dataFix)?.forEach(emit)
                videoUrl.contains("odysee.com", ignoreCase = true) ->
                    OdyseeExtractor().getUrl(videoUrl, dataFix)?.forEach(emit)
                videoUrl.contains("streamable.com", ignoreCase = true) ->
                    Stremeable().getUrl(videoUrl, dataFix)?.forEach(emit)
                else ->
                    loadExtractor(videoUrl, dataFix, subtitleCallback, emit)
            }
        }

        return foundAny.get()
    }
}
