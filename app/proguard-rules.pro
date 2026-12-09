-keep class com.termux.** { *; }
-dontwarn **

# Genie Link: iroh-ffi is a UniFFI/JNA binding; JNA resolves classes and methods by reflection.
-keep class computer.iroh.** { *; }
-keep class com.sun.jna.** { *; }
-keep class * implements com.sun.jna.** { *; }
-keepclassmembers class * extends com.sun.jna.** { public *; }
