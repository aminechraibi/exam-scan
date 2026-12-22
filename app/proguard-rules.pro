# Google ML Kit Document Scanner
-keep class com.google.mlkit.** { *; }
-keep class com.google.android.gms.** { *; }
-dontwarn com.google.mlkit.**
-dontwarn com.google.android.gms.**

# Room entities and DAOs accessed via generated implementations
-keep class com.example.examscan.data.** { *; }

# Keep Diagnostics enums used by name in SharedPreferences
-keepclassmembers enum com.example.examscan.diagnostics.DiagnosticCategory {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}

# Keep ThemeMode enum used by name in DataStore
-keepclassmembers enum com.example.examscan.data.ThemeMode {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}

# Preserve line numbers for readable crash diagnostics
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile
