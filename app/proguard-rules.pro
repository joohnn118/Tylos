-keepattributes SourceFile,LineNumberTable
-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod
-renamesourcefileattribute SourceFile

-keep class kotlin.Metadata { *; }
-dontwarn kotlinx.coroutines.**
-keepclassmembers class kotlinx.coroutines.** { volatile <fields>; }

# Kotlinx Serialization (ThemeTokens & Backup DTOs)
-keepattributes RuntimeVisibleAnnotations,AnnotationDefault
-keep,includedescriptorclasses class com.udm.**$$serializer { *; }
-keepclassmembers class com.udm.** {
    *** Companion;
}
-keepclasseswithmembers class com.udm.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep @kotlinx.serialization.Serializable class com.udm.** { *; }
-dontwarn kotlinx.serialization.**

-keep class com.udm.designsystem.ThemeTokens { *; }
-keep class com.udm.designsystem.ThemeTokens$* { *; }
-keep class com.udm.data.UdmExportEnvelope { *; }
-keep class com.udm.data.UdmExportEnvelope$* { *; }
-keep class com.udm.data.DownloadExportDto { *; }
-keep class com.udm.data.ThemeProfileExportDto { *; }
-keep class com.udm.data.SettingsExportDto { *; }

# Room entities, DAOs & generated _Impl classes
-keep class * extends androidx.room.RoomDatabase { *; }
-keep @androidx.room.Entity class * { *; }
-keep @androidx.room.Dao interface * { *; }
-keep class com.udm.data.**_Impl { *; }
-keepclassmembers class com.udm.data.** {
    @androidx.room.* <methods>;
}
-dontwarn androidx.room.paging.**

# Hilt / Dagger / WorkManager
-keep class dagger.hilt.** { *; }
-keep class javax.inject.** { *; }
-keep class * extends dagger.hilt.android.internal.managers.ViewComponentManager { *; }
-keep @dagger.hilt.android.AndroidEntryPoint class * { *; }
-keep @dagger.hilt.InstallIn class * { *; }
-keepclasseswithmembers class * {
    @javax.inject.Inject <init>(...);
}
-dontwarn dagger.hilt.**
-keep class * extends androidx.work.ListenableWorker { *; }
# Apache Commons Compress & XZ
-dontwarn org.apache.commons.compress.**
-dontwarn org.tukaani.xz.**
-dontwarn org.brotli.dec.**
-dontwarn com.github.luben.zstd.**
-dontwarn org.osgi.framework.**
# libtorrent4j & SWIG JNI wrappers
-keep class org.libtorrent4j.** { *; }
-keep class org.libtorrent4j.swig.** { *; }
-dontwarn org.libtorrent4j.**

# OkHttp / Okio / WebKit
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
-keepnames class okhttp3.internal.publicsuffix.PublicSuffixDatabase
-keep class androidx.webkit.** { *; }
-dontwarn androidx.webkit.**
-keep class android.webkit.** { *; }
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}
-keepclassmembers class com.udm.browser.** {
    @android.webkit.JavascriptInterface <methods>;
}
# Enums & Parcelables
-keepclassmembers enum com.udm.** {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}
-keepclassmembers class * implements android.os.Parcelable {
    public static final ** CREATOR;
}

-keepclassmembers class * {
    @androidx.annotation.Keep *;
}
-keep @androidx.annotation.Keep class * { *; }
