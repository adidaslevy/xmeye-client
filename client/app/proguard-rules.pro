# Compose/AndroidX ship their own consumer rules; vendor FunSDK classes are kept by name
# because JNI resolves Java_com_lib_FunSDK_* by symbol name (see plan Global Constraints).
-keep class com.lib.** { *; }
