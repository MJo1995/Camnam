# CamNam ProGuard / R8 Keep Rules

# Kotlinx Serialization
-keepattributes *Annotation*, InnerClasses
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

# Google Tink (AEAD + Ed25519Verify)
-keep class com.google.crypto.tink.proto.** { *; }
-keep class com.google.crypto.tink.subtle.Ed25519Verify { *; }
-keep class com.google.crypto.tink.integration.android.** { *; }

# Jetpack DataStore
-keepclassmembers class * extends androidx.datastore.preferences.protobuf.GeneratedMessageLite {
    <fields>;
}

# Hilt / Dagger
-keep class dagger.hilt.** { *; }
-keep class javax.inject.** { *; }
-keep class * extends dagger.hilt.android.internal.managers.ViewComponentManager$FragmentContextWrapper { *; }
