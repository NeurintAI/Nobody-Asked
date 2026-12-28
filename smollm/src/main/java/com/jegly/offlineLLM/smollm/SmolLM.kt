package com.jegly.offlineLLM.smollm

import android.os.Build
import android.util.Log
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileNotFoundException

class SmolLM {
    companion object {
        /** Helpers that can write at the same time; as in LLMInference.h. */
        const val MAX_AGENTS = 4

        private const val TAG = "SmolLM"

        /** Stands for an image in a message. Numbers are below 2^30. */
        fun mark(id: Int) = "\u001A%08x\u001A".format(id)

        init {
            val cpuFeatures = getCPUFeatures()
            val hasFp16 = cpuFeatures.contains("fp16") || cpuFeatures.contains("fphp")
            val hasDotProd = cpuFeatures.contains("dotprod") || cpuFeatures.contains("asimddp")
            val hasSve = cpuFeatures.contains("sve")
            val hasI8mm = cpuFeatures.contains("i8mm")
            val isAtLeastArmV82 =
                cpuFeatures.contains("asimd") &&
                    cpuFeatures.contains("crc32") &&
                    cpuFeatures.contains("aes")
            val isAtLeastArmV84 = cpuFeatures.contains("dcpop") && cpuFeatures.contains("uscat")

            val isEmulated =
                (Build.HARDWARE.contains("goldfish") || Build.HARDWARE.contains("ranchu"))

            if (!isEmulated) {
                if (supportsArm64V8a()) {
                    if (isAtLeastArmV84 && hasSve && hasI8mm && hasFp16 && hasDotProd) {
                        System.loadLibrary("smollm_v8_4_fp16_dotprod_i8mm_sve")
                    } else if (isAtLeastArmV84 && hasSve && hasFp16 && hasDotProd) {
                        System.loadLibrary("smollm_v8_4_fp16_dotprod_sve")
                    } else if (isAtLeastArmV84 && hasI8mm && hasFp16 && hasDotProd) {
                        System.loadLibrary("smollm_v8_4_fp16_dotprod_i8mm")
                    } else if (isAtLeastArmV84 && hasFp16 && hasDotProd) {
                        System.loadLibrary("smollm_v8_4_fp16_dotprod")
                    } else if (isAtLeastArmV82 && hasFp16 && hasDotProd) {
                        System.loadLibrary("smollm_v8_2_fp16_dotprod")
                    } else if (isAtLeastArmV82 && hasFp16) {
                        System.loadLibrary("smollm_v8_2_fp16")
                    } else {
                        System.loadLibrary("smollm_v8")
                    }
                } else {
                    System.loadLibrary("smollm")
                }
            } else {
                System.loadLibrary("smollm")
            }
        }

        private fun getCPUFeatures(): String {
            return try {
                File("/proc/cpuinfo").readText()
                    .substringAfter("Features").substringAfter(":").substringBefore("\n").trim()
            } catch (e: FileNotFoundException) {
                ""
            }
        }

        private fun supportsArm64V8a(): Boolean = Build.SUPPORTED_ABIS[0] == "arm64-v8a"
    }

    private var nativePtr = 0L
    private val lock = Any()
    private var closed = false

    /** The model's own chat template, known after [load]. */
    var chatTemplate: String = ""
        private set

    data class InferenceParams(
        val minP: Float = 0.1f,
        val temperature: Float = 0.7f,
        val topP: Float = 0.9f,
        val topK: Int = 40,
        val repeatPenalty: Float = 1.1f,
        val storeChats: Boolean = true,
        val contextSize: Long? = null,
        val chatTemplate: String? = null,
        val numThreads: Int = 4,
        val useMmap: Boolean = true,
        val useMlock: Boolean = false,
    )

    object DefaultParams {
        const val CONTEXT_SIZE: Long = 2048L
        // Models advertise up to 1M tokens; allocating a cache for that exhausts a phone's memory.
        const val MAX_DEFAULT_CONTEXT_SIZE: Long = 4096L
        const val CHAT_TEMPLATE: String =
            "{% for message in messages %}{% if loop.first and messages[0]['role'] != 'system' %}{{ '<|im_start|>system You are a helpful AI assistant.<|im_end|> ' }}{% endif %}{{'<|im_start|>' + message['role'] + ' ' + message['content'] + '<|im_end|>' + ' '}}{% endfor %}{% if add_generation_prompt %}{{ '<|im_start|>assistant ' }}{% endif %}"
    }

