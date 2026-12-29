# Nobody Asked

A private AI agent for Android. The model runs on your device, and nothing happens without your permission.

- **Local:** no account, and your chats are not sent to a server.
- **Agentic:** searches the web, works with files, sets timers and alarms, drafts messages and calendar events, and runs several agents at once.
- **Sees images:** ask about photos, screenshots and scanned pages with a model that can see, such as Gemma 4. The app reads from the model file what it can do.
- **Reads your files:** attach text, code, PDF, Word, PowerPoint, OpenDocument and e-book files, or share them from other apps.
- **Handles long chats:** shows how much of the model's memory is used and summarizes older messages when it fills up. The summary is there to read.
- **Controlled:** every action is off, asks first, or follows a rule you set.
- **Transparent:** you see what leaves the device and where it goes, and every action is logged.
- **Open:** use any compatible GGUF model, and export your chats at any time.

## Install
Download the APK from [Releases](https://github.com/NeurintAI/Nobody-Asked/releases), or add `https://github.com/NeurintAI/Nobody-Asked` to [Obtainium](https://obtainium.imranr.dev) for automatic updates.

## Requirements
- Android 15 or later
- A 64-bit Arm processor with i8mm support
- Memory for the model you choose; the app checks this before a download

## Models
Models can be downloaded in the app, added by link, or imported from a file. The app offers [MiniCPM5](https://huggingface.co/openbmb) by OpenBMB in several sizes, with [versions optimized by Neurint](https://huggingface.co/Neurint), and [Gemma 4](https://huggingface.co/google/gemma-4-E4B-it) E2B and E4B by Google.

## Permissions
Each kind of action can be set to Off, Ask or Allow. Rules make exceptions for a site, folder, file or app, for one chat or for all.

- The app has no storage permission. It only sees folders you select.
- Agents follow the same rules, and cannot change files or control the device.
- When private files and web content meet in one chat, the app asks again before anything is sent.
- Messages and calendar events are only prepared. You send or save them yourself.

Web searches use Exa or Bing, with Wikipedia as a fallback.

## Building
Requires JDK 21, Android SDK 36, NDK 27.2.12479018 and CMake 3.22.1 or later.

```bash
scripts/llama.sh            # fetches llama.cpp and applies the patches
./gradlew assembleRelease
```

Run the tests with `./gradlew testDebugUnitTest`.

## License
Apache 2.0. See [LICENSE](LICENSE) and [THIRD-PARTY.md](THIRD-PARTY.md).
