# UniFFI's Kotlin bindings reach the Rust library through JNA, which finds the bindings' native
# functions and structures by reflection: keep both.
-keep class com.sun.jna.** { *; }
-keep class * implements com.sun.jna.** { *; }
-keep class ai.storyteller.lightcraft.core.** { *; }
-dontwarn java.awt.**

# The shared storage library (Save to Shutterkeep) uses BouncyCastle's Argon2 only; other parts of
# the provider name classes Android doesn't have.
-dontwarn org.bouncycastle.**
-dontwarn javax.naming.**