    suspend fun load(modelPath: String, params: InferenceParams = InferenceParams()) =
        withContext(Dispatchers.IO) {
            val ggufReader = GGUFReader()
            ggufReader.load(modelPath)
            val modelContextSize = ggufReader.getContextSize() ?: DefaultParams.CONTEXT_SIZE
            val modelChatTemplate = ggufReader.getChatTemplate() ?: DefaultParams.CHAT_TEMPLATE
            chatTemplate = modelChatTemplate
            val loaded = loadModel(
                modelPath,
                params.minP,
                params.temperature,
                params.topP,
                params.topK,
                params.repeatPenalty,
                params.storeChats,
                params.contextSize
                    ?: modelContextSize.coerceAtMost(DefaultParams.MAX_DEFAULT_CONTEXT_SIZE),
                params.chatTemplate ?: modelChatTemplate,
                params.numThreads,
                params.useMmap,
                params.useMlock,
            )
            synchronized(lock) { if (closed) close(loaded) else nativePtr = loaded }
        }

    /**
     * Generic method to add a message with a specific role.
     * Essential for models like Gemma that use "model" instead of "assistant".
     */
    fun addChatMessage(role: String, message: String) {
        verifyHandle()
        addChatMessage(nativePtr, message, role)
    }

    fun addUserMessage(message: String) {
        addChatMessage("user", message)
    }

    fun addSystemPrompt(prompt: String) {
        addChatMessage("system", prompt)
    }

    fun addAssistantMessage(message: String) {
        addChatMessage("assistant", message)
    }

    fun getResponseGenerationSpeed(): Float {
        verifyHandle()
        return getResponseGenerationSpeed(nativePtr)
    }

    fun getContextLengthUsed(): Int {
        verifyHandle()
        return getContextSizeUsed(nativePtr)
    }

    /** [onRead] is told how much of a long query has been read, from 0 to 1. */
    fun getResponseAsFlow(query: String, onRead: (Float) -> Unit = {}): Flow<String> = flow {
        native { startCompletion(it, query) }
        var total = 0
        while (true) {
            currentCoroutineContext().ensureActive()
            val left = native { readPrompt(it, 256) }
            if (left <= 0) break
            if (total == 0) total = left + 256
            onRead((total - left).toFloat() / total)
        }
        var piece = native { completionLoop(it) }
        while (piece != "[EOG]") {
            emit(piece)
            piece = native { completionLoop(it) }
        }
        native { stopCompletion(it) }
    }

    /** Reads up to [maxTokens] of the messages added so far ahead of the first question. Returns the number of tokens left. */
    fun prefill(maxTokens: Int): Int = native { prefill(it, maxTokens) }

    /** Replies will not contain the special token [text]; an empty string allows everything again. */
    fun forbid(text: String) = native { forbid(it, text) }

    /** Forgets the chat but keeps the model. What the next chat has in common with it is not read again. */
    fun startOver() = native { startOver(it) }

    /** Goes back to the chat before [startOver], with everything the model read in it. Call after adding the same instructions. */
    fun resumeChat(): Boolean = native { resumeChat(it) }

    /** The chat's messages exactly as the model saw them, with search results, for [importMessages]. */
    fun exportMessages(): ByteArray = native { exportMessages(it) }
    fun importMessages(data: ByteArray): Boolean = native { importMessages(it, data) }

    /** Writes what the model remembers to a file. Returns the tokens [loadMemory] needs with it; empty if it failed. */
    fun saveMemory(path: String): IntArray = native { saveMemory(it, path) }
    fun loadMemory(path: String, tokens: IntArray): Boolean = native { loadMemory(it, path, tokens) }
    fun countTokens(text: String): Int = native { countTokens(it, text) }

    /** The model's vision file, read with the first image. An image takes at most [maxTokens]. False if this model cannot use one. */
    fun setVision(path: String, maxTokens: Int): Boolean = native { setVision(it, path, maxTokens) }

    /** An image for messages that contain [mark] of its number. A JPEG or PNG [file] that takes about this many [tokens]. Forgotten with [startOver]. */
    fun addPicture(id: Int, file: ByteArray, tokens: Int) = native { addPicture(it, id, file, tokens) }

    /** Keeps what has been read so far in a file, for [loadState] after the same instructions were added again. */
    fun saveState(path: String): Boolean = native { saveState(it, path) }
    fun loadState(path: String): Boolean = native { loadState(it, path) }

    /** Free tokens in the memory that the chat and its helpers share. */
    fun room(): Int = native { room(it) }

    /** A helper with a chat of its own that starts from the same instructions, or null. Up to four write at the same time. */
    fun openAgent(): Agent? = native { openAgent(it) }.takeIf { it >= 0 }?.let(::Agent)

