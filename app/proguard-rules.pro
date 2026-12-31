# CamNam ProGuard / R8 Keep Rules (Offline-Only — Zero Network / OkHttp / Cronet Rules)

# Preserve annotations, generics, and Kotlin metadata attributes needed by serialization & reflection
-keepattributes *Annotation*, InnerClasses, Signature, EnclosingMethod

# Kotlinx Serialization & Type-Safe Navigation Compose (@Serializable)
-dontnote kotlinx.serialization.AnnotationsKt
-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class com.camnam.app.**$$serializer { *; }
-keepclassmembers class com.camnam.app.** {
    *** Companion;
}
-keepclasseswithmembers class com.camnam.app.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep @kotlinx.serialization.Serializable class com.camnam.app.ui.navigation.** { *; }
-keep @kotlinx.serialization.Serializable class com.camnam.app.direct.navigation.** { *; }
-keep @kotlinx.serialization.Serializable class com.camnam.app.data.** { *; }
-keep @kotlinx.serialization.Serializable class com.camnam.app.compat.** { *; }

# Google Tink (tink-android) + Shaded Protobuf Lite (AEAD + Ed25519Verify)
-keep class com.google.crypto.tink.proto.** { *; }
-keepclassmembers class * extends com.google.crypto.tink.shaded.protobuf.GeneratedMessageLite {
    <fields>;
}
-keep class com.google.crypto.tink.subtle.Ed25519Verify { *; }
-keep class com.google.crypto.tink.integration.android.AndroidKeysetManager { *; }
-keep class com.google.crypto.tink.integration.android.AndroidKeysetManager$Builder { *; }
-keep class com.google.crypto.tink.integration.android.** { *; }
-keep class com.google.crypto.tink.aead.AeadConfig { *; }
-keep class com.google.crypto.tink.RegistryConfiguration { *; }
-keep class com.google.crypto.tink.KeysetHandle { *; }

# Jetpack DataStore & AndroidX Biometric / Lifecycle / ProcessLifecycleOwner
-keepclassmembers class * extends androidx.datastore.preferences.protobuf.GeneratedMessageLite {
    <fields>;
}
-keep class androidx.biometric.** { *; }
-keep class androidx.lifecycle.ProcessLifecycleOwner { *; }
-keep class androidx.lifecycle.ProcessLifecycleInitializer { *; }

# Media3 ExoPlayer & Offline VaultDataSource (Zero OkHttp / Cronet)
-keep class com.camnam.app.crypto.VaultDataSource* { *; }
-keep class androidx.media3.exoplayer.DefaultRenderersFactory { *; }
-keep class androidx.media3.extractor.DefaultExtractorsFactory { *; }
-keep class androidx.media3.extractor.mp4.** { *; }
-keep class androidx.media3.ui.PlayerView { *; }

# Manifest Components, AppWidgetProviders, TileService & DeviceAdminReceiver
-keep class com.camnam.app.CamNamApplication { *; }
-keep class com.camnam.app.**Activity { *; }
-keep class com.camnam.app.**Service { *; }
-keep class com.camnam.app.**Receiver { *; }
-keep class com.camnam.app.**WidgetProvider { *; }

# Hilt / Dagger
-keep class dagger.hilt.** { *; }
-keep class javax.inject.** { *; }
-keep class * extends dagger.hilt.android.internal.managers.ViewComponentManager$FragmentContextWrapper { *; }

# Shizuku (direct flavor only; -dontwarn keeps playRelease shrinker warning-free where Shizuku is absent)
-keep class rikka.shizuku.** { *; }
-keep class moe.shizuku.** { *; }
-dontwarn rikka.shizuku.**
-dontwarn moe.shizuku.**
