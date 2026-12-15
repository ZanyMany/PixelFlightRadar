# The UVC library's native code calls back into these Java classes by name (JNI).
-keep class com.serenegiant.** { *; }
-keep class com.herohan.uvcapp.** { *; }
-dontwarn com.serenegiant.**
-dontwarn com.herohan.**
-dontwarn cn.hutool.**
