#include "LLMInference.h"
#include "mtmd.h"
#include "mtmd-helper.h"
#include <android/log.h>
#include <cstring>
#include <iomanip>
#include <iostream>
#include <sstream>
#include <cmath>
#include <algorithm>
#include <cstdio>
#include <fstream>
#include <unistd.h>

#define TAG "[offlineLLM-Cpp]"
#define LOGi(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGe(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

// Thin helpers over the public llama.h API, so the module does not depend on llama.cpp's
// internal "common" library, whose symbols are not exported from its shared build.
static std::vector<llama_token> tokenize(const llama_vocab *vocab, const std::string &text, bool start = true) {
    std::vector<llama_token> tokens(text.size() + 2);
    const int n = llama_tokenize(vocab, text.data(), (int) text.size(), tokens.data(), (int) tokens.size(), start, true);
    if (n < 0) throw std::runtime_error("tokenization failed");
    tokens.resize(n);
    return tokens;
}

static std::string tokenToPiece(const llama_vocab *vocab, llama_token token) {
    std::string piece(64, '\0');
    int n = llama_token_to_piece(vocab, token, piece.data(), (int) piece.size(), 0, true);
    if (n < 0) {
        piece.resize(-n);
        n = llama_token_to_piece(vocab, token, piece.data(), (int) piece.size(), 0, true);
    }
    piece.resize(std::max(n, 0));
    return piece;
}

static void batchClear(llama_batch &batch) { batch.n_tokens = 0; }

static void batchAdd(llama_batch &batch, llama_token id, llama_pos pos, llama_seq_id seq, bool logits) {
    const int i = batch.n_tokens++;
    batch.token[i] = id;
    batch.pos[i] = pos;
    batch.n_seq_id[i] = 1;
    batch.seq_id[i][0] = seq;
    batch.logits[i] = logits;
}

void
LLMInference::loadModel(const char *model_path, float minP, float temperature, float topP, int topK,
                        float repeatPenalty, bool storeChats, long contextSize,
                        const char *chatTemplate, int nThreads, bool useMmap, bool useMlock) {
    LOGi("loading model with"
         "\n\tmodel_path = %s"
         "\n\tminP = %f"
         "\n\ttemperature = %f"
         "\n\ttopP = %f"
         "\n\ttopK = %d"
         "\n\trepeatPenalty = %f"
         "\n\tstoreChats = %d"
         "\n\tcontextSize = %li"
         "\n\tnThreads = %d"
         "\n\tuseMmap = %d"
         "\n\tuseMlock = %d",
         model_path, minP, temperature, topP, topK, repeatPenalty, storeChats, contextSize,
         nThreads, useMmap, useMlock);

    ggml_backend_load_all();

    llama_model_params model_params = llama_model_default_params();
    model_params.load_mode = useMmap ? (useMlock ? LLAMA_LOAD_MODE_MMAP_MLOCK : LLAMA_LOAD_MODE_MMAP)
                                     : (useMlock ? LLAMA_LOAD_MODE_MLOCK : LLAMA_LOAD_MODE_NONE);
    // Read large per-layer embedding tables (11.5 GB for Qwen4-35B-A3B) from flash on demand.
    model_params.lazy_mode = LLAMA_LAZY_MODE_AUTO;
    // Repacking copies weights into anonymous memory, which cannot be paged back out to the file.
    // Skip it for models that take up more than half of the RAM.
    const double fileBytes = (double) std::ifstream(model_path, std::ios::ate | std::ios::binary).tellg();
    const double ramBytes = (double) sysconf(_SC_PHYS_PAGES) * (double) sysconf(_SC_PAGESIZE);
    if (fileBytes > ramBytes / 2) model_params.use_extra_bufts = false;
    _model = llama_model_load_from_file(model_path, model_params);
    if (!_model) {
        LOGe("failed to load model from %s", model_path);
        throw std::runtime_error("loadModel() failed");
    }

    llama_context_params ctx_params = llama_context_default_params();
    ctx_params.n_ctx = contextSize;
    ctx_params.n_batch = contextSize;
    ctx_params.n_ubatch = std::min<long>(contextSize, 256);
    ctx_params.n_threads = nThreads;
    ctx_params.no_perf = true;
    ctx_params.n_seq_max = 1 + MAX_AGENTS; // the chat and its helpers
    ctx_params.kv_unified = true; // sharing the same memory
    _ctx = llama_init_from_model(_model, ctx_params);
    if (!_ctx) {
        LOGe("llama_new_context_with_model() returned null");
        throw std::runtime_error("llama_new_context_with_model() returned null");
    }

    llama_sampler_chain_params sampler_params = llama_sampler_chain_default_params();
    sampler_params.no_perf = true;
    _sampler = llama_sampler_chain_init(sampler_params);

    if (repeatPenalty > 1.0f) {
        llama_sampler_chain_add(_sampler, llama_sampler_init_penalties(
                llama_vocab_n_tokens(llama_model_get_vocab(_model)), 256, repeatPenalty, 0.0f, 0.0f));
    }

    if (topK > 0) {
        llama_sampler_chain_add(_sampler, llama_sampler_init_top_k(topK));
    }

    if (topP < 1.0f) {
        llama_sampler_chain_add(_sampler, llama_sampler_init_top_p(topP, 1));
    }

    if (minP > 0.0f) {
        llama_sampler_chain_add(_sampler, llama_sampler_init_min_p(minP, 1));
    }

    llama_sampler_chain_add(_sampler, llama_sampler_init_temp(temperature));
    llama_sampler_chain_add(_sampler, llama_sampler_init_dist(LLAMA_DEFAULT_SEED));

    _formattedMessages = std::vector<char>(llama_n_ctx(_ctx));
    _messages.clear();

    if (chatTemplate == nullptr || strlen(chatTemplate) == 0) {
        _chatTemplate = llama_model_chat_template(_model, nullptr);
    } else {
        _chatTemplate = strdup(chatTemplate);
    }
    
    char arch[64] = {0};
    llama_model_meta_val_str(_model, "general.architecture", arch, sizeof(arch));
    // Models we format ourselves, with thinking off: at phone speeds a reasoning block takes minutes.
    if (strncmp(arch, "qwen4", 5) == 0) {
        _system = "<|im_start|>system\nReasoning effort is set to off.<|im_end|>\n"; _noThink = "<think></think>";
    } else if (strcmp(arch, "minicpm5_moe") == 0) {
        _system = ""; _noThink = "<think>\n\n</think>\n\n";
    }
    _ownFormat = !_noThink.empty();
    // Every other model with the ChatML format: the same, so that tools, agents and saved chats work with it too.
    if (!_ownFormat && _chatTemplate != nullptr && strstr(_chatTemplate, "<|im_start|>") != nullptr) {
        _system = "";
        if (strstr(_chatTemplate, "<think>") != nullptr) _noThink = "<think>\n\n</think>\n\n";
        _ownFormat = true;
    }
    // Gemma 4. It thinks only if asked to.
    if (!_ownFormat && _chatTemplate != nullptr && strstr(_chatTemplate, "<|turn>") != nullptr) {
        _system = ""; _open = "<|turn>"; _close = "<turn|>\n"; _results = "<|tool_response>";
        _ownFormat = true;
    }
    // Qwen4 keeps a running state that cannot go back; MiniCPM5 has plain attention.
    _canRollBack = _ownFormat && !llama_model_is_recurrent(_model) && !llama_model_is_hybrid(_model);

    if (_chatTemplate != nullptr) {
        std::string tmpl(_chatTemplate);
        if (tmpl.find("gemma") != std::string::npos || 
            tmpl.find("<start_of_turn>") != std::string::npos ||
            tmpl.find("<turn|") != std::string::npos) {
            _assistantRole = "model";
        } else {
            _assistantRole = "assistant";
        }
    }

    this->_storeChats = storeChats;
}

