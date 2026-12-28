package ai.neurint.agent.tools

import ai.neurint.agent.data.Kind
import ai.neurint.agent.data.Permission
import ai.neurint.agent.data.Rule
import ai.neurint.agent.data.WebSearch
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.Inet6Address
import java.net.InetAddress
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.serialization.json.*
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.parser.Parser

/** Everything returned is kept short: the phone reads only ~25-45 tokens a second. */
class SearchTool(private val engine: WebSearch) :
    Tool("web_search", "Searches the live web. Returns titles, addresses and extracts.", listOf(Param("query", "What to search for")), Kind.SEARCH, Permission.SEARCH) {
    override fun sends(call: Call) = Sends("${engine.label}; if it fails also ${WebSearch.entries.first { it != engine }.label} and Wikipedia", call["query"])
    override fun title(call: Call) = call["query"]

    override fun run(call: Call, permit: Permit): JsonObject {
        // The chosen engine first, then the other one (offline, over the free limit, or useless results), then Wikipedia.
        val engines = if (engine == WebSearch.BING) listOf(Web::bing, Web::exa, Web::wikipedia) else listOf(Web::exa, Web::bing, Web::wikipedia)
        val results = Hurry.firstOf(engines.map { search -> { search(call["query"]).ifEmpty { null } } }).orEmpty()
        if (results.isEmpty()) return failure("The search failed or found nothing. Tell the user, or try other words.")
        return buildJsonObject {
            putJsonArray("results") { results.forEach { r -> addJsonObject { r.forEach { (k, v) -> put(k, v) } } } }
        }
    }

    override fun outcome(result: JsonObject) =
        result["results"]?.jsonArray.orEmpty().mapNotNull { it.jsonObject["url"]?.jsonPrimitive?.content }
            .map { it.substringAfter("://").removePrefix("www.").substringBefore('/').substringBefore('?') }.distinct().joinToString(", ")
}

class PageTool :
    Tool("read_page", "Reads a web page and returns the parts that matter for a question.",
        listOf(Param("url", "The address of the page"), Param("question", "What to look for on the page")), Kind.PAGE, Permission.PAGE) {
    override fun target(call: Call) = Rule.scope(Permission.PAGE, call["url"])
    override fun sends(call: Call) = Sends(target(call), call["url"])
    override fun scopes(call: Call) = listOf("on ${target(call)}" to target(call))
    override fun title(call: Call) = call["url"].substringAfter("://").removePrefix("www.")

    override fun run(call: Call, permit: Permit): JsonObject {
        val page = Jsoup.parse(Hurry.within(15_000) { Web.fetch(call["url"]) }, call["url"])
        return buildJsonObject {
            put("title", page.title())
            put("text", Web.relevantText(page, call["question"]).ifEmpty { "The page has no readable text." })
        }
    }

    override fun outcome(result: JsonObject) = result["title"]?.jsonPrimitive?.content.orEmpty()
}

private val deepWords = Regex("\\b(in[- ]depth|deep dive|thorough(ly)?|research|investigate|comprehensive(ly)?)\\b", RegexOption.IGNORE_CASE)

/** The user's own number of searches for a reply, and of pages; the main model and its helpers share it. */
class Allowance(total: Int) {
    private val left = mapOf("web_search" to AtomicInteger(total), "read_page" to AtomicInteger(total))
    val searches get() = left.getValue("web_search").get()
    fun take(tool: String) = left.getValue(tool).getAndUpdate { maxOf(0, it - 1) } > 0

    /** For each of several helpers, so that the first ones do not use up everything. */
    fun share(helpers: Int) = maxOf(1, searches / helpers)
}

/**
 * Limits the web use for one reply: every result has to be read at ~25-45 tokens a second.
 * [limit] and the [shared] allowance come from the user's setting; null leaves it to the question.
 */
class Budget(question: String, private val limit: Int? = null, private val shared: Allowance? = null) {
    val deep = deepWords.containsMatchIn(question)
    private val left = (limit ?: if (deep) 5 else 2).let { mutableMapOf("web_search" to it, "read_page" to it) }
    private val done = mutableSetOf<String>()

    /** Once true, the model must answer: it otherwise keeps asking for more until the rounds run out. */
    var spent = false
        private set

    /** Several searches made at once are the parts of one question, so do not stop halfway. */
    fun expect(searches: Int) {
        if (limit == null && done.isEmpty()) left["web_search"] = maxOf(left.getValue("web_search"), minOf(searches, 4))
    }

