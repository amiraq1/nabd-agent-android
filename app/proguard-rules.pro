# R8 rules for the release build.
#
# Deliberately minimal: no package-wide -keep, so the agent's own classes are renamed. The
# launcher activity and the Compose entry points are already protected by aapt_rules.txt and by
# the Compose runtime's own consumer rules.

# kotlinx.serialization resolves @Serializable classes through their generated companion and the
# synthetic serializer() factory, which are only reachable by reflection.
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.**

-keepclassmembers class **$$serializer {
    *** descriptor;
}
-keepclasseswithmembers class ** {
    kotlinx.serialization.KSerializer serializer(...);
}

# Serialization also needs the enum entries and the `Companion` holders it reflects over.
-keepclassmembers enum * {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}

# OkHttp 4 uses reflection to discover optional platform integrations (JVM/Android/BouncyCastle).
# R8 reports these as missing classes and warns loudly; the platform simply skips them at runtime.
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
-dontwarn org.slf4j.**
-dontwarn kotlinx.serialization.**
