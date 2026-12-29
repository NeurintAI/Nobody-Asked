package ai.neurint.agent.data

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Log
import java.io.File
import java.nio.ByteBuffer
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.serialization.Serializable

/** What the engine can write to a file and take back. */
interface SavesMemory {
  fun save(path: String): IntArray
  fun load(path: String, tokens: IntArray): Boolean
}

/** The chat as the model saw it, with everything its tools returned. */
@Serializable
data class Seen(
  val model: String, val system: String, val messageIds: List<String>, val messages: String,
  /** What it saw before each time the chat was summarized. */
  val earlier: List<String> = emptyList(),
) {
  fun bytes(): ByteArray = Base64.getDecoder().decode(messages)
}

/**
 * All chats, encrypted. For each one
 * - NAME.pic-ID: an image in it;
 * - NAME.chat: what the screen shows;
 * - NAME.seen: what the model saw, including search results;
 * - NAME.kv: the model's memory, so that nothing has to be read again. Numbers only; the text they belong to is in
 *   NAME.tok, encrypted. Large (about 29 KB per token for our 15B model), so only the latest are kept.
 */
class ChatFiles(private val dir: File, private val key: () -> SecretKey) {
  private val secret by lazy(key)
  private var index: List<ChatInfo>? = null

  private fun file(id: String, type: String) = File(dir, id.replace(Regex("[^A-Za-z0-9-]"), "_") + "." + type)

  private fun write(file: File, data: ByteArray) {
    dir.mkdirs()
    val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
    val part = File(file.path + ".part")
    part.writeBytes(iv + Cipher.getInstance(AES).apply { init(Cipher.ENCRYPT_MODE, secret, GCMParameterSpec(128, iv)) }.doFinal(data))
    check(part.renameTo(file)) { "could not write ${file.extension}" }
  }

  private fun read(file: File): ByteArray? {
    if (!file.exists()) return null
    val data = file.readBytes()
    return Cipher.getInstance(AES).apply { init(Cipher.DECRYPT_MODE, secret, GCMParameterSpec(128, data, 0, 12)) }.doFinal(data, 12, data.size - 12)
  }

  private fun <T> orNull(what: String, action: () -> T): T? =
    try { action() } catch (e: Exception) { Log.w("ChatFiles", "$what: ${e.javaClass.simpleName}"); null }

  /** Newest first. */
  @Synchronized fun list(): List<ChatInfo> {
    index?.let { return it }
    val names = dir.listFiles { f -> f.extension == "chat" }.orEmpty().map { it.nameWithoutExtension }.toSet()
    val saved = orNull("index") { read(File(dir, "index"))?.let { json.decodeFromString<List<ChatInfo>>(String(it)) } }.orEmpty().filter { it.id in names }
    val missing = (names - saved.map { it.id }.toSet()).mapNotNull { load(it)?.info }
    return (saved + missing).sortedByDescending { it.updated }.also { index = it }
  }

  private fun keep(list: List<ChatInfo>) {
    index = list.sortedByDescending { it.updated }
    orNull("save index") { write(File(dir, "index"), json.encodeToString(index!!).toByteArray()) }
  }

  @Synchronized fun save(chat: Chat): Boolean {
    val before = list()
    val done = orNull("save chat") { write(file(chat.id, "chat"), json.encodeToString(chat).toByteArray()) } != null
    if (done) keep(before.filter { it.id != chat.id } + chat.info)
    return done
  }

  /** A reply that was cut off because Android closed the app is marked so. */
  @Synchronized fun load(id: String): Chat? = orNull("load chat") {
    read(file(id, "chat"))?.let { json.decodeFromString<Chat>(String(it)) }?.let { chat -> chat.copy(messages = chat.messages.map { if (it.writing) it.interrupted() else it }) }
  }

  @Synchronized fun saveSeen(id: String, seen: Seen) { orNull("save seen") { write(file(id, "seen"), json.encodeToString(seen).toByteArray()) } }
  @Synchronized fun loadSeen(id: String): Seen? = orNull("load seen") { read(file(id, "seen"))?.let { json.decodeFromString<Seen>(String(it)) } }

  @Synchronized fun saveMemory(id: String, model: SavesMemory, modelKey: String) {
    orNull("save memory") {
      if (dir.usableSpace < MIN_FREE || !file(id, "chat").exists()) return@orNull
      val tokens = model.save(file(id, "kv").path)
      if (tokens.isEmpty()) return@orNull
      val data = ByteBuffer.allocate(32 + tokens.size * 4).put(hash(modelKey))
      tokens.forEach { data.putInt(it) }
      write(file(id, "tok"), data.array())
      var room = MAX_MEMORY
      dir.listFiles { f -> f.extension == "kv" }.orEmpty().sortedByDescending { it.lastModified() }.forEachIndexed { i, f ->
        room -= f.length()
        if (i > 0 && room < 0) dropMemory(f.nameWithoutExtension)
      }
    }
  }

  @Synchronized fun loadMemory(id: String, model: SavesMemory, modelKey: String): Boolean = orNull("load memory") {
    val data = read(file(id, "tok")) ?: return@orNull false
    val buffer = ByteBuffer.wrap(data)
    if (!ByteArray(32).also { buffer.get(it) }.contentEquals(hash(modelKey))) return@orNull false
    model.load(file(id, "kv").path, IntArray((data.size - 32) / 4) { buffer.getInt() })
  } ?: false

