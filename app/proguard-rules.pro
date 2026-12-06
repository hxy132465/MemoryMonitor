# Keep default rules.
-dontwarn kotlin.**

# Shizuku AIDL classes are looked up reflectively by name in ShellExec / keep-alive.
-keep class moe.shizuku.server.** { *; }
-keep class rikka.shizuku.** { *; }
-keep class androidx.annotation.** { *; }