    inner class Agent internal constructor(private val id: Int) {
        fun forbid(text: String) = native { forbidAgent(it, id, text) }

        /** Whoever waits for text moves all helpers one step on, so they need no thread of their own. */
        fun getResponseAsFlow(query: String, onRead: (Float) -> Unit = {}): Flow<String> = flow {
            native { askAgent(it, id, query) }
            try {
                val total = native { agentLeft(it, id) }
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val piece = agentTurn.withLock {
                        native { takeFromAgent(it, id) }.ifEmpty { native { stepAgents(it) }; native { takeFromAgent(it, id) } }
                    }
                    if (piece == "[EOG]") break
                    if (piece.isNotEmpty()) emit(piece)
                    else native { agentLeft(it, id) }.let { left -> if (left > 1) onRead((total - left).toFloat() / total) }
                }
            } finally {
                native { stopAgent(it, id) }
            }
        }

        fun close() = native { closeAgent(it, id) }
    }

    private val agentTurn = Mutex()

    // The model must not be freed while another thread is inside llama.cpp.
    private inline fun <T> native(call: (Long) -> T): T = synchronized(lock) {
        verifyHandle()
        call(nativePtr)
    }

    fun getResponse(query: String): String {
        verifyHandle()
        startCompletion(nativePtr, query)
        var piece = completionLoop(nativePtr)
        var response = ""
        while (piece != "[EOG]") {
            response += piece
            piece = completionLoop(nativePtr)
        }
        stopCompletion(nativePtr)
        return response
    }

    fun benchModel(pp: Int, tg: Int, pl: Int, nr: Int): String {
        verifyHandle()
        return benchModel(nativePtr, pp, tg, pl, nr)
    }

    /** Waits for a running step to finish, so not for the main thread. */
    fun close() = synchronized(lock) {
        closed = true
        if (nativePtr != 0L) {
            close(nativePtr)
            nativePtr = 0L
        }
    }

    private fun verifyHandle() {
        check(nativePtr != 0L) { "Model is not loaded. Call SmolLM.load() first." }
    }

    private external fun loadModel(
        modelPath: String, minP: Float, temperature: Float, topP: Float, topK: Int,
        repeatPenalty: Float, storeChats: Boolean, contextSize: Long, chatTemplate: String,
        nThreads: Int, useMmap: Boolean, useMlock: Boolean
    ): Long

    private external fun addChatMessage(modelPtr: Long, message: String, role: String)
    private external fun getResponseGenerationSpeed(modelPtr: Long): Float
    private external fun getContextSizeUsed(modelPtr: Long): Int
    private external fun close(modelPtr: Long)
    private external fun startCompletion(modelPtr: Long, prompt: String)
    private external fun completionLoop(modelPtr: Long): String
    private external fun readPrompt(modelPtr: Long, maxTokens: Int): Int
    private external fun stopCompletion(modelPtr: Long)
    private external fun startOver(modelPtr: Long)
    private external fun resumeChat(modelPtr: Long): Boolean
    private external fun exportMessages(modelPtr: Long): ByteArray
    private external fun importMessages(modelPtr: Long, data: ByteArray): Boolean
    private external fun saveMemory(modelPtr: Long, path: String): IntArray
    private external fun loadMemory(modelPtr: Long, path: String, tokens: IntArray): Boolean
    private external fun countTokens(modelPtr: Long, text: String): Int
    private external fun setVision(modelPtr: Long, path: String, maxTokens: Int): Boolean
    private external fun addPicture(modelPtr: Long, id: Int, file: ByteArray, tokens: Int)
    private external fun saveState(modelPtr: Long, path: String): Boolean
    private external fun loadState(modelPtr: Long, path: String): Boolean
    private external fun room(modelPtr: Long): Int
    private external fun openAgent(modelPtr: Long): Int
    private external fun askAgent(modelPtr: Long, id: Int, text: String)
    private external fun stepAgents(modelPtr: Long)
    private external fun takeFromAgent(modelPtr: Long, id: Int): String
    private external fun agentLeft(modelPtr: Long, id: Int): Int
    private external fun forbidAgent(modelPtr: Long, id: Int, text: String)
    private external fun stopAgent(modelPtr: Long, id: Int)
    private external fun closeAgent(modelPtr: Long, id: Int)
    private external fun forbid(modelPtr: Long, text: String)
    private external fun prefill(modelPtr: Long, maxTokens: Int): Int
    private external fun benchModel(modelPtr: Long, pp: Int, tg: Int, pl: Int, nr: Int): String
}
