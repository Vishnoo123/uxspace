# Keep rules for the release build.
#
# Three things in this app are called by a name the shrinker cannot see, so
# without these it produces a build that compiles, installs, starts, and then
# fails at the first thing it tries to do.

# --- The Rust driver, across JNI --------------------------------------------
#
# Native methods are bound by name at runtime: the .so exports
# Java_com_uxspace_glasses_NativeGlasses_poseQuaternion and finds its Kotlin
# side by that string. Rename the class or the method and the lookup fails with
# UnsatisfiedLinkError — at the moment the glasses are first used, not at build
# time.
-keepclasseswithmembernames,includedescriptorclasses class * {
    native <methods>;
}
-keep class com.uxspace.glasses.NativeGlasses { *; }

# The driver also writes into buffers it is handed and reads fields back out.
-keep class com.uxspace.glasses.** { *; }

# --- The privileged helper, across AIDL -------------------------------------
#
# The helper runs in its own process under the shell uid and talks Binder. Both
# sides have to agree on the interface's descriptor string, which is the
# fully-qualified name, and on the transaction numbering that the generated
# Stub encodes.
-keep interface com.uxspace.privileged.IPrivilegedService { *; }
-keep class com.uxspace.privileged.IPrivilegedService$Stub { *; }
-keep class com.uxspace.privileged.IPrivilegedService$Stub$Proxy { *; }
-keep class com.uxspace.privileged.PrivilegedServer { *; }
-keep class * implements android.os.IInterface { *; }
-keep class * implements android.os.Parcelable {
    public static final android.os.Parcelable$Creator *;
}

# --- Media3 / ExoPlayer ------------------------------------------------------
#
# Renderers, extractors and decoders are chosen by reflection from a list of
# class names, so an unused-looking one is exactly the one that gets removed.
-keep class androidx.media3.** { *; }
-dontwarn androidx.media3.**

# --- Diagnostics -------------------------------------------------------------
#
# Line numbers in a stack trace are the difference between a bug report that can
# be acted on and one that says "it crashed". The source file name is renamed to
# hide the original, which is the usual compromise.
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# --- TLS providers that are not on this platform -----------------------------
#
# OkHttp compiles against Conscrypt's older entry points so it can use them
# where they exist. On a modern Android they are not there, and R8 refuses to
# shrink while it cannot resolve a reference — even one on a branch that never
# runs here. Silencing the two names is the documented answer; keeping the
# classes would be keeping classes that do not exist.
-dontwarn com.android.org.conscrypt.SSLParametersImpl
-dontwarn org.apache.harmony.xnet.provider.jsse.SSLParametersImpl
