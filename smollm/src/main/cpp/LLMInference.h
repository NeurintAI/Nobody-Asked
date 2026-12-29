#ifndef LLMINFERENCE_H
#define LLMINFERENCE_H

#include "llama.h"
#include <stdexcept>
#include "ggml.h"
#include <cstdint>
#include <deque>
#include <map>
#include <string>
#include <vector>

struct mtmd_context;
struct mtmd_input_chunks;

class LLMInference {
public:
    void loadModel(const char *model_path, float minP, float temperature, float topP, int topK,
                   float repeatPenalty, bool storeChats, long contextSize, const char *chatTemplate,
                   int nThreads, bool useMmap, bool useMlock);
    void addChatMessage(const char *message, const char *role);
    float getResponseGenerationTime() const;
    int getContextSizeUsed() const;
    void startCompletion(const char *query);
    int readPrompt(int maxTokens); // after startCompletion(): reads a part; returns how much is left, 0 when completionLoop() can do the rest
    std::string completionLoop();
    void stopCompletion();
    void forbid(const char *text); // replies will not contain this special token; "" allows everything again
    int prefill(int maxTokens); // evaluates part of the chat so far; returns how many tokens are left
    // The text read so far (the instructions), kept in a file so that the next start can skip reading it.
    bool saveState(const char *path) const;
    bool loadState(const char *path); // call after adding the system message; leaves out what is read already
    void startOver();    // a new chat with the same model; the last one is kept for resumeChat()
    bool resumeChat();   // back to the last chat; call after adding the same system message
    int countTokens(const char *text) const;
    // Pictures: a message names one as \x1A, eight hex digits, \x1A. It must be added before it is read.
    bool setVision(const char *path, int maxTokens); // the model's vision file, loaded with the first picture; false if this model cannot use one
    void addPicture(int id, std::vector<uint8_t> file, int tokens); // a JPEG or PNG; tokens: about how many it takes
    // A chat for later: its messages exactly as the model saw them, and what it remembers of them (without any text).
    std::string exportMessages();
    bool importMessages(const std::string &data); // replaces the messages, also the instructions
    std::vector<llama_token> saveMemory(const char *path) const; // the tokens that belong to the file; empty if it failed
    bool loadMemory(const char *path, const std::vector<llama_token> &tokens);
    // Helpers: chats of their own that start from the same instructions, next to the main one. They write at the same time.
    static constexpr int MAX_AGENTS = 4;
    int openAgent();     // returns its number, or -1
    void askAgent(int id, const char *query);
    void stepAgents();   // one evaluation for all of them: each reads a part of its message or writes a token
    std::string takeFromAgent(int id); // the next piece of its reply, "" if there is none yet, "[EOG]" at the end
    int agentLeft(int id) const;       // tokens it has yet to read
    void forbidAgent(int id, const char *text);
    void stopAgent(int id);
    void closeAgent(int id);
    int room() const;    // free tokens in the context memory, which all chats share
    std::string benchModel(int pp, int tg, int pl, int nr);
    ~LLMInference();

private:
    llama_model *_model = nullptr;
    llama_context *_ctx = nullptr;
    llama_sampler *_sampler = nullptr;
    llama_batch *_batch = nullptr;
    llama_token _currToken;

    std::vector<llama_chat_message> _messages;
    std::vector<char> _formattedMessages;
    std::vector<llama_token> _promptTokens;
    std::string _response;
    std::string _cacheResponseTokens;
    const char *_chatTemplate = nullptr;
    bool _storeChats = true;
    std::string _assistantRole = "assistant";

    int64_t _responseGenerationTime = 0;
    int _responseNumTokens = 0;
    int _nCtxUsed = 0;

    llama_batch g_batch;

    bool _ownFormat = false;       // chat format below instead of the built-in templates
    std::string _system, _noThink, _open = "<|im_start|>", _close = "<|im_end|>\n", _results;
    bool _isResults(const char *text) const;
    std::vector<llama_token> _kvTokens; // tokens already evaluated into the context memory
    std::string _formatChat(bool reply = true) const;
    size_t _spare = 0;                  // tokens at the end that belong to the last chat and may go
    std::string _kvText;                // the same as text
    llama_token _forbidden = LLAMA_TOKEN_NULL;
    void _evaluated(const llama_token *tokens, int n);
    void _setPrompt(const std::string &prompt);

    // In the token lists a picture is -(2 + its number), followed by INSIDE for each further place it takes.
    static constexpr llama_token INSIDE = -1;
    struct Picture {
        int about = 0, places = 0; // tokens: expected, and exactly once it is prepared
        std::vector<uint8_t> file;
        mtmd_input_chunks *chunks = nullptr;
        std::vector<llama_token> instead; // if it is gone
    };
    std::map<int, Picture> _pictures;
    std::string _visionPath;
    int _pictureMax = 0;
    mtmd_context *_vision = nullptr;
    void _forgetPictures();
    Picture &_prepared(int id);
    std::string _piece(llama_token token) const;
    std::vector<llama_token> _tokens(const std::string &text, bool start); // of text with pictures
    int _readPart(const llama_token *tokens, int n, int max); // evaluates up to max tokens or one picture; returns how many

    void _forgetAll();
    static void _freeMessages(std::vector<llama_chat_message> &messages);
    std::vector<llama_chat_message> _lastChat;
    struct Agent {               // number i is sequence i + 1 of the context memory
        bool open = false, writing = false, asked = false;
        std::vector<llama_token> pending;  // not evaluated yet
        size_t tokens = 0, shared = 0;     // evaluated; of these, instructions in common with the main chat
        std::deque<std::string> pieces;
        std::string part, error;           // part: an unfinished character
        llama_sampler *sampler = nullptr;
        llama_token forbidden = LLAMA_TOKEN_NULL;
    } _agents[MAX_AGENTS];
    llama_batch _agentBatch = {};
    Agent &_agent(int id);
    std::string _instructions() const;
    llama_token _special(const char *text) const;
    void _rollBack(size_t tokens); // forgets all but the first tokens

    // Guessing ahead: when the last few tokens occurred before, the tokens that followed them are checked
    // together with the next one. Every token still comes from the model's own prediction.
    bool _canRollBack = false;
    std::deque<llama_token> _ready;     // sampled but not returned yet
    std::vector<llama_token> _guess() const;
    void _decodeAndSample();
    struct Pace { double us = 0; int tokens = 0; } _plain, _guessed; // recent speed without and with guesses
    int _guessTrials = 0, _guessPause = 0;
    long _statSteps = 0, _statGuessed = 0, _statAccepted = 0;

    static bool _isValidUtf8(const char *response);
};

#endif // LLMINFERENCE_H
