#include <string>
#include "LLMInference.h"
#include <jni.h>

extern "C" JNIEXPORT jlong JNICALL
Java_com_jegly_offlineLLM_smollm_SmolLM_loadModel(JNIEnv* env, jobject thiz, jstring modelPath, jfloat minP,
                                            jfloat temperature, jfloat topP, jint topK, jfloat repeatPenalty,
                                            jboolean storeChats, jlong contextSize,
                                            jstring chatTemplate, jint nThreads, jboolean useMmap, jboolean useMlock) {
    jboolean    isCopy           = true;
    const char* modelPathCstr    = env->GetStringUTFChars(modelPath, &isCopy);
    auto*       llmInference     = new LLMInference();
    const char* chatTemplateCstr = env->GetStringUTFChars(chatTemplate, &isCopy);

    try {
        llmInference->loadModel(modelPathCstr, minP, temperature, topP, topK, repeatPenalty,
                                storeChats, contextSize, chatTemplateCstr, nThreads, useMmap, useMlock);
    } catch (std::exception& error) {
        env->ReleaseStringUTFChars(modelPath, modelPathCstr);
        env->ReleaseStringUTFChars(chatTemplate, chatTemplateCstr);
        delete llmInference;
        env->ThrowNew(env->FindClass("java/lang/IllegalStateException"), error.what());
        return 0;
    }

    env->ReleaseStringUTFChars(modelPath, modelPathCstr);
    env->ReleaseStringUTFChars(chatTemplate, chatTemplateCstr);
    return reinterpret_cast<jlong>(llmInference);
}

extern "C" JNIEXPORT void JNICALL
Java_com_jegly_offlineLLM_smollm_SmolLM_addChatMessage(JNIEnv* env, jobject thiz, jlong modelPtr, jstring message,
                                                 jstring role) {
    jboolean    isCopy       = true;
    const char* messageCstr  = env->GetStringUTFChars(message, &isCopy);
    const char* roleCstr     = env->GetStringUTFChars(role, &isCopy);
    auto*       llmInference = reinterpret_cast<LLMInference*>(modelPtr);
    llmInference->addChatMessage(messageCstr, roleCstr);
    env->ReleaseStringUTFChars(message, messageCstr);
    env->ReleaseStringUTFChars(role, roleCstr);
}

extern "C" JNIEXPORT jfloat JNICALL
Java_com_jegly_offlineLLM_smollm_SmolLM_getResponseGenerationSpeed(JNIEnv* env, jobject thiz, jlong modelPtr) {
    auto* llmInference = reinterpret_cast<LLMInference*>(modelPtr);
    return llmInference->getResponseGenerationTime();
}

extern "C" JNIEXPORT jint JNICALL
Java_com_jegly_offlineLLM_smollm_SmolLM_getContextSizeUsed(JNIEnv* env, jobject thiz, jlong modelPtr) {
    auto* llmInference = reinterpret_cast<LLMInference*>(modelPtr);
    return llmInference->getContextSizeUsed();
}

extern "C" JNIEXPORT void JNICALL
Java_com_jegly_offlineLLM_smollm_SmolLM_close(JNIEnv* env, jobject thiz, jlong modelPtr) {
    auto* llmInference = reinterpret_cast<LLMInference*>(modelPtr);
    delete llmInference;
}