void
LLMInference::addChatMessage(const char *message, const char *role) {
    const char* actualRole = role;
    if (strcmp(role, "assistant") == 0) {
        actualRole = _assistantRole.c_str();
    }
    _messages.push_back({strdup(actualRole), strdup(message)});
}

float
LLMInference::getResponseGenerationTime() const {
    if (_responseGenerationTime == 0) return 0.0f;
    return (float) _responseNumTokens / (_responseGenerationTime / 1e6);
}

int
LLMInference::getContextSizeUsed() const {
    return _nCtxUsed;
}

void
LLMInference::startCompletion(const char *query) {
    if (!_storeChats) {
        _formattedMessages.clear();
        _formattedMessages = std::vector<char>(llama_n_ctx(_ctx));
    }
    if (_ownFormat) stopCompletion(); // keeps the part written so far when the last reply was cancelled
    _responseGenerationTime = 0;
    _responseNumTokens = 0;
    _response.clear();
    _cacheResponseTokens.clear();
    
    std::string queryString(query);
    if (!_ownFormat && (queryString.find("<turn|") != std::string::npos || queryString.find("<start_of_turn>") != std::string::npos)) {
         _promptTokens = tokenize(llama_model_get_vocab(_model), queryString);
    } else {
        addChatMessage(query, "user");

        if (_ownFormat) {
            _setPrompt(_formatChat());
            _batch = new llama_batch();
            _batch->token = _promptTokens.data();
            _batch->n_tokens = _promptTokens.size();
            return;
        }

        int new_len = llama_chat_apply_template(
            _chatTemplate,
            _messages.data(),
            _messages.size(),
            true,
            _formattedMessages.data(),
            _formattedMessages.size()
        );
        if (new_len > (int)_formattedMessages.size()) {
            _formattedMessages.resize(new_len);
            new_len = llama_chat_apply_template(
                _chatTemplate,
                _messages.data(),
                _messages.size(),
                true,
                _formattedMessages.data(),
                _formattedMessages.size()
            );
        }
        
        if (new_len < 0) {
            LOGe("llama_chat_apply_template() failed, using fallback formatting");
            std::stringstream fallback;
            for (auto &msg : _messages) {
                fallback << msg.role << ": " << msg.content << "\n";
            }
            fallback << _assistantRole << ":";
            std::string prompt = fallback.str();
            _promptTokens = tokenize(llama_model_get_vocab(_model), prompt);
        } else {
            std::string prompt(_formattedMessages.begin(), _formattedMessages.begin() + new_len);
            _promptTokens = tokenize(llama_model_get_vocab(_model), prompt);
        }
    }

    _batch = new llama_batch();
    _batch->token = _promptTokens.data();
    _batch->n_tokens = _promptTokens.size();
}

