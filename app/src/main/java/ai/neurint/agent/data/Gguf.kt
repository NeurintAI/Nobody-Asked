package ai.neurint.agent.data

import java.io.DataInputStream
import java.io.File
import java.io.IOException

/** What a model file says about itself. Read from its beginning, without loading the model. */
class Gguf private constructor(private val values: Map<String, Any>) {
  private fun text(key: String) = values[key] as? String
  private fun number(key: String) = values[key] as? Long
  private val family = text("general.architecture").orEmpty()
  private val isPart = text("general.type") == "mmproj" || family == "clip"

  /** Not a model, but the part with which one sees images. */
  val isVision = isPart && (values["clip.has_vision_encoder"] == true || "clip.vision.projection_dim" in values)
  /** A part for something else, such as sound only. */
  val isOtherPart = isPart && !isVision
  /** Makes images instead of text. */
  val drawsOnly = !isPart && family.lowercase() in painters
  private val width = if (isPart) number("clip.vision.projection_dim") else number("$family.embedding_length")
  private val projector get() = (text("clip.vision.projector_type") ?: text("clip.projector_type")).orEmpty()

  /** Whether [part] was made for this model: same width inside, and same family or name. */
  fun sees(part: Gguf) = part.isVision && !isPart && width != null && width == part.width &&
    (family.isNotEmpty() && part.projector.startsWith(family) || plain("general.name").let { it.isNotEmpty() && it == part.plain("general.name") })
  fun isOf(family: String, width: Long) = this.family == family && this.width == width

  private fun plain(key: String) = text(key).orEmpty().lowercase().filter { it.isLetterOrDigit() }

  companion object {
    private val painters = setOf("flux", "flux2", "sd1", "sd2", "sd3", "sdxl", "sd", "qwen_image", "z_image", "zimage", "lumina2", "hidream", "chroma", "pixart", "auraflow", "cosmos", "wan", "hyvid", "hunyuan_image", "ltxv", "kolors")

    /** Null if this is not such a file or it is damaged. */
    fun read(file: File): Gguf? = try { DataInputStream(file.inputStream().buffered(1 shl 16)).use(::read) } catch (e: IOException) { null } catch (e: ArithmeticException) { null }

    private fun read(input: DataInputStream): Gguf? {
      fun int() = Integer.reverseBytes(input.readInt())
      fun long() = java.lang.Long.reverseBytes(input.readLong())
      fun skip(n: Long) { if (n < 0) throw IOException("damaged"); input.skipNBytes(n) }
      fun string(): String { val n = long(); if (n !in 0..10_000_000) throw IOException("damaged"); return ByteArray(n.toInt()).also(input::readFully).decodeToString() }
      if (int() != 0x46554747 || int() < 2) return null
      long() // tensors
      val count = long()
      val found = mutableMapOf<String, Any>()
      for (i in 0 until count) {
        val key = string()
        // The vocabulary is large and comes last.
        if (key.startsWith("tokenizer.") && found["general.architecture"].let { it != null && "$it.embedding_length" in found }) break
        when (val type = int()) {
          STRING -> found[key] = string()
          ARRAY -> { val of = int(); val n = long(); if (of == STRING) for (k in 0 until n) skip(long()) else skip(Math.multiplyExact(n, (sizes[of] ?: throw IOException("damaged")).toLong())) }
          4, 5 -> found[key] = int().toLong()
          10, 11 -> found[key] = long()
          7 -> found[key] = input.readByte() != 0.toByte()
          else -> skip((sizes[type] ?: throw IOException("damaged")).toLong())
        }
      }
      return Gguf(found)
    }
    private const val STRING = 8
    private const val ARRAY = 9
    private val sizes = mapOf(0 to 1, 1 to 1, 2 to 2, 3 to 2, 4 to 4, 5 to 4, 6 to 4, 7 to 1, 10 to 8, 11 to 8, 12 to 8)
  }
}
