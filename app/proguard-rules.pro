# Keep Live Translate WebSocket DTOs if minify is enabled later.
-keepclassmembers class com.livetranslate.app.live.** { *; }
# sherpa-onnx is called through JNI; keep its Kotlin API intact if minify is enabled later.
-keep class com.k2fsa.sherpa.onnx.** { *; }
