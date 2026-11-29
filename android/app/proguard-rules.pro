# Keep Gson DTOs and Retrofit interfaces for Zerodha, Anthropic, and TradeOS Backend
-keepattributes Signature
-keepattributes *Annotation*
-keep class com.tradeos.ai.core.model.** { *; }
-keep class com.tradeos.ai.data.remote.** { *; }
-dontwarn okhttp3.**
-dontwarn okio.**