// Chat format for models whose template llama.cpp cannot apply with thinking off.
std::string
LLMInference::_formatChat(bool reply) const {
    std::string out = _system;
    bool open = false; // the model's turn goes on after tool results
    for (size_t i = 0; i < _messages.size(); i++) {
        const auto &msg = _messages[i];
        const bool own = _assistantRole == msg.role;
        if (_isResults(msg.content)) { out += msg.content; open = true; continue; }
        if (!(own && open)) out += (open ? _close : "") + _open + msg.role + "\n" + (own ? _noThink : "");
        out += msg.content;
        open = own && i + 1 < _messages.size() && _isResults(_messages[i + 1].content);
        if (!open) out += _close;
    }
    return reply && !open ? out + _open + _assistantRole + "\n" + _noThink : out;
}

// Some models read tool results inside their own turn, others as a message from the user.
bool
LLMInference::_isResults(const char *text) const {
    return !_results.empty() && strncmp(text, _results.c_str(), _results.size()) == 0;
}

int
LLMInference::prefill(int maxTokens) {
    if (!_ownFormat || _messages.empty()) return 0;
    const std::string prompt = _formatChat(false);
    if (_kvText.compare(0, prompt.size(), prompt) == 0) { // all read; more may follow from the last chat
        size_t chars = _kvText.size();
        for (_spare = 0; _spare < _kvTokens.size(); _spare++) {
            const size_t n = _piece(_kvTokens[_kvTokens.size() - 1 - _spare]).size();
            if (chars < prompt.size() + n) break;
            chars -= n;
        }
        return 0;
    }
    _setPrompt(prompt);
    const int left = _promptTokens.size();
    if (_kvTokens.size() + left >= llama_n_ctx(_ctx)) throw std::runtime_error("the instructions do not fit; raise Max tokens");
    return left - _readPart(_promptTokens.data(), left, maxTokens);
}

static constexpr char MARK = '\x1A';

static bool pictureAt(const std::string &text, size_t at, int &id) {
    if (at + 9 >= text.size() || text[at + 9] != MARK) return false;
    for (size_t i = at + 1; i < at + 9; i++) if (!isxdigit((unsigned char) text[i])) return false;
    id = (int) (std::stoul(text.substr(at + 1, 8), nullptr, 16) & 0x3FFFFFFF);
    return true;
}

bool
LLMInference::setVision(const char *path, int maxTokens) {
    if (!_canRollBack) return false; // only with a chat format of ours and plain attention
    _visionPath = path;
    _pictureMax = maxTokens;
    return true;
}

void
LLMInference::addPicture(int id, std::vector<uint8_t> file, int tokens) {
    if (file.empty() || _pictures.count(id)) return;
    Picture &p = _pictures[id];
    p.file = std::move(file); p.about = tokens;
}

void
LLMInference::_forgetPictures() {
    for (auto &[id, p] : _pictures) if (p.chunks) mtmd_input_chunks_free(p.chunks);
    _pictures.clear();
    if (_vision) mtmd_free(_vision); // large; loaded again with the next picture
    _vision = nullptr;
}

LLMInference::Picture &
LLMInference::_prepared(int id) {
    Picture &p = _pictures[id];
    if (p.places > 0) return p;
    if (!p.file.empty() && !_visionPath.empty()) {
        if (!_vision) {
            mtmd_context_params params = mtmd_context_params_default();
            params.use_gpu = false;
            params.print_timings = false;
            params.warmup = false;
            params.n_threads = llama_n_threads(_ctx);
            params.image_max_tokens = _pictureMax;
            _vision = mtmd_init_from_file(_visionPath.c_str(), _model, params);
            if (!_vision) throw std::runtime_error("the model's image file could not be loaded");
            if (!mtmd_support_vision(_vision) || mtmd_decode_use_mrope(_vision)) {
                mtmd_free(_vision);
                _vision = nullptr;
                throw std::runtime_error("images do not work with this model yet");
            }
        }
        mtmd_bitmap *bitmap = mtmd_helper_bitmap_init_from_buf(_vision, p.file.data(), p.file.size(), false, mtmd_helper_init_opt_default()).bitmap;
        if (!bitmap) throw std::runtime_error("the image could not be read");
        const mtmd_bitmap *bitmaps[] = {bitmap};
        const char *marker = mtmd_default_marker();
        const mtmd_input_text text = {marker, strlen(marker), false, true};
        p.chunks = mtmd_input_chunks_init();
        const int status = mtmd_tokenize(_vision, p.chunks, &text, bitmaps, 1);
        mtmd_bitmap_free(bitmap);
        if (status != 0) {
            mtmd_input_chunks_free(p.chunks);
            p.chunks = nullptr;
            throw std::runtime_error("the image could not be read");
        }
        p.places = (int) mtmd_helper_get_n_tokens(p.chunks);
        p.file = {};
    } else {
        p.instead = tokenize(llama_model_get_vocab(_model), "[an image that is no longer available]", false);
        p.places = (int) p.instead.size();
    }
    return p;
}

std::string
LLMInference::_piece(llama_token token) const {
    if (token >= 0) return tokenToPiece(llama_model_get_vocab(_model), token);
    if (token == INSIDE) return "";
    char mark[16];
    snprintf(mark, sizeof(mark), "%c%08x%c", MARK, -(token + 2), MARK);
    return mark;
}

