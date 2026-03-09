# Audio Proxy Client - ProGuard Rules

# Keep Concentus Opus library
-keep class org.concentus.** { *; }

# Keep the data class
-keep class com.audioproxy.client.AudioFrame { *; }
