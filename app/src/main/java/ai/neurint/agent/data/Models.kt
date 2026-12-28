package ai.neurint.agent.data

import android.app.DownloadManager
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.compose.runtime.Immutable
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** A model on this phone. [vision] is the file with which it sees images; [eyes] can be downloaded for it if that is missing. */
@Immutable data class ModelFile(val file: String, val bytes: Long, val vision: String? = null, val visionBytes: Long = 0, val eyes: Eyes? = null) {
  val name get() = file.removeSuffix(".gguf")
  val seesImages get() = vision != null
}

/** A file that cannot be chatted with, and why. */
@Immutable data class OtherFile(val file: String, val bytes: Long, val about: String)

/** What a kind of model needs to see images: found by what the model file says about itself. */
@Immutable data class Eyes(val family: String, val width: Long, val url: String, val bytes: Long) { val file get() = url.substringAfterLast('/') }

/** A model on its way: a download or a copy. */
@Immutable data class Arriving(val file: String, val done: Long, val total: Long, val problem: String? = null, val note: String = "", /** Bytes per second; 0 if not known yet. */ val speed: Long = 0) {
  val secondsLeft get() = if (speed > 0 && total > done) (total - done) / speed else null
}

/** Average speed over the last ten seconds: downloads arrive in bursts. */
class Pace {
  private val seen = ArrayDeque<Pair<Long, Long>>()
  fun at(ms: Long, bytes: Long): Long {
    if (seen.isNotEmpty() && bytes < seen.last().second) seen.clear() // started again
    seen += ms to bytes
    while (seen.size > 2 && ms - seen[1].first >= 10_000) seen.removeFirst()
    val (from, before) = seen.first()
    return if (ms - from < 1500) 0 else (bytes - before) * 1000 / (ms - from)
  }
}

@Immutable data class Offer(val name: String, val about: String, val url: String, val bytes: Long, /** Of the phone, as sold. */ val memory: Long, /** The chip it was made for, if any. */ val chip: String? = null, /** To see images. */ val eyes: Eyes? = null) {
  val file get() = url.substringAfterLast('/')
  val whole get() = bytes + (eyes?.bytes ?: 0)
}

/** The model files on this phone. */
class Models(context: Context, private val scope: CoroutineScope) {
  private val context = context.applicationContext
  private val dir: File? get() = context.getExternalFilesDir(FOLDER)
  private val prefs = context.getSharedPreferences("downloads", Context.MODE_PRIVATE) // file name to download number
  private val manager get() = context.getSystemService(DownloadManager::class.java)

  private val files = MutableStateFlow<List<ModelFile>?>(null)
  /** Null until they have been looked up. */
  val installed: StateFlow<List<ModelFile>?> = files
  private val rest = MutableStateFlow<List<OtherFile>>(emptyList())
  /** Files that belong to no model here, or that this app cannot use. */
  val others: StateFlow<List<OtherFile>> = rest
  private val heads = java.util.concurrent.ConcurrentHashMap<Triple<String, Long, Long>, java.util.Optional<Gguf>>()
  private fun head(f: File) = heads.getOrPut(Triple(f.name, f.length(), f.lastModified())) { java.util.Optional.ofNullable(Gguf.read(f)) }.orElse(null)
  private val coming = MutableStateFlow<Map<String, Arriving>>(emptyMap())
  val arriving: StateFlow<Map<String, Arriving>> = coming
  private val paces = java.util.concurrent.ConcurrentHashMap<String, Pace>()
  private fun speed(name: String, done: Long) = paces.getOrPut(name) { Pace() }.at(android.os.SystemClock.elapsedRealtime(), done)
  private var watch: Job? = null
  private val copies = mutableMapOf<String, Job>()

  fun path(file: String) = File(dir, file)
  fun free(): Long = dir?.usableSpace ?: 0

  fun refresh() {
    val (models, more) = sort(dir?.listFiles { f -> f.name.endsWith(".gguf") }.orEmpty().sortedByDescending { it.lastModified() }.map { it to head(it) })
    rest.value = more
    files.value = models
  }

  /** The file with which this model sees images. */
  fun vision(model: File): File? = files.value?.firstOrNull { it.file == model.name }?.vision?.let(::path)

  fun download(offer: Offer) { download(offer.url, offer.whole); offer.eyes?.let { download(it.url, it.bytes) } }

  fun start() { scope.launch(Dispatchers.IO) { refresh(); follow() } }