std::vector<llama_token>
LLMInference::_tokens(const std::string &text, bool start) {
    const llama_vocab *vocab = llama_model_get_vocab(_model);
    std::vector<llama_token> out;
    auto add = [&](const std::string &part) {
        const auto more = tokenize(vocab, part, start && out.empty());
        out.insert(out.end(), more.begin(), more.end());
    };
    size_t from = 0;
    for (size_t at = text.find(MARK); at != std::string::npos; at = text.find(MARK, at + 1)) {
        int id;
        if (at < from || !pictureAt(text, at, id)) continue;
        if (at > from) add(text.substr(from, at - from));
        const int places = _prepared(id).places;
        out.push_back(-(2 + id));
        out.insert(out.end(), places - 1, INSIDE);
        from = at + 10;
        at += 9;
    }
    if (from < text.size() || out.empty()) add(text.substr(from));
    return out;
}

int
LLMInference::_readPart(const llama_token *tokens, int n, int max) {
    int count = 0;
    if (tokens[0] < 0) {
        Picture &p = _prepared(-(tokens[0] + 2));
        count = p.places;
        if (count > n) throw std::runtime_error("the image could not be read");
        if (p.chunks) {
            llama_pos next = 0;
            const auto at = (llama_pos) _kvTokens.size();
            if (mtmd_helper_eval_chunks(_vision, _ctx, p.chunks, at, 0, (int) llama_n_ubatch(_ctx), false, &next) != 0 || next != at + count)
                throw std::runtime_error("the image could not be read");
        } else if (llama_decode(_ctx, llama_batch_get_one(p.instead.data(), count)) != 0) throw std::runtime_error("llama_decode() failed");
    } else {
        while (count < std::min(n, max) && tokens[count] >= 0) count++;
        if (llama_decode(_ctx, llama_batch_get_one(const_cast<llama_token *>(tokens), count)) != 0) throw std::runtime_error("llama_decode() failed");
    }
    _evaluated(tokens, count);
    return count;
}

void
LLMInference::_evaluated(const llama_token *tokens, int n) {
    _spare = 0;
    const llama_vocab *vocab = llama_model_get_vocab(_model);
    for (int i = 0; i < n; i++) {
        if (!(_kvTokens.empty() && tokens[i] == llama_vocab_bos(vocab))) _kvText += _piece(tokens[i]);
        _kvTokens.push_back(tokens[i]);
    }
}

// Evaluate only what is new since the last turn. This compares text: the model may split a word into
// other tokens than the tokenizer does, and comparing tokens then read the whole chat again.
// The linear attention state cannot be rolled back, so anything but a continuation starts over.
void
LLMInference::_setPrompt(const std::string &prompt) {
    _spare = 0;
    const llama_vocab *vocab = llama_model_get_vocab(_model);
    if (!_kvText.empty() && prompt.size() > _kvText.size() && prompt.compare(0, _kvText.size(), _kvText) == 0) {
        _promptTokens = _tokens(prompt.substr(_kvText.size()), false);
        return;
    }
    // Go back to the last message boundary that both texts share.
    size_t keep = 0, at = 0;
    if (_canRollBack) {
        for (size_t i = 0; i < _kvTokens.size(); i++) {
            const std::string piece = i == 0 && _kvTokens[0] == llama_vocab_bos(vocab) ? "" : _piece(_kvTokens[i]);
            if (piece == _open) keep = i;
            if (prompt.compare(at, piece.size(), piece) != 0) break;
            at += piece.size();
        }
    }
    if (keep > 1) {
        _rollBack(keep);
        _promptTokens = _tokens(prompt.substr(_kvText.size()), false);
    } else {
        _forgetAll();
        _promptTokens = _tokens(prompt, true);
        // Some files leave the start token to the chat template, which we do not use.
        const llama_token bos = llama_vocab_bos(vocab);
        if (_chatTemplate != nullptr && strstr(_chatTemplate, "bos_token") != nullptr && bos != LLAMA_TOKEN_NULL && (_promptTokens.empty() || _promptTokens[0] != bos))
            _promptTokens.insert(_promptTokens.begin(), bos);
    }
}

void
LLMInference::_forgetAll() {
    _spare = 0;
    for (int i = 0; i < MAX_AGENTS; i++) closeAgent(i);
    llama_memory_clear(llama_get_memory(_ctx), true);
    _kvTokens.clear();
    _kvText.clear();
}

void
LLMInference::_freeMessages(std::vector<llama_chat_message> &messages) {
    for (llama_chat_message &message: messages) {
        free(const_cast<char *>(message.role));
        free(const_cast<char *>(message.content));
    }
    messages.clear();
}

void
LLMInference::startOver() {
    for (int i = 0; i < MAX_AGENTS; i++) closeAgent(i);
    if (_ownFormat) stopCompletion(); // keeps the part written so far
    _ready.clear();
    _response.clear();
    _cacheResponseTokens.clear();
    if (_messages.size() > 1) { // more than instructions
        _freeMessages(_lastChat);
        _lastChat = std::move(_messages);
        _messages.clear();
    }
    _freeMessages(_messages);
    _forgetPictures();
    llama_sampler_reset(_sampler);
    if (!_canRollBack) _forgetAll(); // otherwise the next prompt keeps the part it has in common
}

bool
LLMInference::resumeChat() {
    if (_lastChat.empty() || _messages.size() > 1) return false;
    const bool system = strcmp(_lastChat[0].role, "system") == 0;
    if (system != !_messages.empty()) return false;
    if (system && (strcmp(_messages[0].role, "system") != 0 || strcmp(_messages[0].content, _lastChat[0].content) != 0)) return false;
    _freeMessages(_messages);
    _messages = std::move(_lastChat);
    _lastChat.clear();
    return true;
}

