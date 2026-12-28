package ai.neurint.agent.data

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import java.io.File

/** What decides whether a model runs here. */
data class ThisPhone(val chip: String, val features: Set<String>, val memory: Long) {
  /** The engine is compiled for these; without them Android would end the app. All chips with Armv8.6 or later have them, and many before. */
  val runsEngine get() = features.containsAll(listOf("i8mm", "asimddp", "asimdhp"))

  fun fit(offer: Offer): Fit = when {
    !runsEngine -> Fit.No(TOO_OLD)
    memory < offer.memory * 3 / 4 -> Fit.No("Needs a phone with ${gb(offer.memory)} of memory. This one has ${gb(memory)}.")
    memory < offer.memory * 17 / 20 -> Fit.Maybe("Memory will be tight on this phone. It may be slow or stop.")
    offer.chip != null && offer.chip != chip -> Fit.Maybe("Compatible, but optimized for the ${offer.chip}.")
    offer.chip != null -> Fit.Yes("Optimized for this phone.")
    else -> Fit.Yes("")
  }

  companion object {
    const val TOO_OLD = "This phone's processor is too old to run models in this app."

    fun read(context: Context) = ThisPhone(
      if (Build.SOC_MODEL == Build.UNKNOWN) "" else Build.SOC_MODEL,
      runCatching { features(File("/proc/cpuinfo").readText()) }.getOrDefault(emptySet()),
      ActivityManager.MemoryInfo().also { context.getSystemService(ActivityManager::class.java).getMemoryInfo(it) }.totalMem)

    /** Only what every core can do: work moves between them. */
    fun features(cpuinfo: String): Set<String> = cpuinfo.lines().filter { it.startsWith("Features") }.map { it.substringAfter(':').trim().split(Regex("\\s+")).toSet() }.reduceOrNull { a, b -> a intersect b }.orEmpty()

    /** Android reports slightly less than the advertised size. */
    private fun gb(bytes: Long) = "${listOf(2, 3, 4, 6, 8, 12, 16, 18, 24, 32).firstOrNull { bytes <= it * 1_073_741_824L } ?: (bytes shr 30)} GB"
  }
}

sealed interface Fit { val note: String
  data class Yes(override val note: String) : Fit
  data class Maybe(override val note: String) : Fit
  data class No(override val note: String) : Fit
}
