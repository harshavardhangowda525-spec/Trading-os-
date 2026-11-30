# Keep Gson DTOs while allowing aggressive R8 dead-code elimination across stdlib/coroutines
-keepattributes Signature
-keepattributes *Annotation*
-keep class com.tradeos.ai.core.model.** { *; }
-dontwarn sun.misc.Unsafe