std::string
LLMInference::exportMessages() {
    if (_ownFormat) stopCompletion(); // keeps the part written so far
    std::string out;
    auto add = [&](const char *text) {
        const uint32_t n = strlen(text);
        out.append((const char *) &n, sizeof(n)).append(text, n);
    };
    for (const auto &msg : _messages) { add(msg.role); add(msg.content); }
    return out;
}

bool
LLMInference::importMessages(const std::string &data) {
    std::vector<std::string> parts;
    for (size_t at = 0; at < data.size();) {
        uint32_t n;
        if (data.size() - at < sizeof(n)) return false;
        memcpy(&n, data.data() + at, sizeof(n));
        at += sizeof(n);
        if (data.size() - at < n) return false;
        parts.emplace_back(data, at, n);
        at += n;
    }
    if (parts.empty() || parts.size() % 2) return false;
    _freeMessages(_messages);
    for (size_t i = 0; i < parts.size(); i += 2) _messages.push_back({strdup(parts[i].c_str()), strdup(parts[i + 1].c_str())});
    return true;
}

std::vector<llama_token>
LLMInference::saveMemory(const char *path) const {
    if (!_canRollBack || _kvTokens.empty()) return {};
    const std::string part = std::string(path) + ".part";
    if (llama_state_seq_save_file(_ctx, part.c_str(), 0, nullptr, 0) == 0 || rename(part.c_str(), path) != 0) {
        unlink(part.c_str());
        return {};
    }
    return _kvTokens;
}

bool
LLMInference::loadMemory(const char *path, const std::vector<llama_token> &tokens) {
    if (!_canRollBack || tokens.empty() || tokens.size() >= llama_n_ctx(_ctx) || access(path, R_OK) != 0) return false;
    _forgetAll();
    size_t n = 0;
    llama_token none;
    if (llama_state_seq_load_file(_ctx, path, 0, &none, 0, &n) == 0
        || llama_memory_seq_pos_max(llama_get_memory(_ctx), 0) + 1 != (llama_pos) tokens.size()) {
        _forgetAll();
        return false;
    }
    _evaluated(tokens.data(), (int) tokens.size());
    return true;
}

int
LLMInference::countTokens(const char *text) const {
    const std::string all(text);
    int id, pictures = 0;
    for (size_t at = all.find(MARK); at != std::string::npos; at = all.find(MARK, at + 1)) {
        if (!pictureAt(all, at, id)) continue;
        const auto p = _pictures.find(id);
        if (p != _pictures.end()) pictures += p->second.places ? p->second.places : p->second.about;
    }
    return (int) tokenize(llama_model_get_vocab(_model), all, false).size() + pictures;
}

LLMInference::Agent &
LLMInference::_agent(int id) {
    if (id < 0 || id >= MAX_AGENTS || !_agents[id].open) throw std::runtime_error("no such helper");
    return _agents[id];
}

llama_token
LLMInference::_special(const char *text) const {
    const auto tokens = tokenize(llama_model_get_vocab(_model), text, false);
    return tokens.size() == 1 ? tokens[0] : LLAMA_TOKEN_NULL;
}

std::string
LLMInference::_instructions() const {
    std::string out = _system;
    if (!_messages.empty() && strcmp(_messages[0].role, "system") == 0) out += _open + "system\n" + _messages[0].content + _close;
    return out;
}

int
LLMInference::openAgent() {
    if (!_canRollBack) return -1;
    for (int id = 0; id < MAX_AGENTS; id++) {
        Agent &a = _agents[id];
        if (a.open) continue;
        a = Agent();
        a.open = true;
        a.sampler = llama_sampler_clone(_sampler);
        llama_sampler_reset(a.sampler);
        // What the main chat has read of the instructions need not be read again.
        const llama_vocab *vocab = llama_model_get_vocab(_model);
        const std::string wanted = _instructions();
        size_t chars = 0, n = 0;
        if (!wanted.empty() && _kvText.compare(0, wanted.size(), wanted) == 0) {
            while (n < _kvTokens.size() && chars < wanted.size()) {
                if (!(n == 0 && _kvTokens[0] == llama_vocab_bos(vocab))) chars += tokenToPiece(vocab, _kvTokens[n]).size();
                n++;
            }
        }
        if (n > 0 && chars == wanted.size()) {
            llama_memory_seq_cp(llama_get_memory(_ctx), 0, id + 1, 0, (llama_pos) n);
            a.tokens = a.shared = n;
        } else a.pending = tokenize(vocab, wanted);
        return id;
    }
    return -1;
}

void
LLMInference::askAgent(int id, const char *query) {
    Agent &a = _agent(id);
    const std::string text = a.asked && _isResults(query) ? std::string(query)
            : (a.asked ? _close : "") + _open + "user\n" + query + _close + _open + _assistantRole + "\n" + _noThink;
    const auto more = tokenize(llama_model_get_vocab(_model), text, false);
    a.pending.insert(a.pending.end(), more.begin(), more.end());
    a.pieces.clear();
    a.part.clear();
    a.asked = a.writing = true;
}

int
LLMInference::room() const {
    size_t used = _kvTokens.size() - _spare;
    for (const Agent &a : _agents) if (a.open) used += a.tokens - a.shared;
    return (int) llama_n_ctx(_ctx) - (int) used;
}