    /** The answer to give instead of running the call, or null when it may run. */
    fun refuse(call: Call): JsonObject? {
        val n = left[call.name] ?: return null
        val target = call.args["url"]?.substringBefore('#') ?: call.args["query"]?.lowercase()?.trim()
        if (n == 0) return refusal("No more web use for this question. Answer now with what you have, and say what you could not confirm.")
        if (!done.add("${call.name} $target")) return refusal("You already did this. Use the earlier result.")
        if (shared?.take(call.name) == false) return refusal("No more web use for this question. Answer now with what you have, and say what you could not confirm.")
        left[call.name] = n - 1
        return null
    }

    /** Every search and page may take a round, and the answer takes one. */
    val rounds get() = maxOf(10, 2 * (limit ?: 0) + 3)

    /** Small models stop after one search, so remind them of what a higher limit allows. */
    fun hint(): String {
        val searches = minOf(left.getValue("web_search"), shared?.searches ?: Int.MAX_VALUE)
        return if (limit == null || limit < 3 || spent || done.isEmpty() || searches == 0) ""
        else "\n(You may do up to $searches more ${if (searches == 1) "search" else "searches"}. If something is missing, uncertain or from a single source, search again with other words. Otherwise answer now.)"
    }

    /** No room for more results in the model's memory. */
    fun full(): String {
        spent = true
        return "\n(The memory is nearly full: no more tools. Answer now with what you have.)"
    }

    fun refusal(text: String): JsonObject {
        spent = true
        return failure(text)
    }
}

object Web {
    private const val MAX_BYTES = 3_000_000
    private const val MAX_TEXT = 1800

    // Exa's public search service: no account needed, with a rate limit. Also what the OpenCode agent uses.
    fun exa(query: String) = parseExa(fetch("https://mcp.exa.ai/mcp", exaRequest(query)))

    /** Bing's free feed often answers with pages that have nothing to do with the search, so unrelated ones are dropped. */
    fun bing(query: String) =
        parseBing(fetch("https://www.bing.com/search?format=rss&q=" + URLEncoder.encode(query, "UTF-8"))).filter { related(query, it) }

    fun wikipedia(query: String) =
        parseWikipedia(fetch("https://en.wikipedia.org/w/api.php?action=query&list=search&srlimit=4&format=json&srsearch=" + URLEncoder.encode(query, "UTF-8")))

    /** Whether a result contains at least half of the longer words searched for. */
    fun related(query: String, result: Map<String, String>): Boolean {
        val text = "${result["title"]} ${result["extract"]}".lowercase()
        val words = query.lowercase().split(Regex("[^\\p{L}\\p{N}.]+")).filter { it.length > 3 }
        return words.count { it in text } * 2 >= words.size
    }

    fun parseBing(feed: String): List<Map<String, String>> =
        Jsoup.parse(feed, "", Parser.xmlParser()).select("item").take(5).map {
            mapOf("title" to it.select("title").text(), "url" to it.select("link").text(), "extract" to Jsoup.parse(it.select("description").text()).text().take(400))
        }

    private fun exaRequest(query: String) = buildJsonObject {
        put("jsonrpc", "2.0"); put("id", 1); put("method", "tools/call")
        putJsonObject("params") {
            put("name", "web_search_exa")
            putJsonObject("arguments") { put("query", query); put("objective", query); put("numResults", 4) }
        }
    }.toString()

    fun parseExa(reply: String): List<Map<String, String>> {
        val json = reply.lineSequence().firstOrNull { it.startsWith("data:") }?.substring(5) ?: reply
        val result = Json.parseToJsonElement(json).jsonObject["result"]?.jsonObject ?: error("the search service refused")
        check(result["isError"]?.jsonPrimitive?.booleanOrNull != true) { "the search service refused" }
        val text = result.getValue("content").jsonArray.joinToString("\n\n---\n\n") { it.jsonObject.getValue("text").jsonPrimitive.content }
        return text.split(Regex("\n+---\n+(?=Title: )")).mapNotNull { part ->
            fun field(name: String) = Regex("^$name: (.*)$", RegexOption.MULTILINE).find(part)?.groupValues?.get(1)?.trim()?.takeIf { it != "N/A" }
            val url = field("URL") ?: return@mapNotNull null
            listOfNotNull(
                "title" to field("Title").orEmpty(),
                "url" to url,
                field("Published")?.let { "published" to it.take(10) },
                "extract" to part.substringAfter("Highlights:", "").replace(Regex("\\s+"), " ").trim().take(400),
            ).toMap()
        }.take(4)
    }

