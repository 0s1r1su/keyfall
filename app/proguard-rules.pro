# Keyfall R8 / ProGuard rules
-dontwarn kotlin.annotations.jvm.**
-keep class ai.onnxruntime.** { *; }
-keepclasseswithmembernames,includedescriptorclasses class com.keyfall.app.mir.** { native <methods>; }
-keepclasseswithmembernames,includedescriptorclasses class com.keyfall.app.audio.** { native <methods>; }
-keep class com.keyfall.app.mir.KfMirData { *; }
