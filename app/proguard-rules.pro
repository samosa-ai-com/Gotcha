# R8 shrinks and optimizes release builds but keeps class and method names, so crash
# reports stay readable and code that looks classes up by name still works. Line
# numbers in stack traces are R8's own: map them back with that build's mapping.txt.
-dontobfuscate

# pdfbox reads JPEG 2000 images only when the optional jp2-android codec is present.
-dontwarn com.gemalto.jp2.**

# Retrofit 2.9.0 predates its own R8 full-mode rules (shipped from 2.10.0). Without
# these, suspend functions lose the Continuation generic type and every API call fails.
-keepattributes Signature, InnerClasses, EnclosingMethod
-keepattributes RuntimeVisibleAnnotations, RuntimeVisibleParameterAnnotations, AnnotationDefault
-keepclassmembers,allowshrinking,allowobfuscation interface * {
    @retrofit2.http.* <methods>;
}
-if interface * { @retrofit2.http.* <methods>; }
-keep,allowobfuscation interface <1>
-if interface * { @retrofit2.http.* <methods>; }
-keep,allowobfuscation interface * extends <1>
-keep,allowobfuscation,allowshrinking class kotlin.coroutines.Continuation
-if interface * { @retrofit2.http.* public *** *(...); }
-keep,allowoptimization,allowshrinking,allowobfuscation class <3>
-keep,allowobfuscation,allowshrinking class retrofit2.Response
-dontwarn org.codehaus.mojo.animal_sniffer.IgnoreJRERequirement
-dontwarn javax.annotation.**
-dontwarn kotlin.Unit
-dontwarn retrofit2.KotlinExtensions
-dontwarn retrofit2.KotlinExtensions$*

# JavaMail (IMAP/SMTP connector) loads its protocol providers and MIME handlers by
# class name from META-INF/javamail.providers and mailcap.
-keep class com.sun.mail.** { *; }
-keep class javax.mail.** { *; }
-keep class com.sun.activation.** { *; }
-keep class javax.activation.** { *; }
-dontwarn java.awt.**
-dontwarn javax.security.sasl.**

# BouncyCastle's security provider (registered by pdfbox for encrypted PDFs) maps
# algorithm names to classes it creates by reflection.
-keep class org.bouncycastle.jcajce.provider.** { *; }
-keep class org.bouncycastle.jce.provider.** { *; }
