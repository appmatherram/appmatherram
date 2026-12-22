# Reglas R8 / ProGuard optimizadas para MATHERRAM

-keepattributes Signature,InnerClasses,EnclosingMethod,SourceFile,LineNumberTable
-keep @androidx.annotation.Keep class * { *; }
-keepclassmembers class com.example.domain.model.** { *; }

# Coroutines & WorkManager
-dontwarn kotlinx.coroutines.**
-keepclassmembers class * extends androidx.work.CoroutineWorker {
    public <init>(android.content.Context, androidx.work.WorkerParameters);
}

# PDFBox Android & BouncyCastle
-keep class com.tom_roush.pdfbox.** { *; }
-keep class com.tom_roush.fontbox.** { *; }
-dontwarn com.tom_roush.pdfbox.**
-dontwarn com.tom_roush.fontbox.**
-dontwarn org.bouncycastle.**
-dontwarn javax.naming.**
-dontwarn java.awt.**

# ML Kit (Text Recognition, Barcode Scanning, Document Scanner)
-keep class com.google.mlkit.** { *; }
-dontwarn com.google.mlkit.**

# OkHttp
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn org.conscrypt.**
-dontwarn org.openjsse.**
-dontwarn org.bouncycastle.jsse.**