    fun parseWikipedia(reply: String): List<Map<String, String>> =
        Json.parseToJsonElement(reply).jsonObject.getValue("query").jsonObject.getValue("search").jsonArray.map { it.jsonObject }.map {
            val title = it.getValue("title").jsonPrimitive.content
            mapOf("title" to title, "url" to "https://en.wikipedia.org/wiki/" + title.replace(' ', '_'), "extract" to Jsoup.parse(it.getValue("snippet").jsonPrimitive.content).text())
        }

    /** The start of the page plus the passages sharing most words with the question, in page order. */
    fun relevantText(page: Document, question: String): String {
        page.select("script,style,noscript,nav,header,footer,aside,form,svg,button,[hidden],[aria-hidden=true]").remove()
        val root = page.selectFirst("article") ?: page.selectFirst("main") ?: page.body()
        val parts =
            root.select("h1,h2,h3,h4,p,li,tr,pre,blockquote,dt,dd")
                .filter { e -> e.parents().none { it !== root && it.normalName() in setOf("li", "tr", "blockquote", "dd") } }
                .map { it.text().trim() }.filter { it.length > 1 }.distinct()
                .ifEmpty { listOf(root.text()) }
                .flatMap { it.chunked(800) }
        val words = question.lowercase().split(Regex("\\W+")).filter { it.length > 2 }.toSet()
        val score = parts.map { p -> p.lowercase().let { t -> words.count { it in t } } }
        val keep = sortedSetOf<Int>()
        var room = MAX_TEXT
        for (i in (parts.indices.take(3) + parts.indices.sortedByDescending { score[it] })) {
            if (i in keep || parts[i].length + 1 > room) continue
            keep += i
            room -= parts[i].length + 1
        }
        return keep.joinToString("\n") { parts[it] }
    }

    fun fetch(address: String, body: String? = null): String {
        var url = URL(address.trim().replaceFirst(Regex("^http://", RegexOption.IGNORE_CASE), "https://"))
        repeat(6) {
            require(url.protocol == "https") { "only https addresses can be read" }
            // A web page must not be able to send the model to devices on the home network.
            require(InetAddress.getAllByName(url.host).all(::isPublic)) { "this address is not on the public internet" }
            val c = url.openConnection() as HttpURLConnection
            try {
                c.instanceFollowRedirects = false
                c.connectTimeout = 10_000
                c.readTimeout = 10_000
                c.setRequestProperty("User-Agent", "Mozilla/5.0 (compatible; NobodyAsked)")
                c.setRequestProperty("Accept", if (body == null) "text/html,application/xhtml+xml,application/xml,text/plain" else "application/json, text/event-stream")
                if (body != null) {
                    c.doOutput = true
                    c.setRequestProperty("Content-Type", "application/json")
                    c.outputStream.use { it.write(body.toByteArray()) }
                }
                val status = c.responseCode
                if (status in 300..399) {
                val next = URL(url, c.getHeaderField("Location") ?: error("the site sent a broken redirect"))
                // Only this site was allowed. Another one needs its own permission.
                check(sameSite(url.host, next.host)) { "this page moved to another site. To read it, call read_page with $next" }
                url = next
                    return@repeat
                }
                check(status == 200) { "the site answered with error $status" }
                val type = c.contentType.orEmpty().lowercase()
                check("text" in type || "xml" in type || "json" in type) { "this is not a text page ($type)" }
                val charset = Regex("charset=\"?([\\w-]+)").find(type)?.groupValues?.get(1)
                val out = ByteArrayOutputStream()
                c.inputStream.use { input ->
                    val buffer = ByteArray(16384)
                    while (out.size() < MAX_BYTES) { val n = input.read(buffer); if (n < 0) break; out.write(buffer, 0, n) }
                }
                return out.toString(runCatching { charset(charset ?: "UTF-8") }.getOrDefault(Charsets.UTF_8).name())
            } finally {
                c.disconnect()
            }
        }
        error("too many redirects")
    }

    fun sameSite(a: String, b: String) = a.lowercase().removePrefix("www.").let { x -> b.lowercase().removePrefix("www.").let { y -> x == y || x.endsWith(".$y") || y.endsWith(".$x") } }

    fun isPublic(a: InetAddress) =
        !(a.isLoopbackAddress || a.isSiteLocalAddress || a.isLinkLocalAddress || a.isAnyLocalAddress || a.isMulticastAddress ||
            (a is Inet6Address && (a.address[0].toInt() and 0xfe) == 0xfc) ||
            (a.address.size == 4 && a.address[0].toInt() == 100 && (a.address[1].toInt() and 0xc0) == 64))
}
