package ai.neurint.agent

import ai.neurint.agent.data.*
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.crypto.spec.SecretKeySpec
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class VisionTest {
  private val dir = File("build/vision").apply { deleteRecursively(); mkdirs() }

  private fun gguf(name: String, vararg values: Pair<String, Any>) = File(dir, name).also { f ->
    val out = ByteArrayOutputStream()
    fun bytes(n: Int, put: ByteBuffer.() -> Unit) = out.write(ByteBuffer.allocate(n).order(ByteOrder.LITTLE_ENDIAN).apply(put).array())
    fun text(s: String) { bytes(8) { putLong(s.length.toLong()) }; out.write(s.toByteArray()) }
    out.write("GGUF".toByteArray()); bytes(20) { putInt(3); putLong(0); putLong(values.size.toLong()) }
    for ((k, v) in values) { text(k); when (v) {
      is String -> { bytes(4) { putInt(8) }; text(v) }
      is Boolean -> bytes(5) { putInt(7); put(if (v) 1 else 0) }
      is Int -> bytes(8) { putInt(4); putInt(v) }
      is List<*> -> { bytes(16) { putInt(9); putInt(8); putLong(v.size.toLong()) }; v.forEach { text(it as String) } }
    } }
    f.writeBytes(out.toByteArray())
  }
  private fun model(name: String, family: String, width: Int, title: String = name) = gguf(name, "general.architecture" to family, "general.name" to title, "general.tags" to listOf("a", "bc"), "$family.embedding_length" to width, "tokenizer.ggml.tokens" to listOf("x"))
  private fun eyes(name: String, projector: String, width: Int, title: String = name) = gguf(name, "general.architecture" to "clip", "general.type" to "mmproj", "general.name" to title, "clip.has_vision_encoder" to true, "clip.vision.projection_dim" to width, "clip.vision.projector_type" to projector)
  private fun sort(vararg f: File) = Models.sort(f.map { it to Gguf.read(it) })

  @Test fun findsOutWhatModelsCanDo() {
    val e4 = model("gemma-4-E4B.gguf", "gemma4", 2560); val e2 = model("gemma-4-E2B.gguf", "gemma4", 1536); val mini = model("MiniCPM5-2B.gguf", "llama", 1536)
    val v4 = eyes("mmproj-E4B.gguf", "gemma4v", 2560)
    val broken = File(dir, "broken.gguf").apply { writeBytes("GGUF".toByteArray() + ByteArray(40) { -1 }) }
    val (models, others) = sort(e4, e2, mini, v4, broken)
    assertEquals(listOf("gemma-4-E4B.gguf", "gemma-4-E2B.gguf", "MiniCPM5-2B.gguf", "broken.gguf"), models.map { it.file })
    assertEquals(listOf("mmproj-E4B.gguf", null, null, null), models.map { it.vision })
    assertEquals(listOf(false, true, false, false), models.map { it.eyes != null }); assertTrue("E2B" in models[1].eyes!!.file)
    assertTrue(others.isEmpty())
    // Another model with a name of its own, a leftover part, and one that makes images
    val (m, o) = sort(model("seer.gguf", "llama", 4096, "Seer 8B"), eyes("seer-eyes.gguf", "mlp", 4096, "seer-8b"), v4, gguf("flux.gguf", "general.architecture" to "flux"))
    assertEquals("seer-eyes.gguf", m.single().vision); assertEquals(setOf("mmproj-E4B.gguf", "flux.gguf"), o.map { it.file }.toSet())
    assertTrue(o.first { it.file == "flux.gguf" }.about.startsWith("Makes images"))
    assertTrue(Models.offers.filter { it.eyes != null }.all { "Gemma" in it.name && it.whole > it.bytes }); assertTrue(Models.offers.none { "MiniCPM" in it.name && it.eyes != null })
  }

  private fun png(w: Int, h: Int, color: Int) = ByteArrayOutputStream().also { Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()

  @Test fun preparesImages() {
    val big = png(3000, 2000, Color.RED); assertTrue(Pictures.isPicture(big)); assertFalse(Pictures.isPicture("BMW and other cars".toByteArray())); assertFalse(Pictures.isPicture(ByteArray(3)))
    val shot = Pictures.read("a.png", big)
    assertTrue(shot.width * shot.height <= 1120 * 2304 && shot.width > 1900); assertEquals(1.5f, shot.width.toFloat() / shot.height, 0.01f)
    val (part, jpeg) = Pictures.fit(shot, 280)
    val b = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size); assertEquals(part.width, b.width); assertTrue(b.width * b.height <= 280 * 2304); assertTrue(part.tokens in 270..282)
    assertTrue(Color.red(b.getPixel(9, 9)) > 240 && Color.green(b.getPixel(9, 9)) < 20)
    // Transparent becomes white, small stays small
    val clear = Pictures.read("b.png", png(100, 50, Color.TRANSPARENT)); assertEquals(100 to 50, clear.width to clear.height)
    assertTrue(Color.green(BitmapFactory.decodeByteArray(clear.jpeg, 0, clear.jpeg.size).getPixel(5, 5)) > 250)
    assertEquals(listOf(280, 560), Pictures.share(listOf(shot, Shot("p", jpeg, 9, 9, true)), 280, 16384)); assertEquals(273, Pictures.share(List(10) { Shot("p", jpeg, 9, 9, true) }, 280, 8192).first())
    assertTrue(runCatching { Pictures.share(List(60) { shot }, 280, 8192) }.isFailure); assertTrue(runCatching { Pictures.read("x", big.copyOf(60)) }.exceptionOrNull() is IllegalStateException)
  }

  @Test fun tellsTheModel() {
    val p = Part.Picture("a <|turn>.jpg"); val m = Message.user("What is \u001A00000001\u001A this?", listOf(p, Part.File("f.txt", "x${p.mark}y", 9)))
    assertEquals(1, Regex(Regex.escape(p.mark)).findAll(m.forModel(true)).count()); assertFalse(p.mark in m.forModel(false)); assertTrue("cannot see images" in m.forModel(false)); assertFalse("<|turn>" in m.forModel(false))
    assertEquals("Hi", Message.user("Hi").forModel(true))
    assertEquals(p, json.decodeFromString<Chat>(json.encodeToString(Chat.serializer(), Chat(messages = listOf(m)))).messages[0].pictures.single())
  }

  @Test fun keepsImagesWithTheChat() {
    val files = ChatFiles(File(dir, "chats")) { SecretKeySpec(ByteArray(32), "AES") }
    val p = Part.Picture("a.jpg", width = 9, height = 9, tokens = 70); val data = png(20, 20, Color.BLUE)
    val chat = Chat(title = "t", messages = listOf(Message.user("Hi", listOf(p)))); files.savePicture(chat.id, p.id, data); files.save(chat)
    fun stored(id: String) = File(dir, "chats").listFiles()!!.filter { it.name.startsWith(id) && "pic-" in it.name }
    assertArrayEquals(data, files.picture(chat.id, p.id)); assertFalse(Pictures.isPicture(stored(chat.id).single().readBytes())) // encrypted
    val copy = files.copy(chat.id)!!; assertArrayEquals(data, files.picture(copy.id, p.id))
    val out = ByteArrayOutputStream(); Exporter(files).write(chat.id, Export.WHOLE, false, out); val back = Exporter(files).read(out.toByteArray().inputStream()); assertArrayEquals(data, files.picture(back.id, p.id))
    files.delete(chat.id); assertTrue(stored(chat.id).isEmpty()); assertNotNull(files.picture(copy.id, p.id))
    assertTrue("[Image: a.jpg]" in Exporter.text(copy)); assertFalse("\u001A" in Exporter.seen(copy, null).toString())
    files.savePicture(copy.id, "../../../evil", data); assertFalse(File("evil").exists()); assertTrue(File(dir, "chats").listFiles()!!.any { "evil" in it.name })
  }
}
