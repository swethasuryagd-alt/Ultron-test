package com.ultron.assistant.ai

import com.ultron.assistant.core.TraceLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import java.util.regex.Pattern

/**
 * Background web search helper.
 * Sends ONLY the search words requested by the owner — no device identifiers or history.
 */
class WebSearchClient(private val trace: TraceLogger) {
    data class SearchResult(
        val title: String,
        val url: String,
        val snippet: String
    )

    private val client = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    @Volatile
    var lastResults: List<SearchResult> = emptyList()
        private set

    suspend fun search(query: String): List<SearchResult> = withContext(Dispatchers.IO) {
        val clean = query.trim()
        if (clean.isEmpty()) return@withContext emptyList()
        val encoded = URLEncoder.encode(clean, "UTF-8")
        val googleUrl = "https://www.google.com/search?q=$encoded"
        val start = System.currentTimeMillis()
        val found = mutableListOf<SearchResult>()

        try {
            // Query DuckDuckGo HTML endpoint with only the search words for clean link extraction
            val req = Request.Builder()
                .url("https://html.duckduckgo.com/html/?q=$encoded")
                .header("User-Agent", "Mozilla/5.0 (Android 14; Mobile) UltronAssistant/1.0")
                .get()
                .build()
            client.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) {
                    val html = resp.body?.string().orEmpty()
                    found.addAll(parseDdgHtml(html))
                }
            }
        } catch (e: Exception) {
            trace.log("Action", "Search fetch fallback", errorText = e.message.orEmpty())
        }

        if (found.isEmpty()) {
            found.add(
                SearchResult(
                    title = "Google Search: $clean",
                    url = googleUrl,
                    snippet = "Tap to view live Google search results for \"$clean\"."
                )
            )
        } else {
            // Ensure direct Google search link is always accessible at the end
            found.add(
                SearchResult(
                    title = "Open all results on Google",
                    url = googleUrl,
                    snippet = "Direct Google results for \"$clean\""
                )
            )
        }

        lastResults = found
        trace.log(
            "Action",
            "Search finished (${found.size} links)",
            durationMs = System.currentTimeMillis() - start
        )
        found
    }

    private fun parseDdgHtml(html: String): List<SearchResult> {
        val list = mutableListOf<SearchResult>()
        val anchorPattern = Pattern.compile(
            "<a[^>]*class=\"result__a\"[^>]*href=\"([^\"]+)\"[^>]*>(.*?)</a>",
            Pattern.DOTALL
        )
        val snippetPattern = Pattern.compile(
            "<a[^>]*class=\"result__snippet\"[^>]*>(.*?)</a>",
            Pattern.DOTALL
        )
        val matcher = anchorPattern.matcher(html)
        val snipMatcher = snippetPattern.matcher(html)

        while (matcher.find() && list.size < 5) {
            val rawHref = matcher.group(1).orEmpty()
            val title = stripHtml(matcher.group(2).orEmpty())
            val snippet = if (snipMatcher.find()) stripHtml(snipMatcher.group(1).orEmpty()) else ""
            val resolvedUrl = unwrapRedirect(rawHref)
            if (title.isNotBlank() && resolvedUrl.startsWith("http")) {
                list.add(SearchResult(title, resolvedUrl, snippet))
            }
        }
        return list
    }

    private fun unwrapRedirect(href: String): String {
        val clean = href.replace("&amp;", "&")
        val marker = "uddg="
        val idx = clean.indexOf(marker)
        if (idx >= 0) {
            val sub = clean.substring(idx + marker.length).substringBefore("&")
            return try {
                URLDecoder.decode(sub, "UTF-8")
            } catch (_: Exception) {
                clean
            }
        }
        return if (clean.startsWith("//")) "https:$clean" else clean
    }

    private fun stripHtml(raw: String): String {
        return raw.replace(Regex("<[^>]+>"), " ")
            .replace("&amp;", "&")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace(Regex("\\s+"), " ")
            .trim()
    }
}
