package ai.neurint.agent.data

import kotlin.math.ln

/** Finds what matters for a question in a long text. Models seldom look further by themselves. */
object Passages {
  const val PART = 4000 // characters, about 1,000 tokens; the parts of read_file
  private const val CHUNK = 700
  private val word = Regex("[\\p{L}\\p{N}]{3,}")
  private fun stems(text: String) = word.findAll(text.lowercase()).map { it.value.take(6) } // key and keys, rent and rental

  private class Chunk(val from: Int, val to: Int)

  private fun chunks(text: String): List<Chunk> = buildList {
    var at = 0
    while (at < text.length) {
      var end = minOf(at + CHUNK, text.length)
      if (end < text.length) { val line = text.lastIndexOf('\n', end); val space = text.lastIndexOf(' ', end); end = if (line > at + CHUNK / 3) line + 1 else if (space > at + CHUNK / 3) space + 1 else end }
      add(Chunk(at, end)); at = end
    }
  }

  /**
   * The best matching passages in their order, each with the number of its part, in at most [max] characters. With [start] the beginning comes first.
   * Without it, empty if nothing matches well.
   */
  fun find(text: String, question: String, max: Int, start: Boolean): String {
    val all = chunks(text)
    val wanted = stems(question).toSet()
    val counts = all.map { c -> stems(text.substring(c.from, c.to)).filter { it in wanted }.groupingBy { it }.eachCount() }
    val spread = wanted.associateWith { w -> counts.count { w in it } }
    // Words that are nearly everywhere say nothing.
    val weight = spread.filterValues { it > 0 && it <= maxOf(1, all.size / 5) }.mapValues { ln(1.0 + all.size.toDouble() / it.value) }
    val scores = counts.map { c -> weight.entries.sumOf { (w, v) -> (c[w] ?: 0).let { n -> if (n == 0) 0.0 else v * (1 + 0.2 * minOf(n - 1, 3)) } } }
    val best = scores.maxOrNull() ?: 0.0
    if (!start && best == 0.0) return ""
    val taken = sortedSetOf<Int>()
    var left = max
    fun take(i: Int) { if (i in all.indices && i !in taken && all[i].to - all[i].from <= left) { taken += i; left -= all[i].to - all[i].from } }
    if (start) { var i = 0; while (i < all.size && all[i].to <= (if (best > 0) minOf(max / 4, 2000) else max)) take(i++) }
    for (i in scores.indices.filter { best > 0 && scores[it] >= best * 0.4 }.sortedByDescending { scores[it] }) { if (left < CHUNK) break; take(i); take(i + 1) }
    return buildString {
      var before = -2
      for (i in taken) {
        if (i != before + 1) { if (isNotEmpty()) append("\n[…]\n"); append("[Part ${all[i].from / PART + 1}]\n") }
        append(text, all[i].from, all[i].to); before = i
      }
    }.trim()
  }
}