void
LLMInference::stepAgents() {
    constexpr int READ = 256, READ_BESIDE = 96; // a shorter part while others write, so that they are not held up
    if (!_agentBatch.token) _agentBatch = llama_batch_init(READ + MAX_AGENTS, 0, 1);
    batchClear(_agentBatch);
    int count[MAX_AGENTS] = {}, last[MAX_AGENTS] = {};
    int free = room();
    bool writers = false;
    auto add = [&](int id, int n) {
        Agent &a = _agents[id];
        if (n > free) { a.error = "context size reached"; a.writing = false; return; }
        for (int i = 0; i < n; i++) batchAdd(_agentBatch, a.pending[i], (llama_pos) (a.tokens + i), id + 1, i + 1 == (int) a.pending.size());
        count[id] = n;
        last[id] = _agentBatch.n_tokens - 1;
        free -= n;
    };
    for (int id = 0; id < MAX_AGENTS; id++) if (_agents[id].writing && _agents[id].pending.size() == 1) { add(id, 1); writers = true; }
    int part = writers ? READ_BESIDE : READ;
    for (int id = 0; id < MAX_AGENTS; id++) {
        const int n = std::min<int>(part, _agents[id].pending.size());
        if (!_agents[id].writing || _agents[id].pending.size() < 2 || n == 0) continue;
        add(id, n);
        part -= n;
    }
    if (_agentBatch.n_tokens == 0) return;
    if (llama_decode(_ctx, _agentBatch) != 0) {
        for (int id = 0; id < MAX_AGENTS; id++) if (count[id]) { _agents[id].error = "llama_decode() failed"; _agents[id].writing = false; }
        return;
    }
    const llama_vocab *vocab = llama_model_get_vocab(_model);
    for (int id = 0; id < MAX_AGENTS; id++) {
        if (!count[id]) continue;
        Agent &a = _agents[id];
        a.pending.erase(a.pending.begin(), a.pending.begin() + count[id]);
        a.tokens += count[id];
        if (!a.pending.empty()) continue;
        if (a.forbidden != LLAMA_TOKEN_NULL) llama_get_logits_ith(_ctx, last[id])[a.forbidden] = -INFINITY;
        const llama_token token = llama_sampler_sample(a.sampler, _ctx, last[id]);
        if (llama_vocab_is_eog(vocab, token)) { a.writing = false; continue; }
        a.pending.push_back(token);
        a.part += tokenToPiece(vocab, token);
        if (_isValidUtf8(a.part.c_str())) { a.pieces.push_back(a.part); a.part.clear(); }
    }
}

std::string
LLMInference::takeFromAgent(int id) {
    Agent &a = _agent(id);
    if (!a.error.empty()) throw std::runtime_error(a.error);
    if (a.pieces.empty()) return a.writing ? "" : "[EOG]";
    const std::string piece = a.pieces.front();
    a.pieces.pop_front();
    return piece;
}

int
LLMInference::agentLeft(int id) const {
    return id >= 0 && id < MAX_AGENTS ? (int) _agents[id].pending.size() : 0;
}

void
LLMInference::forbidAgent(int id, const char *text) { _agent(id).forbidden = _special(text); }

void
LLMInference::stopAgent(int id) {
    if (id < 0 || id >= MAX_AGENTS || !_agents[id].open) return;
    _agents[id].writing = false;
    _agents[id].pending.clear();
    _agents[id].pieces.clear();
}

void
LLMInference::closeAgent(int id) {
    if (id < 0 || id >= MAX_AGENTS || !_agents[id].open) return;
    llama_memory_seq_rm(llama_get_memory(_ctx), id + 1, -1, -1);
    llama_sampler_free(_agents[id].sampler);
    _agents[id] = Agent();
}

void
LLMInference::_rollBack(size_t tokens) {
    if (tokens >= _kvTokens.size()) return;
    const llama_vocab *vocab = llama_model_get_vocab(_model);
    size_t chars = 0;
    for (size_t i = tokens; i < _kvTokens.size(); i++) chars += _piece(_kvTokens[i]).size();
    llama_memory_seq_rm(llama_get_memory(_ctx), 0, (llama_pos) tokens, -1);
    _kvTokens.resize(tokens);
    _kvText.resize(_kvText.size() - chars);
}

bool
LLMInference::saveState(const char *path) const {
    if (!_canRollBack || _kvTokens.empty()) return false;
    const std::string part = std::string(path) + ".part"; // never leave a half-written file under the final name
    if (llama_state_seq_save_file(_ctx, part.c_str(), 0, _kvTokens.data(), _kvTokens.size()) == 0) return false;
    return rename(part.c_str(), path) == 0;
}

bool
LLMInference::loadState(const char *path) {
    if (!_canRollBack || access(path, R_OK) != 0) return false;
    if (!_messages.empty() && !_kvText.empty()) {
        const std::string wanted = _formatChat(false);
        if (_kvText.compare(0, wanted.size(), wanted) == 0) return true; // still there from the last chat
    }
    _forgetAll();
    std::vector<llama_token> tokens(llama_n_ctx(_ctx));
    size_t n = 0;
    if (llama_state_seq_load_file(_ctx, path, 0, tokens.data(), tokens.size(), &n) == 0 || n == 0) {
        llama_memory_clear(llama_get_memory(_ctx), true);
        return false;
    }
    _evaluated(tokens.data(), (int) n);
    return true;
}