extern "C" JNIEXPORT void JNICALL
Java_com_jegly_offlineLLM_smollm_SmolLM_startCompletion(JNIEnv* env, jobject thiz, jlong modelPtr, jstring prompt) {
    jboolean    isCopy       = true;
    const char* promptCstr   = env->GetStringUTFChars(prompt, &isCopy);
    auto*       llmInference = reinterpret_cast<LLMInference*>(modelPtr);
    try {
        llmInference->startCompletion(promptCstr);
    } catch (std::exception& error) {
        env->ReleaseStringUTFChars(prompt, promptCstr);
        env->ThrowNew(env->FindClass("java/lang/IllegalStateException"), error.what());
        return;
    }
    env->ReleaseStringUTFChars(prompt, promptCstr);
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_jegly_offlineLLM_smollm_SmolLM_completionLoop(JNIEnv* env, jobject thiz, jlong modelPtr) {
    auto* llmInference = reinterpret_cast<LLMInference*>(modelPtr);
    try {
        std::string response = llmInference->completionLoop();
        return env->NewStringUTF(response.c_str());
    } catch (std::exception& error) {
        env->ThrowNew(env->FindClass("java/lang/IllegalStateException"), error.what());
        return nullptr;
    }
}

extern "C" JNIEXPORT jint JNICALL
Java_com_jegly_offlineLLM_smollm_SmolLM_readPrompt(JNIEnv* env, jobject thiz, jlong modelPtr, jint maxTokens) {
    try {
        return reinterpret_cast<LLMInference*>(modelPtr)->readPrompt(maxTokens);
    } catch (std::exception& error) {
        env->ThrowNew(env->FindClass("java/lang/IllegalStateException"), error.what());
        return 0;
    }
}

extern "C" JNIEXPORT jint JNICALL
Java_com_jegly_offlineLLM_smollm_SmolLM_prefill(JNIEnv* env, jobject thiz, jlong modelPtr, jint maxTokens) {
    try {
        return reinterpret_cast<LLMInference*>(modelPtr)->prefill(maxTokens);
    } catch (std::exception& error) {
        env->ThrowNew(env->FindClass("java/lang/IllegalStateException"), error.what());
        return 0;
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_jegly_offlineLLM_smollm_SmolLM_startOver(JNIEnv* env, jobject thiz, jlong modelPtr) {
    reinterpret_cast<LLMInference*>(modelPtr)->startOver();
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_jegly_offlineLLM_smollm_SmolLM_resumeChat(JNIEnv* env, jobject thiz, jlong modelPtr) {
    return reinterpret_cast<LLMInference*>(modelPtr)->resumeChat();
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_jegly_offlineLLM_smollm_SmolLM_exportMessages(JNIEnv* env, jobject thiz, jlong modelPtr) {
    const std::string data = reinterpret_cast<LLMInference*>(modelPtr)->exportMessages();
    jbyteArray out = env->NewByteArray((jsize) data.size());
    if (out) env->SetByteArrayRegion(out, 0, (jsize) data.size(), (const jbyte*) data.data());
    return out;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_jegly_offlineLLM_smollm_SmolLM_importMessages(JNIEnv* env, jobject thiz, jlong modelPtr, jbyteArray data) {
    std::string text(env->GetArrayLength(data), 0);
    env->GetByteArrayRegion(data, 0, (jsize) text.size(), (jbyte*) &text[0]);
    return reinterpret_cast<LLMInference*>(modelPtr)->importMessages(text);
}

extern "C" JNIEXPORT jintArray JNICALL
Java_com_jegly_offlineLLM_smollm_SmolLM_saveMemory(JNIEnv* env, jobject thiz, jlong modelPtr, jstring path) {
    const char* chars  = env->GetStringUTFChars(path, nullptr);
    const auto  tokens = reinterpret_cast<LLMInference*>(modelPtr)->saveMemory(chars);
    env->ReleaseStringUTFChars(path, chars);
    jintArray out = env->NewIntArray((jsize) tokens.size());
    if (out) env->SetIntArrayRegion(out, 0, (jsize) tokens.size(), tokens.data());
    return out;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_jegly_offlineLLM_smollm_SmolLM_loadMemory(JNIEnv* env, jobject thiz, jlong modelPtr, jstring path, jintArray tokens) {
    std::vector<llama_token> list(env->GetArrayLength(tokens));
    env->GetIntArrayRegion(tokens, 0, (jsize) list.size(), list.data());
    const char* chars = env->GetStringUTFChars(path, nullptr);
    const bool  ok    = reinterpret_cast<LLMInference*>(modelPtr)->loadMemory(chars, list);
    env->ReleaseStringUTFChars(path, chars);
    return ok;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_jegly_offlineLLM_smollm_SmolLM_countTokens(JNIEnv* env, jobject thiz, jlong modelPtr, jstring text) {
    const char* chars = env->GetStringUTFChars(text, nullptr);
    const int   n     = reinterpret_cast<LLMInference*>(modelPtr)->countTokens(chars);
    env->ReleaseStringUTFChars(text, chars);
    return n;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_jegly_offlineLLM_smollm_SmolLM_saveState(JNIEnv* env, jobject thiz, jlong modelPtr, jstring path) {
    const char* chars = env->GetStringUTFChars(path, nullptr);
    const bool  ok    = reinterpret_cast<LLMInference*>(modelPtr)->saveState(chars);
    env->ReleaseStringUTFChars(path, chars);
    return ok;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_jegly_offlineLLM_smollm_SmolLM_loadState(JNIEnv* env, jobject thiz, jlong modelPtr, jstring path) {
    const char* chars = env->GetStringUTFChars(path, nullptr);
    const bool  ok    = reinterpret_cast<LLMInference*>(modelPtr)->loadState(chars);
    env->ReleaseStringUTFChars(path, chars);
    return ok;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_jegly_offlineLLM_smollm_SmolLM_openAgent(JNIEnv* env, jobject thiz, jlong modelPtr) {
    return reinterpret_cast<LLMInference*>(modelPtr)->openAgent();
}

extern "C" JNIEXPORT void JNICALL
Java_com_jegly_offlineLLM_smollm_SmolLM_askAgent(JNIEnv* env, jobject thiz, jlong modelPtr, jint id, jstring text) {
    try {
        const char* chars = env->GetStringUTFChars(text, nullptr);
        const std::string copy(chars);
        env->ReleaseStringUTFChars(text, chars);
        reinterpret_cast<LLMInference*>(modelPtr)->askAgent(id, copy.c_str());
    } catch (std::exception& error) {
        env->ThrowNew(env->FindClass("java/lang/IllegalStateException"), error.what());
        return;
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_jegly_offlineLLM_smollm_SmolLM_stepAgents(JNIEnv* env, jobject thiz, jlong modelPtr) {
    try {
        reinterpret_cast<LLMInference*>(modelPtr)->stepAgents();
    } catch (std::exception& error) {
        env->ThrowNew(env->FindClass("java/lang/IllegalStateException"), error.what());
        return;
    }
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_jegly_offlineLLM_smollm_SmolLM_takeFromAgent(JNIEnv* env, jobject thiz, jlong modelPtr, jint id) {
    try {
        return env->NewStringUTF(reinterpret_cast<LLMInference*>(modelPtr)->takeFromAgent(id).c_str());
    } catch (std::exception& error) {
        env->ThrowNew(env->FindClass("java/lang/IllegalStateException"), error.what());
        return nullptr;
    }
}

extern "C" JNIEXPORT jint JNICALL
Java_com_jegly_offlineLLM_smollm_SmolLM_agentLeft(JNIEnv* env, jobject thiz, jlong modelPtr, jint id) {
    return reinterpret_cast<LLMInference*>(modelPtr)->agentLeft(id);
}

extern "C" JNIEXPORT void JNICALL
Java_com_jegly_offlineLLM_smollm_SmolLM_forbidAgent(JNIEnv* env, jobject thiz, jlong modelPtr, jint id, jstring text) {
    try {
        const char* chars = env->GetStringUTFChars(text, nullptr);
        const std::string copy(chars);
        env->ReleaseStringUTFChars(text, chars);
        reinterpret_cast<LLMInference*>(modelPtr)->forbidAgent(id, copy.c_str());
    } catch (std::exception& error) {
        env->ThrowNew(env->FindClass("java/lang/IllegalStateException"), error.what());
        return;
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_jegly_offlineLLM_smollm_SmolLM_stopAgent(JNIEnv* env, jobject thiz, jlong modelPtr, jint id) {
    reinterpret_cast<LLMInference*>(modelPtr)->stopAgent(id);
}

extern "C" JNIEXPORT void JNICALL
Java_com_jegly_offlineLLM_smollm_SmolLM_closeAgent(JNIEnv* env, jobject thiz, jlong modelPtr, jint id) {
    reinterpret_cast<LLMInference*>(modelPtr)->closeAgent(id);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_jegly_offlineLLM_smollm_SmolLM_room(JNIEnv* env, jobject thiz, jlong modelPtr) {
    return reinterpret_cast<LLMInference*>(modelPtr)->room();
}

extern "C" JNIEXPORT void JNICALL
Java_com_jegly_offlineLLM_smollm_SmolLM_forbid(JNIEnv* env, jobject thiz, jlong modelPtr, jstring text) {
    const char* chars = env->GetStringUTFChars(text, nullptr);
    reinterpret_cast<LLMInference*>(modelPtr)->forbid(chars);
    env->ReleaseStringUTFChars(text, chars);
}

extern "C" JNIEXPORT void JNICALL
Java_com_jegly_offlineLLM_smollm_SmolLM_stopCompletion(JNIEnv* env, jobject thiz, jlong modelPtr) {
    auto* llmInference = reinterpret_cast<LLMInference*>(modelPtr);
    llmInference->stopCompletion();
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_jegly_offlineLLM_smollm_SmolLM_benchModel(JNIEnv* env, jobject /*unused*/, jlong modelPtr, jint pp, jint tg, jint pl,
                                             jint nr) {
    auto*       llmInference = reinterpret_cast<LLMInference*>(modelPtr);
    std::string result       = llmInference->benchModel(pp, tg, pl, nr);
    return env->NewStringUTF(result.c_str());
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_jegly_offlineLLM_smollm_SmolLM_setVision(JNIEnv* env, jobject thiz, jlong modelPtr, jstring path, jint maxTokens) {
    const char* chars = env->GetStringUTFChars(path, nullptr);
    const bool  ok    = reinterpret_cast<LLMInference*>(modelPtr)->setVision(chars, maxTokens);
    env->ReleaseStringUTFChars(path, chars);
    return ok;
}

extern "C" JNIEXPORT void JNICALL
Java_com_jegly_offlineLLM_smollm_SmolLM_addPicture(JNIEnv* env, jobject thiz, jlong modelPtr, jint id, jbyteArray file, jint tokens) {
    std::vector<uint8_t> data(env->GetArrayLength(file));
    env->GetByteArrayRegion(file, 0, (jsize) data.size(), (jbyte*) data.data());
    reinterpret_cast<LLMInference*>(modelPtr)->addPicture(id, std::move(data), tokens);
}
