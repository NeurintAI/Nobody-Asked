package ai.neurint.agent.tools

import kotlinx.serialization.json.*

/** The web pages that tools really returned, kept by the app: a model may name sources that it never opened. */
class Sources {
    private val opened = linkedMapOf<String, String>() // compared form to address: found by a search, or read
    private val known = mutableSetOf<String>() // also addresses in the user's text or inside pages
    /** Another tool, such as a skill, returned something. */
    private var other = false

    val none get() = opened.isEmpty()

    /** Addresses that the user or the task gave may be repeated, but are not sources. */
    fun given(text: String) { address.findAll(text).forEach { known += key(it.value) } }

    fun add(call: Call, result: JsonObject) {
        if (result.failed) return
        val text = result.toString()
        given(text)
        when (call.name) {
            "web_search" -> field.findAll(text).forEach { open(it.groupValues[1]) }
            "read_page" -> open(call["url"])
            else -> other = true
        }
    }

    fun add(helper: Sources) {
        opened += helper.opened
        known += helper.known
        other = other || helper.other
    }

    private fun open(url: String) {
        if (url.isBlank()) return
        opened.putIfAbsent(key(url), url)
        known += key(url)
    }

    /** Turns links to pages that nobody opened into plain text. */
    fun unlink(text: String) = link.replace(text) { if (key(it.groupValues[2]) in known) it.value else it.groupValues[1] }

    /** The same for addresses without a link; only for finished text. */
    fun clean(text: String) = address.replace(unlink(text)) { m ->
        val end = m.value.trimEnd('.', ',', ';', ':', '!', '?', '*', '_')
        if (key(end) in known) m.value else "[address removed: never opened]" + m.value.substring(end.length)
    }

    /** What a helper hands back: its text, and what the app knows about where it came from. */
    fun report(text: String) = buildJsonObject {
        put("result", clean(text).ifBlank { "(no result)" })
        if (!none) putJsonArray("pages_seen") { opened.values.take(5).forEach { add(it) } }
        else if (!other) put("warning", UNCHECKED)
    }

    companion object {
        const val UNCHECKED = "This helper opened no web page, so the result is from memory and unchecked. Ignore any source it names. " +
            "Tell the user that it was not looked up, and do not call it confirmed, verified or official."
        private val address = Regex("https?://[^\\s\"\\\\<>()\\[\\]`]+")
        private val link = Regex("\\[([^\\[\\]\n]*)]\\((https?://(?:[^\\s()]|\\([^\\s()]*\\))+)\\)")
        private val field = Regex("url\\\\*\"\\s*:\\s*\\\\*\"(https?://[^\"\\\\]+)")

        private fun key(url: String) = url.trimEnd('.', ',', ';', ':', '!', '?', '*', '_').substringAfter("://").substringBefore('#').substringBefore('(').lowercase().removePrefix("www.").trimEnd('/')
    }
}