std::vector<llama_token>
LLMInference::_guess() const {
    constexpr int MIN_MATCH = 3, MAX_MATCH = 12, MAX_GUESS = 7;
    std::vector<llama_token> text(_kvTokens);
    text.push_back(_currToken);
    const int n = (int) text.size();
    int best = 0, from = 0;
    for (int end = n - 1; end >= MIN_MATCH; end--) { // latest first; `end` is where the guess would start
        int len = 0;
        while (len < MAX_MATCH && len < end && text[end - 1 - len] == text[n - 1 - len]) len++;
        if (len > best) { best = len; from = end; if (len == MAX_MATCH) break; }
    }
    if (best < MIN_MATCH) return {};
    const int count = std::min({n - from, MAX_GUESS, best < 5 ? 3 : MAX_GUESS});
    const auto start = text.begin() + from;
    return {start, std::find_if(start, start + count, [](llama_token t) { return t < 0; })}; // never a picture
}

// Evaluates the pending tokens, with guesses if they are paying off, and fills _ready.
void
LLMInference::_decodeAndSample() {
    const llama_vocab *vocab = llama_model_get_vocab(_model);
    const bool single = _batch->n_tokens == 1;
    std::vector<llama_token> tokens(_batch->token, _batch->token + _batch->n_tokens), guess;
    if (single && _canRollBack && _guessPause-- <= 0) {
        _guessPause = 0;
        guess = _guess();
        const size_t room = llama_n_ctx(_ctx) - _nCtxUsed - 1;
        if (guess.size() > room) guess.resize(room);
    }
    const auto start = ggml_time_us();
    const int first = (int) tokens.size() - 1;
    tokens.insert(tokens.end(), guess.begin(), guess.end());
    std::vector<int8_t> logits(tokens.size(), 0);
    std::fill(logits.begin() + first, logits.end(), 1);
    llama_batch batch = llama_batch_get_one(tokens.data(), (int) tokens.size());
    batch.logits = logits.data();
    const int status = llama_decode(_ctx, batch);
    if (status == 1) throw std::runtime_error("context size reached");
    if (status != 0) throw std::runtime_error("llama_decode() failed");
    if (_ownFormat) _evaluated(tokens.data(), (int) tokens.size());

    size_t accepted = 0;
    for (;; accepted++) {
        const int at = first + (int) accepted;
        if (_forbidden != LLAMA_TOKEN_NULL) llama_get_logits_ith(_ctx, at)[_forbidden] = -INFINITY;
        const llama_token token = llama_sampler_sample(_sampler, _ctx, at);
        _ready.push_back(token);
        if (llama_vocab_is_eog(vocab, token) || accepted == guess.size() || guess[accepted] != token) break;
    }
    if (!guess.empty()) _rollBack(_kvTokens.size() - (guess.size() - accepted));
    _statSteps++; _statGuessed += guess.size(); _statAccepted += accepted;

    // Several tokens at once cost more than one, by how much depends on the phone: compare and pause if it is slower.
    if (single) {
        Pace &pace = guess.empty() ? _plain : _guessed;
        pace.us += (double) (ggml_time_us() - start); pace.tokens += (int) accepted + 1;
        if (pace.tokens > 64) { pace.us /= 2; pace.tokens /= 2; }
        if (!guess.empty() && ++_guessTrials >= 6) {
            _guessTrials = 0;
            if (_plain.tokens >= 4 && _guessed.us / _guessed.tokens > _plain.us / _plain.tokens) { _guessPause = 48; _guessed = {}; }
        }
    }
}

void
LLMInference::forbid(const char *text) {
    _forbidden = _special(text);
}

bool
LLMInference::_isValidUtf8(const char *response) {
    if (!response) {
        return true;
    }
    const unsigned char *bytes = (const unsigned char *) response;
    int num;
    while (*bytes != 0x00) {
        if ((*bytes & 0x80) == 0x00) {
            num = 1;
        } else if ((*bytes & 0xE0) == 0xC0) {
            num = 2;
        } else if ((*bytes & 0xF0) == 0xE0) {
            num = 3;
        } else if ((*bytes & 0xF8) == 0xF0) {
            num = 4;
        } else {
            return false;
        }
        bytes += 1;
        for (int i = 1; i < num; ++i) {
            if ((*bytes & 0xC0) != 0x80) {
                return false;
            }
            bytes += 1;
        }
    }
    return true;
}

int
LLMInference::readPrompt(int maxTokens) {
    if (!_ownFormat || !_batch || !_ready.empty()) return 0;
    if (_batch->n_tokens <= maxTokens && std::none_of(_batch->token, _batch->token + _batch->n_tokens, [](llama_token t) { return t < 0; })) return 0;
    if (_kvTokens.size() + _batch->n_tokens > llama_n_ctx(_ctx)) throw std::runtime_error("context size reached");
    const int n = _readPart(_batch->token, _batch->n_tokens, maxTokens);
    _batch->token += n;
    _batch->n_tokens -= n;
    return _batch->n_tokens;
}

