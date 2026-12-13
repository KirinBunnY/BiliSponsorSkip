-keep class io.github.kirinbunny.bilisponsorskip.XposedInit { *; }
-keep class org.luckypray.dexkit.** { *; }
-keepclasseswithmembernames,includedescriptorclasses class * {
    native <methods>;
}
