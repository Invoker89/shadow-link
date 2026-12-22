# Keep JNI methods
-keepclasseswithmembernames class * {
    native <methods>;
}

-keep class io.github.romanvht.byedpi.core.ByeDpiProxy { *; }

-keep,allowoptimization class io.github.romanvht.byedpi.core.TProxyService { *; }

# R8 must not repackage/optimize the local DoH server classes: release builds
# otherwise fail on Android verifier with VerifyError on LocalDohServer.<init>.
-keep class io.github.romanvht.byedpi.core.LocalDohServer { *; }
-keep class io.github.romanvht.byedpi.core.LocalDohServer$* { *; }
-keep class io.github.romanvht.byedpi.core.DohProvider { *; }
-keep class io.github.romanvht.byedpi.core.DnsQuestionKey { *; }
-keep class io.github.romanvht.byedpi.core.DnsPacketUtils { *; }
-keep class io.github.romanvht.byedpi.utility.DohResolver { *; }

# JNA — required for libtgwsproxy.so (Rust MTProto proxy)
-dontwarn com.sun.jna.**
-keep class com.sun.jna.** { *; }
-keep interface com.sun.jna.** { *; }
-keepclassmembers class * implements com.sun.jna.Library {
    <methods>;
}
-keep interface io.github.romanvht.byedpi.ewenloy.tgws.ProxyLibrary { *; }
-keep class io.github.romanvht.byedpi.ewenloy.tgws.NativeProxy { *; }
-keep,allowoptimization class io.github.romanvht.byedpi.activities.** { *; }
-keep,allowoptimization class io.github.romanvht.byedpi.services.** { *; }
-keep,allowoptimization class io.github.romanvht.byedpi.receiver.** { *; }

-keep class io.github.romanvht.byedpi.fragments.** {
    <init>();
}

-keep,allowoptimization class io.github.romanvht.byedpi.data.** {
    <fields>;
}

-keepattributes Signature
-keepattributes *Annotation*

-repackageclasses 'ru.romanvht'
-renamesourcefileattribute ''
-keepattributes SourceFile,InnerClasses,EnclosingMethod,Signature,RuntimeVisibleAnnotations,*Annotation*,*Parcelable*
-allowaccessmodification
-overloadaggressively
-optimizationpasses 5
-verbose
-dontusemixedcaseclassnames
-adaptclassstrings
-adaptresourcefilecontents **.xml,**.json
-adaptresourcefilenames **.xml,**.json