# JNI entry points (FFmpeg decoders, Zig DSP)
-keepclasseswithmembernames class * { native <methods>; }
-keep,includedescriptorclasses class androidx.media3.decoder.ffmpeg.FfmpegAudioDecoder {
  private java.nio.ByteBuffer growOutputBuffer(androidx.media3.decoder.SimpleDecoderOutputBuffer, int);
}
# Called from lumia_ffvideo.c
-keep class androidx.media3.decoder.VideoDecoderOutputBuffer { *; }
-keep class androidx.media3.decoder.DecoderOutputBuffer { long timeUs; }
-keep class androidx.media3.decoder.ffmpeg.** { *; }
-keep class bob.lumia.play.audio.ZigDsp { *; }
-dontwarn org.checkerframework.**
-dontwarn kotlin.annotations.jvm.**
-dontwarn javax.annotation.**

# 1.0-alpha2: readable error reports. Keep Media3 class names (not members) and line numbers so the in-app
# "Last error" text and logcat traces name the real class (was "r1.u0: u1.k"). mapping.txt ships next to the APK.
-keepnames class androidx.media3.**
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile
