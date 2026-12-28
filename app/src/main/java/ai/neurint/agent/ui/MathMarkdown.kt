package ai.neurint.agent.ui

private val LIST_MARKER = Regex("""^\s*(?:[-*+]|\d+[.)])\s+""")
private val MARKS_ONLY = Regex("""\s*[-=*+|: ]+""")

/**
 * Rewrites `\(x\)` to `$x$` and `\[x\]` to a `$$` block, the delimiters the Markdown library reads. Leaves code alone.
 *
 * While [streaming], a longer [s] only ever adds to the end of the result: the library draws the whole message again if earlier text
 * changes. For the same reason a last line made only of marks is held back, because one more character decides whether it is a list item, a table row or an underline that makes a heading.
 */
fun normalizeMath(s: String, streaming: Boolean = false): String {
  var end = s.length
  if (streaming) {
    val line = s.lastIndexOf('\n') + 1
    if (line < end && MARKS_ONLY.matches(s.substring(line))) end = line
    if (end > 0 && s[end - 1] == '\\' && (end < 2 || s[end - 2] != '\\')) end--
    while (end > 0 && s[end - 1].isWhitespace()) end-- // `\)` drops spaces, and what follows a blank line decides list spacing
  }
  val out = StringBuilder(end + 32)
  var i = 0
  var fence = false
  var code = false
  while (i < end) {
    val c = s[i]
    if (c == '`') {
      var n = 1
      while (i + n < end && s[i + n] == '`') n++
      if (n >= 3) { if (!code) fence = !fence } else if (n == 1 && !fence) code = !code
      out.append(s, i, i + n)
      i += n
      continue
    }
    if (c == '\n') code = false
    if (c != '\\' || fence || code || i + 1 >= end) { out.append(c); i++; continue }
    i += 2
    when (val next = s[i - 1]) {
      '(' -> { out.append('$'); while (i < end && s[i] == ' ') i++ }
      ')' -> { while (out.endsWith(' ')) out.setLength(out.length - 1); out.append('$') }
      '[' -> {
        val line = out.substring(out.lastIndexOf('\n') + 1)
        // keep the formula inside its list item
        if (line.isNotBlank()) out.append('\n').append(" ".repeat(LIST_MARKER.find(line)?.value?.length ?: line.indexOfFirst { it != ' ' }))
        out.append("$$")
      }
      ']' -> {
        out.append("$$")
        while (i < end && s[i] == ' ') i++
        if (i < end && s[i] != '\n') out.append('\n')
      }
      else -> out.append(c).append(next)
    }
  }
  return out.toString()
}