  /** Android's download manager does the work: it goes on without the app and after a lost connection. */
  fun download(url: String, bytes: Long = 0) {
    scope.launch(Dispatchers.IO) {
      val name = clean(url.substringBefore('?').substringAfterLast('/'))
      try {
        if (path(name).exists() || prefs.contains(name)) return@launch
        check(bytes < free() - SPARE) { "Not enough free space" }
        File(dir, name + PART).delete()
        val id = manager.enqueue(
          DownloadManager.Request(Uri.parse(url)).setTitle(name).setAllowedOverMetered(false)
            .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE).setDestinationInExternalFilesDir(context, FOLDER, name + PART))
        prefs.edit().putLong(name, id).apply()
        coming.update { it + (name to Arriving(name, 0, bytes, note = "Starting")) }
        follow()
      } catch (e: Exception) {
        coming.update { it + (name to Arriving(name, 0, 0, e.message ?: "The download could not start")) }
      }
    }
  }

  @Synchronized private fun follow() {
    if (watch?.isActive == true || prefs.all.isEmpty()) return
    watch = scope.launch(Dispatchers.IO) { while (prefs.all.isNotEmpty()) { prefs.all.forEach { (name, id) -> look(name, id as Long) }; delay(1000) } }
  }

  private fun look(name: String, id: Long) {
    manager.query(DownloadManager.Query().setFilterById(id)).use { c ->
      if (!c.moveToFirst()) { forget(name); coming.update { it - name }; return }
      fun number(column: String) = c.getLong(c.getColumnIndexOrThrow(column))
      val done = number(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR)
      val total = number(DownloadManager.COLUMN_TOTAL_SIZE_BYTES).takeIf { it > 0 } ?: coming.value[name]?.total ?: 0
      when (number(DownloadManager.COLUMN_STATUS).toInt()) {
        DownloadManager.STATUS_SUCCESSFUL -> finish(name, File(dir, name + PART)).also { forget(name) }
        DownloadManager.STATUS_FAILED -> {
          val reason = number(DownloadManager.COLUMN_REASON).toInt()
          forget(name); manager.remove(id)
          coming.update { it + (name to Arriving(name, done, total, if (reason == DownloadManager.ERROR_INSUFFICIENT_SPACE) "Not enough free space" else "The download failed ($reason)")) }
        }
        DownloadManager.STATUS_PAUSED -> paces.remove(name).also { coming.update { it + (name to Arriving(name, done, total, note = if (number(DownloadManager.COLUMN_REASON).toInt() == DownloadManager.PAUSED_QUEUED_FOR_WIFI) "Waiting for Wi-Fi" else "Waiting for the connection")) } }
        else -> speed(name, done).let { s -> coming.update { it + (name to Arriving(name, done, total, speed = s)) } }
      }
    }
  }

  private fun forget(name: String) { paces.remove(name); prefs.edit().remove(name).commit() }

  private fun finish(name: String, part: File) {
    val problem = when {
      !isModel(part) -> "This is not a GGUF model file"
      !part.renameTo(path(name)) -> "The file could not be saved"
      else -> null
    }
    if (problem != null) part.delete()
    coming.update { if (problem == null) it - name else it + (name to Arriving(name, 0, 0, problem)) }
    refresh()
  }

  /** Copies a file that the user picked. */
  fun import(uri: Uri) {
    var name = "model.gguf"
    val job = scope.launch(Dispatchers.IO, start = kotlinx.coroutines.CoroutineStart.LAZY) {
      var total = 0L
      try {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { if (it.moveToFirst()) { name = clean(it.getString(0) ?: name); total = it.getLong(1) } }
        synchronized(copies) { copies[name] = coroutineContext[Job]!! }
        check(name.endsWith(".gguf")) { "Only GGUF model files work here" }
        check(!path(name).exists()) { "This model is already here" }
        check(total < free() - SPARE) { "Not enough free space" }
        val part = File(dir, name + PART)
        try {
          (context.contentResolver.openInputStream(uri) ?: throw IOException("The file cannot be read")).use { input ->
            part.outputStream().use { output ->
              val buffer = ByteArray(1 shl 20)
              var done = 0L
              var shown = 0L
              while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                output.write(buffer, 0, n)
                done += n
                ensureActive()
                if (System.nanoTime() - shown > 300_000_000) { shown = System.nanoTime(); val s = speed(name, done); coming.update { it + (name to Arriving(name, done, total, note = "Copying", speed = s)) } }
              }
            }
          }
          finish(name, part)
        } finally { part.delete() }
      } catch (e: kotlinx.coroutines.CancellationException) {
        coming.update { it - name }
        throw e
      } catch (e: Exception) {
        coming.update { it + (name to Arriving(name, 0, total, e.message ?: "The copy failed")) }
      } finally { paces.remove(name); synchronized(copies) { copies -= name } }
    }
    job.start()
  }

  /** Stops it, or takes a failed one off the list. */
  fun cancel(name: String) {
    synchronized(copies) { copies[name] }?.cancel()
    scope.launch(Dispatchers.IO) {
      if (prefs.contains(name)) { manager.remove(prefs.getLong(name, 0)); forget(name); File(dir, name + PART).delete() }
      coming.update { it - name }
    }
  }

  /** Also what only this model needed to see images. */
  fun delete(name: String) {
    scope.launch(Dispatchers.IO) {
      val all = files.value.orEmpty()
      all.firstOrNull { it.file == name }?.vision?.takeIf { v -> all.none { it.file != name && it.vision == v } }?.let { path(it).delete() }
      path(name).delete()
      refresh()
    }
  }

  companion object {
    /** Which files are models, and which of the rest belongs to which. */
    fun sort(files: List<Pair<File, Gguf?>>): Pair<List<ModelFile>, List<OtherFile>> {
      val visions = files.filter { it.second?.isVision == true }
      val models = files.filter { (_, h) -> h == null || !h.isVision && !h.isOtherPart && !h.drawsOnly }.map { (f, h) ->
        val v = visions.firstOrNull { h?.sees(it.second!!) == true }?.first
        ModelFile(f.name, f.length(), v?.name, v?.length() ?: 0, if (v == null) eyes.firstOrNull { h?.isOf(it.family, it.width) == true } else null)
      }
      val used = models.map { it.vision }.toSet()
      return models to files.filter { (f, _) -> f.name !in used && models.none { it.file == f.name } }.map { (f, h) ->
        OtherFile(f.name, f.length(), when { h!!.drawsOnly -> "Makes images. This app cannot run such models yet."; h.isVision -> "For seeing images. Its model is not here."; else -> "Only a part of a model." })
      }
    }

    private const val FOLDER = "models"
    /** Models this small use tools at random, so they get none (see ActionsBenchmark). */
    fun chatOnly(bytes: Long) = bytes in 1 until 1_000_000_000L
    private const val PART = ".part"
    private const val SPARE = 1_000_000_000L

    private fun clean(name: String) = name.replace(Regex("[^A-Za-z0-9._ -]"), "_").trimStart('.').ifEmpty { "model.gguf" }
    fun isModel(file: File) = file.length() > 1_000_000 && file.inputStream().use { s -> ByteArray(4).also { s.read(it) }.decodeToString() == "GGUF" }

    /** The address to download from, or null if [link] does not lead to a model file. Also takes the address of a Hugging Face file page. */
    fun address(link: String): String? = link.trim().substringBefore('?').replace("/blob/", "/resolve/")
      .takeIf { it.startsWith("https://") && it.endsWith(".gguf", ignoreCase = true) && it.count { c -> c == '/' } > 2 }

    private const val GB = 1_073_741_824L
    private val eyesE4B = Eyes("gemma4", 2560, "https://huggingface.co/ggml-org/gemma-4-E4B-it-GGUF/resolve/main/mmproj-gemma-4-E4B-it-Q8_0.gguf", 559_874_848)
    private val eyesE2B = Eyes("gemma4", 1536, "https://huggingface.co/ggml-org/gemma-4-E2B-it-GGUF/resolve/main/mmproj-gemma-4-E2B-it-Q8_0.gguf", 557_368_096)
    private val eyes = listOf(eyesE4B, eyesE2B)
    val offers = listOf(
      Offer("MiniCPM5 15B, optimized", "Highest quality. Optimized by Neurint for the Tensor G6.", "https://huggingface.co/Neurint/MiniCPM5-15B-A2.5B-Tensor-G6-GGUF/resolve/main/MiniCPM5-15B-A2.5B-Tensor-G6-Q4_K_M.gguf", 8_553_591_808, 16 * GB, "Tensor G6"),
      Offer("MiniCPM5 15B", "Highest quality. The original version by OpenBMB.", "https://huggingface.co/openbmb/MiniCPM5-15B-A2.5B-GGUF/resolve/main/MiniCPM5-15B-A2.5B-Q4_K_M.gguf", 9_115_883_936, 16 * GB),
      Offer("Gemma 4 E4B", "Good quality at a medium size. Sees images. By Google.", "https://huggingface.co/ggml-org/gemma-4-E4B-it-GGUF/resolve/main/gemma-4-E4B-it-Q4_0.gguf", 4_590_807_392, 12 * GB, eyes = eyesE4B),
      Offer("Gemma 4 E2B", "Fast, with solid quality. Sees images. By Google.", "https://huggingface.co/ggml-org/gemma-4-E2B-it-GGUF/resolve/main/gemma-4-E2B-it-Q4_0.gguf", 2_841_481_184, 8 * GB, eyes = eyesE2B),
      Offer("MiniCPM5 2B", "Small and fast, for simple tasks. Tuned by Neurint.", "https://huggingface.co/Neurint/MiniCPM5-2B-GGUF/resolve/main/MiniCPM5-2B-imatrix-Q4_K_M.gguf", 1_561_325_344, 6 * GB),
      Offer("MiniCPM5 1B", "The smallest, for older phones. Chat only: no searches or actions. Tuned by Neurint.", "https://huggingface.co/Neurint/MiniCPM5-1B-GGUF/resolve/main/MiniCPM5-1B-imatrix-Q4_K_M.gguf", 688_070_016, 4 * GB),
    )
  }
}

fun size(bytes: Long) = if (bytes >= 1_000_000_000) String.format(java.util.Locale.US, "%.1f GB", bytes / 1e9) else "${bytes / 1_000_000} MB"

fun left(seconds: Long) = when { seconds < 60 -> "less than a minute left"; seconds < 5400 -> "${(seconds + 30) / 60} min left"; else -> "${(seconds + 1800) / 3600} h left" }
