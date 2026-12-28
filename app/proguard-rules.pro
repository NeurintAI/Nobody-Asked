# Called from native code by name.
-keep class com.jegly.offlineLLM.smollm.** { *; }
-dontwarn org.slf4j.**
-dontwarn com.google.re2j.**
-dontwarn org.jspecify.annotations.**
