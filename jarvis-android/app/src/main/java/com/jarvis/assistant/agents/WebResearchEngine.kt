package com.jarvis.assistant.agents

import com.jarvis.assistant.security.SecretRedactor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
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
    val snippet: String
)

data class SkippedSource(
    val url: String,
    val reason: String
)

data class WebResearchReport(
    val query: String,
    val sources: List<WebSourceDocument>,
    val skippedSources: List<SkippedSource>
) {
    fun toStructuredFactsBlock(): String = buildString {
        appendLine("RETRIEVED WEB SOURCES (verified URLs & raw extracted facts):")
        if (sources.isEmpty()) {
            appendLine("- No accessible public source pages returned extractable facts.")
        } else {
            sources.forEachIndexed { idx, src ->
                appendLine("[Source ${idx + 1}] ${src.title} — ${src.url}")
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
 * Performs real online web research and webpage extraction via OkHttp + Jsoup.
 * Enforces URL validation, per-host robots.txt rules, timeouts, malformed HTML resilience,
 * and refuses to bypass logins, paywalls, or anti-bot protections.
 */
class WebResearchEngine(
    private val httpClient: OkHttpClient = defaultClient(),
    private val searchEndpointUrl: String = DEFAULT_SEARCH_URL,
    private val allowPrivateHostsForTesting: Boolean = false
) {
    private val robotsCache = ConcurrentHashMap<String, RobotsPolicy>()

    suspend fun researchTopic(query: String, maxSources: Int = 3): WebResearchReport = withContext(Dispatchers.IO) {
        val cleanQuery = SecretRedactor.redact(query.trim())
        require(cleanQuery.isNotEmpty()) { "Research query cannot be blank." }

        val skipped = mutableListOf<SkippedSource>()
        val explicitUrls = extractUrlsFromText(cleanQuery)
        val candidateUrls = linkedSetOf<String>()
        candidateUrls.addAll(explicitUrls)

        if (candidateUrls.size < maxSources) {
            val discovered = runCatching { querySearchEngine(cleanQuery, maxSources + 2) }
                .onFailure { err ->
                    skipped.add(
                        SkippedSource(
                            url = searchEndpointUrl,
                            reason = "Search endpoint unavailable: ${SecretRedactor.redact(err.message ?: "error")}"
                        )
                    )
                }
                .getOrDefault(emptyList())
            candidateUrls.addAll(discovered)
        }

        val limitedCandidates = candidateUrls.take((maxSources + 2).coerceAtMost(6))
        val fetchResults = coroutineScope {
            limitedCandidates.map { url ->
                async { fetchSinglePage(url) }
            }.awaitAll()
        }

        val docs = mutableListOf<WebSourceDocument>()
        for (res in fetchResults) {
            when (res) {
                is FetchOutcome.Success -> if (docs.size < maxSources) docs.add(res.doc)
                is FetchOutcome.Skipped -> skipped.add(SkippedSource(res.url, res.reason))
            }
        }

        WebResearchReport(
            query = cleanQuery,
            sources = docs,
            skippedSources = skipped
        )
    }

    suspend fun readUrl(url: String): FetchOutcome = withContext(Dispatchers.IO) {
        fetchSinglePage(url)
    }

    sealed class FetchOutcome {
        data class Success(val doc: WebSourceDocument) : FetchOutcome()
        data class Skipped(val url: String, val reason: String) : FetchOutcome()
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

    private fun fetchSinglePage(rawUrl: String): FetchOutcome {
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

                val parsed = parseHtmlToDocument(trimmed, bodyString)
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

    private fun parseHtmlToDocument(url: String, html: String): WebSourceDocument {
        val doc = Jsoup.parse(html, url)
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
            snippet = snippet
        )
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
            // 0.0.0.0/8 ("this network"), 100.64.0.0/10 (CGNAT), 169.254.0.0/16 (metadata/link-local)
            if (b0 == 0 || (b0 == 100 && b1 in 64..127) || (b0 == 169 && b1 == 254)) {
                return false
            }
        } else if (bytes.size == 16) {
            val b0 = bytes[0].toInt() and 0xFF
            // IPv6 Unique Local Addresses fc00::/7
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
                // More specific bot rules take precedence if declared; otherwise wildcard applies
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
