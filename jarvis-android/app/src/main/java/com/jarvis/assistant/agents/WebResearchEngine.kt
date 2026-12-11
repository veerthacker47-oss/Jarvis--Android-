package com.jarvis.assistant.agents

import com.jarvis.assistant.research.SearchSettingsRepository
import com.jarvis.assistant.security.SecretRedactor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.jsoup.Jsoup
import java.io.IOException
import java.net.InetAddress
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

data class WebSourceDocument(
    val url: String,
    val title: String,
    val retrievedFacts: List<String>,
    val snippet: String,
    val publishedDate: String = "",
    val providerUsed: String = "Jsoup"
)

data class SkippedSource(
    val url: String,
    val reason: String
)

data class WebResearchReport(
    val query: String,
    val sources: List<WebSourceDocument>,
    val skippedSources: List<SkippedSource>,
    val searchProviderUsed: String = "DuckDuckGo / Jsoup"
) {
    fun toStructuredFactsBlock(): String = buildString {
        appendLine("RETRIEVED WEB SOURCES ($searchProviderUsed — verified URLs & extracted facts):")
        if (sources.isEmpty()) {
            appendLine("- No accessible public source pages returned extractable facts.")
        } else {
            sources.forEachIndexed { idx, src ->
                val dateNote = if (src.publishedDate.isNotBlank()) " (Published: ${src.publishedDate})" else ""
                appendLine("[Source ${idx + 1}] ${src.title}$dateNote — ${src.url}")
                src.retrievedFacts.take(5).forEach { fact ->
                    appendLine("  • $fact")
                }
            }
        }
        if (skippedSources.isNotEmpty()) {
            appendLine("SKIPPED / RESTRICTED SOURCES:")
            skippedSources.forEach { skipped ->
                appendLine("- ${skipped.url}: ${skipped.reason}")
            }
        }
    }.trim()
}

/**
 * Performs real online web research and webpage extraction via Tavily Search API (optional key),
 * Brave Search API (optional key), and DuckDuckGo HTML + Jsoup fallback.
 * Enforces URL validation, SSRF checks, per-host robots.txt rules, timeouts, and refuses
 * to bypass logins, paywalls, or anti-bot protections.
 */
