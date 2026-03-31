# BouncyCastle: keep crypto provider registration
-keep class org.bouncycastle.jce.provider.BouncyCastleProvider { *; }
-keep class org.bouncycastle.crypto.** { *; }
# FIX: Cipher.getInstance("ChaCha20-Poly1305","BC") looks up algorithm implementations via
# reflection in org.bouncycastle.jcajce.provider.**.  The previous rules only kept
# org.bouncycastle.crypto.** which is the low-level API — the JCE bridge classes live in
# org.bouncycastle.jcajce.** and were being stripped by R8 in release builds, causing
# NoSuchAlgorithmException at runtime.
-keep class org.bouncycastle.jcajce.** { *; }
-dontwarn org.bouncycastle.**

# kotlinx.serialization
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.AnnotationsKt
-keep,includedescriptorclasses class com.remoteunlock.**$$serializer { *; }
-keepclassmembers class com.remoteunlock.** {
    *** Companion;
}
-keepclasseswithmembers class com.remoteunlock.** {
    kotlinx.serialization.KSerializer serializer(...);
}

# DataStore
-keep class androidx.datastore.** { *; }