std::string
LLMInference::completionLoop() {
    uint32_t contextSize = llama_n_ctx(_ctx);
    _nCtxUsed = llama_memory_seq_pos_max(llama_get_memory(_ctx), 0) + 1;
    auto start = ggml_time_us();
    if (_ready.empty()) {
        if (_nCtxUsed + _batch->n_tokens > contextSize) {
            throw std::runtime_error("context size reached");
        }
        _decodeAndSample();
    }
    _currToken = _ready.front();
    _ready.pop_front();
    
    // Check if token is EOG or if the text so far contains stop markers
    bool is_eog = llama_vocab_is_eog(llama_model_get_vocab(_model), _currToken);
    
    std::string piece = tokenToPiece(llama_model_get_vocab(_model), _currToken);
    
    // Check for stop sequences in the cumulative response
    static const std::vector<std::string> stop_sequences = {
        "<turn|", "<|turn_end|>", "<turn_end|>", "<start_of_turn>", "<end_of_turn>", "###", "System instruction:"
    };

    std::string current_full = _response + _cacheResponseTokens + piece;
    for (const auto& stop : stop_sequences) {
        if (_ownFormat) break; // has a proper end-of-turn token; "###" would cut off Markdown headings
        if (current_full.find(stop) != std::string::npos) {
            is_eog = true;
            break;
        }
    }

    if (is_eog) {
        addChatMessage(strdup(_response.data()), "assistant");
        _response.clear();
        return "[EOG]";
    }

    auto end = ggml_time_us();
    _responseGenerationTime += (end - start);
    _responseNumTokens += 1;
    _cacheResponseTokens += piece;

    _batch->token = &_currToken;
    _batch->n_tokens = 1;

    if (_isValidUtf8(_cacheResponseTokens.c_str())) {
        _response += _cacheResponseTokens;
        std::string valid_utf8_piece = _cacheResponseTokens;
        _cacheResponseTokens.clear();
        return valid_utf8_piece;
    }

    return "";
}

void
LLMInference::stopCompletion() {
    // Checked guesses that were not returned are not part of the reply. The last one was not evaluated yet.
    if (_ready.size() > 1 && _kvTokens.size() >= _ready.size()) _rollBack(_kvTokens.size() - (_ready.size() - 1));
    _ready.clear();
    if (_storeChats && !_response.empty()) {
        addChatMessage(_response.c_str(), "assistant");
    }
    _response.clear();
    _cacheResponseTokens.clear();
}

LLMInference::~LLMInference() {
    _freeMessages(_messages);
    for (int i = 0; i < MAX_AGENTS; i++) closeAgent(i);
    if (_agentBatch.token) llama_batch_free(_agentBatch);
    _forgetPictures();
    if (_ctx) llama_free(_ctx);
    if (_model) llama_model_free(_model);
    delete _batch;
    if (_sampler) llama_sampler_free(_sampler);
}

std::string
LLMInference::benchModel(int pp, int tg, int pl, int nr) {
    g_batch     = llama_batch_init(pp, 0, pl);
    auto pp_avg = 0.0;
    auto tg_avg = 0.0;
    auto pp_std = 0.0;
    auto tg_std = 0.0;

    int i, j;
    int nri;
    for (nri = 0; nri < nr; nri++) {
        batchClear(g_batch);
        const int n_tokens = pp;
        for (i = 0; i < n_tokens; i++) {
            batchAdd(g_batch, 1, i, 0, false);
        }
        g_batch.logits[g_batch.n_tokens - 1] = true;
        llama_memory_clear(llama_get_memory(this->_ctx), false);

        const auto t_pp_start = ggml_time_us();
        if (llama_decode(this->_ctx, g_batch) != 0) {
            LOGe("llama_decode() failed during prompt processing");
        }
        const auto t_pp_end = ggml_time_us();

        llama_memory_clear(llama_get_memory(this->_ctx), false);
        const auto t_tg_start = ggml_time_us();
        for (i = 0; i < tg; i++) {
            batchClear(g_batch);
            for (j = 0; j < pl; j++) {
                batchAdd(g_batch, 0, i, j, true);
            }
            if (llama_decode(this->_ctx, g_batch) != 0) {
                LOGe("llama_decode() failed during text generation");
            }
        }
        const auto t_tg_end = ggml_time_us();

        llama_memory_clear(llama_get_memory(this->_ctx), false);

        const auto t_pp = double(t_pp_end - t_pp_start) / 1000000.0;
        const auto t_tg = double(t_tg_end - t_tg_start) / 1000000.0;
        const auto speed_pp = double(pp) / t_pp;
        const auto speed_tg = double(pl * tg) / t_tg;

        pp_avg += speed_pp;
        tg_avg += speed_tg;
        pp_std += speed_pp * speed_pp;
        tg_std += speed_tg * speed_tg;
    }

    llama_batch_free(g_batch);

    pp_avg /= double(nr);
    tg_avg /= double(nr);

    if (nr > 1) {
        pp_std = sqrt(pp_std / double(nr - 1) - pp_avg * pp_avg * double(nr) / double(nr - 1));
        tg_std = sqrt(tg_std / double(nr - 1) - tg_avg * tg_avg * double(nr) / double(nr - 1));
    } else {
        pp_std = 0;
        tg_std = 0;
    }

    char model_desc[128];
    llama_model_desc(this->_model, model_desc, sizeof(model_desc));
    const auto model_size     = double(llama_model_size(this->_model)) / 1024.0 / 1024.0 / 1024.0;
    const auto model_n_params = double(llama_model_n_params(this->_model)) / 1e9;

    std::stringstream result;
    result << std::setprecision(3);
    result << "Model: " << model_desc << " | " << model_size << " GiB | " << model_n_params << "B params\n";
    result << "PP " << pp << ": " << pp_avg << " +/- " << pp_std << " t/s\n";
    result << "TG " << tg << ": " << tg_avg << " +/- " << tg_std << " t/s\n";
    return result.str();
}