class WebResearchEngine(
    private val httpClient: OkHttpClient = defaultClient(),
    private val searchEndpointUrl: String = DEFAULT_SEARCH_URL,
    private val allowPrivateHostsForTesting: Boolean = false,
    private val searchSettings: SearchSettingsRepository? = null
) {
    private val robotsCache = ConcurrentHashMap<String, RobotsPolicy>()
    private val json = Json { ignoreUnknownKeys = true }

    private data class SearchCandidateHit(
        val url: String,
        val titleHint: String = "",
        val snippetHint: String = "",
        val publishedDate: String = "",
        val providerName: String = "DuckDuckGo"
    )

    suspend fun researchTopic(
        query: String,
        maxSources: Int = 3,
        onActivityEvent: ((String) -> Unit)? = null
    ): WebResearchReport = withContext(Dispatchers.IO) {
        val cleanQuery = SecretRedactor.redact(query.trim())
        require(cleanQuery.isNotEmpty()) { "Research query cannot be blank." }

        val skipped = mutableListOf<SkippedSource>()
        val explicitUrls = extractUrlsFromText(cleanQuery)
        val candidateHits = linkedMapOf<String, SearchCandidateHit>()
        for (url in explicitUrls) {
            candidateHits[url] = SearchCandidateHit(url = url, providerName = "Direct URL")
        }

        var providerUsed = "DuckDuckGo / Jsoup"
        if (candidateHits.size < maxSources) {
            val discovery = discoverSearchCandidates(
                query = cleanQuery,
                limit = maxSources + 3,
                skipped = skipped,
                onActivityEvent = onActivityEvent
            )
            providerUsed = discovery.first
            for (hit in discovery.second) {
                if (!candidateHits.containsKey(hit.url)) {
                    candidateHits[hit.url] = hit
                }
            }
        }

        val limitedCandidates = candidateHits.values.take((maxSources + 3).coerceAtMost(7))
        onActivityEvent?.invoke("Inspecting ${limitedCandidates.size} candidate webpage(s) via $providerUsed...")
        val fetchResults = coroutineScope {
            limitedCandidates.map { hit ->
                async { hit to fetchSinglePage(hit.url, hit.providerName) }
            }.awaitAll()
        }

        val docs = mutableListOf<WebSourceDocument>()
        for ((hit, res) in fetchResults) {
            when (res) {
                is FetchOutcome.Success -> if (docs.size < maxSources) {
                    val mergedDate = res.doc.publishedDate.ifBlank { hit.publishedDate }
                    docs.add(res.doc.copy(publishedDate = mergedDate, providerUsed = hit.providerName))
                }
                is FetchOutcome.Skipped -> {
                    // If a search API already gave us a verified snippet when the host blocked scrapers, keep honest note + snippet if substantial
                    if (hit.snippetHint.length >= 60 && docs.size < maxSources && hit.providerName != "DuckDuckGo") {
                        docs.add(
                            WebSourceDocument(
                                url = hit.url,
                                title = hit.titleHint.ifBlank { hit.url },
                                retrievedFacts = listOf("${hit.snippetHint} (Full page restricted: ${res.reason})"),
                                snippet = hit.snippetHint.take(240),
                                publishedDate = hit.publishedDate,
                                providerUsed = "${hit.providerName} (snippet)"
                            )
                        )
                    } else {
                        skipped.add(SkippedSource(res.url, res.reason))
                    }
                }
            }
        }

        WebResearchReport(
            query = cleanQuery,
            sources = docs,
            skippedSources = skipped,
            searchProviderUsed = providerUsed
        )
    }

    suspend fun readUrl(url: String): FetchOutcome = withContext(Dispatchers.IO) {
        fetchSinglePage(url, "Direct URL")
    }

    sealed class FetchOutcome {
        data class Success(val doc: WebSourceDocument) : FetchOutcome()
        data class Skipped(val url: String, val reason: String) : FetchOutcome()
    }

    private fun discoverSearchCandidates(
        query: String,
        limit: Int,
        skipped: MutableList<SkippedSource>,
        onActivityEvent: ((String) -> Unit)?
    ): Pair<String, List<SearchCandidateHit>> {
        // Skip API providers during unit tests overriding searchEndpointUrl
        val usingCustomTestEndpoint = searchEndpointUrl != DEFAULT_SEARCH_URL

        if (!usingCustomTestEndpoint && searchSettings != null) {
            val tavilyKey = searchSettings.getTavilyApiKey()
            if (!tavilyKey.isNullOrBlank()) {
                onActivityEvent?.invoke("Querying Tavily Search API for \"$query\"...")
                val tavilyRes = runCatching { queryTavilyApi(tavilyKey, query, limit) }
                if (tavilyRes.isSuccess && tavilyRes.getOrThrow().isNotEmpty()) {
                    return "Tavily Search API" to tavilyRes.getOrThrow()
                } else if (tavilyRes.isFailure) {
                    val err = SecretRedactor.redact(tavilyRes.exceptionOrNull()?.message ?: "error")
                    skipped.add(SkippedSource("https://api.tavily.com/search", "Tavily unavailable ($err); falling back"))
                    onActivityEvent?.invoke("Tavily unavailable; checking next search provider...")
                }
            }

            val braveKey = searchSettings.getBraveApiKey()
            if (!braveKey.isNullOrBlank()) {
                onActivityEvent?.invoke("Querying Brave Search API for \"$query\"...")
                val braveRes = runCatching { queryBraveApi(braveKey, query, limit) }
                if (braveRes.isSuccess && braveRes.getOrThrow().isNotEmpty()) {
                    return "Brave Search API" to braveRes.getOrThrow()
                } else if (braveRes.isFailure) {
                    val err = SecretRedactor.redact(braveRes.exceptionOrNull()?.message ?: "error")
                    skipped.add(SkippedSource("https://api.search.brave.com", "Brave Search unavailable ($err); falling back"))
                    onActivityEvent?.invoke("Brave Search unavailable; falling back to DuckDuckGo...")
                }
            }
        }

        onActivityEvent?.invoke("Searching DuckDuckGo HTML for \"$query\"...")
        val urls = runCatching { querySearchEngine(query, limit) }
            .onFailure { err ->
                skipped.add(
                    SkippedSource(
                        url = searchEndpointUrl,
                        reason = "Search endpoint unavailable: ${SecretRedactor.redact(err.message ?: "error")}"
                    )
                )
            }
            .getOrDefault(emptyList())
        return "DuckDuckGo / Jsoup" to urls.map { SearchCandidateHit(url = it, providerName = "DuckDuckGo") }
    }

    private fun queryTavilyApi(apiKey: String, query: String, limit: Int): List<SearchCandidateHit> {
        val body = buildJsonObject {
            put("api_key", apiKey)
            put("query", query)
            put("search_depth", "basic")
            put("max_results", limit.coerceIn(1, 10))
            put("include_answer", false)
        }
        val req = Request.Builder()
            .url("https://api.tavily.com/search")
            .header("Content-Type", "application/json")
            .header("User-Agent", USER_AGENT)
            .post(body.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()

        executeWithSafeRedirects(req).use { res ->
            val raw = res.body?.string().orEmpty()
            if (!res.isSuccessful) {
                throw IOException("Tavily returned HTTP ${res.code}")
            }
            val root = json.parseToJsonElement(raw).jsonObject
            val results = root["results"]?.jsonArray ?: return emptyList()
            val hits = mutableListOf<SearchCandidateHit>()
            for (el in results) {
                val obj = el.jsonObject
                val url = obj["url"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                if (url.startsWith("http://") || url.startsWith("https://")) {
                    hits.add(
                        SearchCandidateHit(
                            url = url,
                            titleHint = obj["title"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                            snippetHint = obj["content"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                            publishedDate = obj["published_date"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                            providerName = "Tavily"
                        )
                    )
                }
            }
            return hits
        }
    }

    private fun queryBraveApi(apiKey: String, query: String, limit: Int): List<SearchCandidateHit> {
        val encoded = URLEncoder.encode(query, Charsets.UTF_8.name())
        val req = Request.Builder()
            .url("https://api.search.brave.com/res/v1/web/search?q=$encoded&count=${limit.coerceIn(1, 10)}")
            .header("Accept", "application/json")
            .header("X-Subscription-Token", apiKey)
            .header("User-Agent", USER_AGENT)
            .get()
            .build()

        executeWithSafeRedirects(req).use { res ->
            val raw = res.body?.string().orEmpty()
            if (!res.isSuccessful) {
                throw IOException("Brave returned HTTP ${res.code}")
            }
            val root = json.parseToJsonElement(raw).jsonObject
            val results = root["web"]?.jsonObject?.get("results")?.jsonArray ?: return emptyList()
            val hits = mutableListOf<SearchCandidateHit>()
            for (el in results) {
                val obj = el.jsonObject
                val url = obj["url"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                if (url.startsWith("http://") || url.startsWith("https://")) {
                    hits.add(
                        SearchCandidateHit(
                            url = url,
                            titleHint = obj["title"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                            snippetHint = obj["description"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                            publishedDate = obj["age"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                            providerName = "Brave Search"
                        )
                    )
                }
            }
            return hits
        }
    }

    private fun querySearchEngine(query: String, limit: Int): List<String> {
        val searchUri = URI(searchEndpointUrl)
        val encodedQuery = URLEncoder.encode(query, Charsets.UTF_8.name())
        val requestUrl = if (searchEndpointUrl.contains("?")) {
            "$searchEndpointUrl&q=$encodedQuery"
        } else {
            "$searchEndpointUrl?q=$encodedQuery"
        }

        if (!isPermittedTargetHost(searchUri)) {
            throw IOException("Blocked disallowed search host.")
        }

        val req = Request.Builder()
            .url(requestUrl)
            .header("User-Agent", USER_AGENT)
            .header("Accept", "text/html,application/xhtml+xml")
            .build()

        executeWithSafeRedirects(req).use { res ->
            if (!res.isSuccessful) {
                throw IOException("Search returned HTTP ${res.code}")
            }
            val html = res.body?.string().orEmpty()
            val doc = Jsoup.parse(html, requestUrl)
            val urls = linkedSetOf<String>()

            val links = doc.select("a.result__a, a[href]")
            for (el in links) {
                if (urls.size >= limit) break
                val rawHref = el.absUrl("href").ifBlank { el.attr("href") }
                val resolved = unwrapSearchRedirect(rawHref)
                if (resolved.startsWith("http://") || resolved.startsWith("https://")) {
                    val host = runCatching { URI(resolved).host.orEmpty().lowercase() }.getOrDefault("")
                    if (!host.contains("duckduckgo.com")) {
                        urls.add(resolved)
                    }
                }
            }
            return urls.toList()
        }
    }

    private fun fetchSinglePage(rawUrl: String, providerUsed: String): FetchOutcome {
        val trimmed = rawUrl.trim()
        val uri = runCatching { URI(trimmed) }.getOrNull()
            ?: return FetchOutcome.Skipped(trimmed, "Malformed URL")

        val scheme = uri.scheme?.lowercase()
        if (scheme != "http" && scheme != "https") {
            return FetchOutcome.Skipped(trimmed, "Unsupported URL scheme (only http/https permitted)")
        }

        if (!isPermittedTargetHost(uri)) {
            return FetchOutcome.Skipped(trimmed, "Blocked private or local network address")
        }

        val path = uri.rawPath?.ifBlank { "/" } ?: "/"
        val robots = fetchRobotsPolicy(uri)
        if (!robots.isAllowed(path)) {
            return FetchOutcome.Skipped(trimmed, "Disallowed by site robots.txt")
        }

        val req = Request.Builder()
            .url(trimmed)
            .header("User-Agent", USER_AGENT)
            .header("Accept", "text/html,text/plain;q=0.9")
            .build()

        return try {
            executeWithSafeRedirects(req).use { response ->
                when (response.code) {
                    401, 403 -> return@use FetchOutcome.Skipped(
                        trimmed,
                        "Access restricted (HTTP ${response.code}); refusing to bypass authentication or protection"
                    )
                    429 -> return@use FetchOutcome.Skipped(trimmed, "Rate-limited by website (HTTP 429)")
                    in 400..599 -> return@use FetchOutcome.Skipped(trimmed, "Unavailable (HTTP ${response.code})")
                }

                val contentType = response.header("Content-Type").orEmpty().lowercase()
                if (contentType.isNotBlank() &&
                    !contentType.contains("text/html") &&
                    !contentType.contains("application/xhtml") &&
                    !contentType.contains("text/plain")
                ) {
                    return@use FetchOutcome.Skipped(trimmed, "Unsupported content type ($contentType)")
                }

                val bodyString = response.body?.string().orEmpty().take(MAX_HTML_BYTES)
                if (bodyString.isBlank()) {
                    return@use FetchOutcome.Skipped(trimmed, "Empty response body")
                }

                if (looksLikeAccessChallenge(bodyString)) {
                    return@use FetchOutcome.Skipped(
                        trimmed,
                        "Login wall or anti-bot verification page detected; skipped"
                    )
                }

                val parsed = parseHtmlToDocument(trimmed, bodyString, providerUsed)
                if (parsed.retrievedFacts.isEmpty()) {
                    FetchOutcome.Skipped(trimmed, "No readable text extracted from page")
                } else {
                    FetchOutcome.Success(parsed)
                }
            }
        } catch (e: IOException) {
            FetchOutcome.Skipped(trimmed, "Network/timeout error: ${SecretRedactor.redact(e.message ?: "timeout")}")
        } catch (e: Exception) {
            FetchOutcome.Skipped(trimmed, "Malformed page content: ${SecretRedactor.redact(e.message ?: "parse error")}")
        }
    }

    private fun parseHtmlToDocument(url: String, html: String, providerUsed: String): WebSourceDocument {
        val doc = Jsoup.parse(html, url)
        val publishedDate = extractPublishedDate(doc, html)
        doc.select("script, style, noscript, nav, footer, aside, svg, form").remove()

        val title = doc.title().trim().ifEmpty { url }
        val metaDescription = doc.selectFirst("meta[name=description]")?.attr("content")?.trim().orEmpty()

        val extractedLines = linkedSetOf<String>()
        if (metaDescription.length >= 25) {
            extractedLines.add(metaDescription)
        }

        val blocks = doc.select("article p, main p, p, h1, h2, li")
        for (el in blocks) {
            if (extractedLines.size >= 8) break
            val clean = el.text().replace(Regex("""\s+"""), " ").trim()
            if (clean.length in 35..420) {
                extractedLines.add(clean)
            }
        }

        if (extractedLines.isEmpty()) {
            val fallbackText = doc.body()?.text().orEmpty().replace(Regex("""\s+"""), " ").trim()
            if (fallbackText.length >= 25) {
                extractedLines.add(fallbackText.take(400))
            }
        }

        val facts = extractedLines.toList()
        val snippet = facts.firstOrNull().orEmpty().take(240)
        return WebSourceDocument(
            url = url,
            title = title,
            retrievedFacts = facts,
            snippet = snippet,
            publishedDate = publishedDate,
            providerUsed = providerUsed
        )
    }

    private fun extractPublishedDate(doc: org.jsoup.nodes.Document, rawHtml: String): String {
        val metaCandidates = listOf(
            "meta[property=article:published_time]",
            "meta[property=og:updated_time]",
            "meta[name=pubdate]",
            "meta[name=publishdate]",
            "meta[name=date]"
        )
        for (selector in metaCandidates) {
            val content = doc.selectFirst(selector)?.attr("content")?.trim()
            if (!content.isNullOrBlank()) {
                return content.take(24)
            }
        }
        val timeEl = doc.selectFirst("time[datetime]")?.attr("datetime")?.trim()
        if (!timeEl.isNullOrBlank()) {
            return timeEl.take(24)
        }
        val jsonLdMatch = Regex(""""datePublished"\s*:\s*"([^"]{4,30})"""").find(rawHtml)
        return jsonLdMatch?.groupValues?.getOrNull(1)?.trim().orEmpty().take(24)
    }

    private fun fetchRobotsPolicy(uri: URI): RobotsPolicy {
        val authority = "${uri.scheme}://${uri.authority}"
        robotsCache[authority]?.let { return it }

        val robotsUrl = "$authority/robots.txt"
        val req = Request.Builder()
            .url(robotsUrl)
            .header("User-Agent", USER_AGENT)
            .build()

        val policy = runCatching {
            executeWithSafeRedirects(req).use { res ->
                if (!res.isSuccessful) {
                    RobotsPolicy.ALLOW_ALL
                } else {
                    RobotsPolicy.parse(res.body?.string().orEmpty())
                }
            }
        }.getOrDefault(RobotsPolicy.ALLOW_ALL)

        robotsCache[authority] = policy
        return policy
    }

    private fun executeWithSafeRedirects(
        initialRequest: Request,
        maxRedirects: Int = MAX_REDIRECTS
    ): okhttp3.Response {
        var currentReq = initialRequest
        var hop = 0
        while (true) {
            val currentUri = currentReq.url.toUri()
            val scheme = currentUri.scheme?.lowercase()
            if ((scheme != "http" && scheme != "https") || !isPermittedTargetHost(currentUri)) {
                throw IOException("Blocked disallowed redirect or private host target: $currentUri")
            }

            val response = httpClient.newCall(currentReq).execute()
            val finalUri = response.request.url.toUri()
            if (!isPermittedTargetHost(finalUri)) {
                response.close()
                throw IOException("Blocked redirect into private/restricted host: $finalUri")
            }

            if (response.code in REDIRECT_CODES) {
                val location = response.header("Location")?.trim()
                response.close()
                if (location.isNullOrEmpty() || hop >= maxRedirects) {
                    throw IOException("Too many or malformed redirects (${response.code})")
                }
                val resolvedUri = runCatching { currentUri.resolve(location) }.getOrNull()
                    ?: throw IOException("Malformed redirect URI: $location")
                val nextScheme = resolvedUri.scheme?.lowercase()
                if ((nextScheme != "http" && nextScheme != "https") || !isPermittedTargetHost(resolvedUri)) {
                    throw IOException("Blocked SSRF redirect to disallowed target: $resolvedUri")
                }
                currentReq = Request.Builder()
                    .url(resolvedUri.toString())
                    .header("User-Agent", USER_AGENT)
                    .header("Accept", currentReq.header("Accept") ?: "text/html,text/plain;q=0.9")
                    .build()
                hop++
                continue
            }
            return response
        }
    }

    private fun isPermittedTargetHost(uri: URI): Boolean {
        val host = uri.host?.trim()?.lowercase() ?: return false
        if (allowPrivateHostsForTesting) return true
        if (host == "localhost" || host.endsWith(".local") || host.endsWith(".internal")) return false
        val addresses = runCatching { InetAddress.getAllByName(host) }.getOrNull()
            ?.takeIf { it.isNotEmpty() }
            ?: return false
        return addresses.all { addr -> isPublicRoutableAddress(addr) }
    }

    private fun isPublicRoutableAddress(addr: InetAddress): Boolean {
        if (addr.isAnyLocalAddress ||
            addr.isLoopbackAddress ||
            addr.isLinkLocalAddress ||
            addr.isSiteLocalAddress ||
            addr.isMulticastAddress
        ) {
            return false
        }
        val bytes = addr.address
        if (bytes.size == 4) {
            val b0 = bytes[0].toInt() and 0xFF
            val b1 = bytes[1].toInt() and 0xFF
            if (b0 == 0 || (b0 == 100 && b1 in 64..127) || (b0 == 169 && b1 == 254)) {
                return false
            }
        } else if (bytes.size == 16) {
            val b0 = bytes[0].toInt() and 0xFF
            if ((b0 and 0xFE) == 0xFC) {
                return false
            }
        }
        return true
    }

    private fun unwrapSearchRedirect(rawUrl: String): String {
        if (!rawUrl.contains("uddg=")) return rawUrl
        val after = rawUrl.substringAfter("uddg=").substringBefore("&")
        return runCatching { URLDecoder.decode(after, Charsets.UTF_8.name()) }.getOrDefault(rawUrl)
    }

    private fun looksLikeAccessChallenge(body: String): Boolean {
        val sample = body.take(4096).lowercase()
        return sample.contains("cf-browser-verification") ||
            sample.contains("verify you are human") ||
            sample.contains("enable javascript and cookies to continue") ||
            sample.contains("please complete the security check")
    }

    private fun extractUrlsFromText(text: String): List<String> {
        return Regex("""https?://[^\s<>"'\)]+""")
            .findAll(text)
            .map { it.value.trimEnd('.', ',', ';') }
            .distinct()
            .toList()
    }

    private class RobotsPolicy(
        private val disallowedPrefixes: List<String>
    ) {
        fun isAllowed(path: String): Boolean {
            val normalized = if (path.startsWith("/")) path else "/$path"
            for (rule in disallowedPrefixes) {
                if (rule == "/" || (rule.isNotEmpty() && normalized.startsWith(rule))) {
                    return false
                }
            }
            return true
        }

        companion object {
            val ALLOW_ALL = RobotsPolicy(emptyList())

            fun parse(raw: String): RobotsPolicy {
                val starRules = mutableListOf<String>()
                val botRules = mutableListOf<String>()
                var currentAgent: String? = null

                for (rawLine in raw.lineSequence()) {
                    val clean = rawLine.substringBefore('#').trim()
                    if (clean.isEmpty()) continue
                    val parts = clean.split(":", limit = 2)
                    if (parts.size < 2) continue
                    val directive = parts[0].trim().lowercase()
                    val value = parts[1].trim()

                    when (directive) {
                        "user-agent" -> currentAgent = value.lowercase()
                        "disallow" -> if (value.isNotEmpty()) {
                            when (currentAgent) {
                                "*" -> starRules.add(value)
                                "jarvisresearchbot" -> botRules.add(value)
                            }
                        }
                    }
                }
                val effective = if (botRules.isNotEmpty()) botRules else starRules
                return RobotsPolicy(effective)
            }
        }
    }

    companion object {
        private const val USER_AGENT = "JarvisResearchBot/1.0 (+Android; polite-reader)"
        private const val DEFAULT_SEARCH_URL = "https://html.duckduckgo.com/html/"
        private const val MAX_HTML_BYTES = 250_000
        private const val TIMEOUT_SEC = 12L
        private const val MAX_REDIRECTS = 4
        private val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)

        fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(TIMEOUT_SEC, TimeUnit.SECONDS)
            .readTimeout(TIMEOUT_SEC, TimeUnit.SECONDS)
            .writeTimeout(TIMEOUT_SEC, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }
}
