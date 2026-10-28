# R8 rules for the Lumina Android release build.
#
# The Rust engine is reached through UniFFI-generated Kotlin bindings that use JNA *direct
# mapping*: Native.register(...) looks up `external fun` members by name, Structure subclasses
# are read through reflection using @Structure.FieldOrder names, and callbacks are found by
# reflecting on com.sun.jna.Callback interfaces. Renaming or removing any of these members
# breaks the native boundary at runtime (UnsatisfiedLinkError / "Structure.getFieldOrder"),
# while compilation still succeeds, so the whole binding package and JNA stay intact.
-keep class uniffi.lumina_ffi.** { *; }
-keep class com.sun.jna.** { *; }
-keep class * extends com.sun.jna.Structure { *; }
-keep class * implements com.sun.jna.Callback { *; }
-keep class * implements com.sun.jna.Library { *; }
-keepclassmembers class * extends com.sun.jna.** { <fields>; <methods>; }

# ML Kit discovers these classes through manifest metadata and invokes their
# public no-argument constructors. Its older consumer rule preserves the class
# names, but R8 full mode can still remove the constructors and break discovery.
-keep class * implements com.google.firebase.components.ComponentRegistrar {
    public <init>();
}

# JNA's desktop-only AWT helpers are never loaded on Android.
-dontwarn java.awt.**
-dontwarn com.sun.jna.**

# Keep source file names and line numbers so release crash reports remain readable.
-keepattributes SourceFile,LineNumberTable,*Annotation*,Signature,InnerClasses,EnclosingMethod
-renamesourcefileattribute SourceFile
