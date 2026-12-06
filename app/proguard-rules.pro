# PDFBox's AAR keeps the security handlers that it instantiates through reflection.
# The Bouncy Castle provider also loads its algorithm registrations and implementations by name.
-keep,allowoptimization class org.bouncycastle.jce.provider.** { *; }
-keep,allowoptimization class org.bouncycastle.jcajce.provider.** { *; }
-keep,allowoptimization class org.bouncycastle.pqc.jcajce.provider.** { *; }

# The port checks for this optional JPEG 2000 codec before using it. Pagebud
# does not bundle it, and the scanner and ordinary PDF image paths use other codecs.
-dontwarn com.gemalto.jp2.JP2Decoder
-dontwarn com.gemalto.jp2.JP2Encoder

# Bouncy Castle includes desktop LDAP certificate stores. Pagebud uses local PDFs
# and password-based encryption and does not call those stores.
-dontwarn javax.naming.**

# OpenCV's Android bindings use JNI symbol names and look up these types in C++.
-keepclasseswithmembernames,includedescriptorclasses class org.opencv.** {
    native <methods>;
}
-keep class org.opencv.core.CvException { *; }
-keep class org.opencv.core.MatOfInt { *; }
