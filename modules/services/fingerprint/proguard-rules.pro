# UniFFI generated bindings use JNA to dynamically map Kotlin interface methods
# to native function symbols via reflection. R8 cannot trace this usage and will
# remove these classes/methods as "unused" without explicit keep rules.

# Keep all UniFFI generated classes and interfaces
-keep class uniffi.fingerprint_uniffi.** { *; }
-keep interface uniffi.fingerprint_uniffi.** { *; }

# JNA core classes required for native library loading and FFI
-keep class com.sun.jna.** { *; }
-keep interface com.sun.jna.** { *; }

# JNA ships its desktop AWT paths (Native$AWT and friends) in every variant,
# including the Android one. UniFFI's reflective mapping needs the blanket keep
# above, and the kept AWT classes are dead code on Android - java.awt does not
# exist there and nothing on the classpath loads them. The scoped dontwarn is
# for those references only; a missing class elsewhere still fails the build.
-dontwarn java.awt.Component
-dontwarn java.awt.GraphicsEnvironment
-dontwarn java.awt.HeadlessException
-dontwarn java.awt.Window
