package ai.neurint.agent.data

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.pdf.PdfRenderer
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import kotlin.math.sqrt

/** An image as it was added, already no larger than any model uses. [page]: of a scanned document, with small print. */
class Shot(val name: String, val jpeg: ByteArray, val width: Int, val height: Int, val page: Boolean = false)

/** Prepares images for the model. */
object Pictures {
  private const val POINTS = 48 * 48 // for each token
  private const val MOST = 1120
  private const val FEWEST = 70
  private const val FOR_PAGES = 560
  const val MOST_PAGES = 10

  fun isPicture(bytes: ByteArray): Boolean {
    fun at(i: Int, s: String) = bytes.size >= i + s.length && s.indices.all { bytes[i + it] == s[it].code.toByte() }
    return at(0, "\u00FF\u00D8\u00FF") || at(1, "PNG\r\n") || at(0, "GIF8") || at(0, "RIFF") && at(8, "WEBP") || at(0, "BM") && bytes.size > 100 && bytes[6] == 0.toByte() ||
      at(4, "ftyp") && listOf("heic", "heix", "mif1", "msf1", "avif", "hevc").any { at(8, it) }
  }

  fun read(name: String, bytes: ByteArray): Shot {
    val bitmap = try {
      ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(bytes))) { d, info, _ ->
        d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        val (w, h) = size(info.size.width, info.size.height, MOST)
        d.setTargetSize(w, h)
      }
    } catch (e: java.io.IOException) { error("This image cannot be read") }
    return shot(name, bitmap, false)
  }

  /** The pages of a document without text. */
  fun pages(name: String, pdf: PdfRenderer): List<Shot> = (0 until minOf(pdf.pageCount, MOST_PAGES)).map { i ->
    pdf.openPage(i).use { page ->
      val k = sqrt(MOST.toDouble() * POINTS / (page.width.toDouble() * page.height)).coerceAtMost(8.0)
      val bitmap = Bitmap.createBitmap(maxOf(1, (page.width * k).toInt()), maxOf(1, (page.height * k).toInt()), Bitmap.Config.ARGB_8888)
      bitmap.eraseColor(Color.WHITE)
      page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
      shot("$name, page ${i + 1}" + if (i == 0 && pdf.pageCount > MOST_PAGES) " (only the first $MOST_PAGES of ${pdf.pageCount} are read)" else "", bitmap, true)
    }
  }

  private fun shot(name: String, bitmap: Bitmap, page: Boolean): Shot {
    val solid = if (!bitmap.hasAlpha()) bitmap else Bitmap.createBitmap(bitmap.width, bitmap.height, Bitmap.Config.ARGB_8888).also { it.eraseColor(Color.WHITE); Canvas(it).drawBitmap(bitmap, 0f, 0f, null) }
    return Shot(name, jpeg(solid), solid.width, solid.height, page)
  }

  private fun jpeg(bitmap: Bitmap) = ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.JPEG, 92, it) }.toByteArray()

  /** The largest size with the same shape that takes at most [tokens]. Never larger than it is. */
  fun size(width: Int, height: Int, tokens: Int): Pair<Int, Int> {
    val k = sqrt(tokens.toDouble() * POINTS / (width.toDouble() * height)).coerceAtMost(1.0)
    return maxOf(1, (width * k).toInt()) to maxOf(1, (height * k).toInt())
  }

  /** How many tokens each of these gets: a third of the model's memory for all together. */
  fun share(shots: List<Shot>, detail: Int, context: Int): List<Int> {
    val each = context / 3 / maxOf(1, shots.size)
    check(each >= FEWEST) { "Too many images for one message" }
    return shots.map { minOf(if (it.page) maxOf(detail, FOR_PAGES) else detail, each) }
  }

  fun fit(shot: Shot, tokens: Int): Pair<Part.Picture, ByteArray> {
    val (w, h) = size(shot.width, shot.height, tokens)
    val jpeg = if (w == shot.width) shot.jpeg else jpeg(Bitmap.createScaledBitmap(BitmapFactory.decodeByteArray(shot.jpeg, 0, shot.jpeg.size), w, h, true))
    return Part.Picture(shot.name, width = w, height = h, tokens = (w * h / POINTS).coerceIn(FEWEST, tokens) + 2) to jpeg
  }
}