  /** For keeping a copy: the tokens, and the file with the numbers. */
  @Synchronized fun memoryOf(id: String): Pair<ByteArray, File>? = orNull("memory") { file(id, "kv").takeIf { it.exists() }?.let { kv -> read(file(id, "tok"))?.let { it to kv } } }
  @Synchronized fun putTokens(id: String, tokens: ByteArray) = write(file(id, "tok"), tokens)
  @Synchronized fun putMemory(id: String, from: java.io.InputStream) { file(id, "kv").outputStream().use { from.copyTo(it) } }

  // The number comes from saved chats, which may be from anywhere.
  private fun pictureFile(chat: String, id: String) = file(chat, "pic-" + id.replace(Regex("[^A-Za-z0-9-]"), "_"))
  private fun pictureFiles(chat: String) = file(chat, "pic-").name.let { start -> dir.listFiles { f -> f.name.startsWith(start) && !f.name.endsWith(".part") }.orEmpty() }
  fun savePicture(chat: String, id: String, jpeg: ByteArray) = write(pictureFile(chat, id), jpeg)
  fun picture(chat: String, id: String): ByteArray? = orNull("picture") { read(pictureFile(chat, id)) }

  private fun dropMemory(name: String) { File(dir, "$name.kv").delete(); File(dir, "$name.tok").delete() }

  /** A second, separate chat that goes on from the same point. */
  @Synchronized fun copy(id: String): Chat? {
    val from = load(id) ?: return null
    val copy = from.copy(id = newId(), title = copyTitle(from.title, list().map { it.title }.toSet()), updated = System.currentTimeMillis())
    if (!save(copy)) return null
    orNull("copy") {
      val memory = file(id, "kv")
      val types = if (memory.exists() && dir.usableSpace - memory.length() > MIN_FREE) listOf("seen", "kv", "tok") else listOf("seen")
      for (type in types) if (file(id, type).exists()) file(id, type).copyTo(file(copy.id, type), overwrite = true)
    }
    orNull("copy pictures") { for (f in pictureFiles(id)) f.copyTo(File(dir, file(copy.id, f.extension).name), overwrite = true) }
    if (workspace(id).exists()) orNull("copy workspace") { workspace(id).copyRecursively(workspace(copy.id), overwrite = true) }
    return copy
  }

  private var actions: List<Action>? = null

  /** The activity log, newest first. */
  @Synchronized fun actions(): List<Action> = actions ?: (orNull("log") { read(File(dir, "actions"))?.let { json.decodeFromString<List<Action>>(String(it)) } } ?: emptyList()).also { actions = it }

  /** Adds an entry or replaces it. Fails if it cannot be written: nothing may be done without a trace. */
  @Synchronized fun log(action: Action) {
    val before = actions()
    val after = if (before.any { it.id == action.id }) before.map { if (it.id == action.id) action else it } else (listOf(action) + before).take(MAX_ACTIONS)
    write(File(dir, "actions"), json.encodeToString(after).toByteArray())
    actions = after
  }

  @Synchronized fun clearLog() { File(dir, "actions").delete(); actions = emptyList() }

  /** The chat's own folder, where the model may put files. */
  fun workspace(id: String) = file(id, "work")

  @Synchronized fun delete(id: String) {
    for (type in listOf("chat", "seen", "tok", "kv")) file(id, type).delete()
    pictureFiles(id).forEach { it.delete() }
    workspace(id).deleteRecursively()
    keep(list().filter { it.id != id })
  }

  companion object {
    private const val AES = "AES/GCM/NoPadding"
    private const val MAX_MEMORY = 2_000_000_000L
    private const val MAX_ACTIONS = 2000
    private const val MIN_FREE = 3_000_000_000L

    private fun hash(text: String) = MessageDigest.getInstance("SHA-256").digest(text.toByteArray())

    fun Message.interrupted() = copy(
      writing = false, now = "", progress = null, problem = "Interrupted",
      parts = parts.map { if (it is Part.Work) it.copy(steps = it.steps.map(::stopped)) else it },
    )

    fun stopped(step: Step): Step =
      if (step.state == State.WORKING || step.state == State.WAITING) step.copy(state = State.FAILED, detail = step.detail.ifEmpty { "Stopped" }, now = "", progress = null, steps = step.steps.map(::stopped)) else step

    fun copyTitle(title: String, taken: Set<String>): String {
      val base = title.replace(Regex(" \\(copy( \\d+)?\\)$"), "")
      return generateSequence(1) { it + 1 }.map { if (it == 1) "$base (copy)" else "$base (copy $it)" }.first { it !in taken }
    }

    /** A random key in [file], itself encrypted with a key that never leaves the phone's security hardware. */
    fun deviceKey(file: File): SecretKey {
      val name = "chats"
      val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
      val outer = store.getKey(name, null) as SecretKey? ?: KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
        init(KeyGenParameterSpec.Builder(name, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT).setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).setKeySize(256).build())
        generateKey()
      }
      if (file.exists()) {
        val data = file.readBytes()
        return SecretKeySpec(Cipher.getInstance(AES).apply { init(Cipher.DECRYPT_MODE, outer, GCMParameterSpec(128, data, 0, 12)) }.doFinal(data, 12, data.size - 12), "AES")
      }
      val inner = ByteArray(32).also { SecureRandom().nextBytes(it) }
      val cipher = Cipher.getInstance(AES).apply { init(Cipher.ENCRYPT_MODE, outer) }
      file.parentFile?.mkdirs()
      val part = File(file.path + ".part")
      part.writeBytes(cipher.iv + cipher.doFinal(inner))
      check(part.renameTo(file)) { "could not save the key" }
      return SecretKeySpec(inner, "AES")
    }
  }
}
