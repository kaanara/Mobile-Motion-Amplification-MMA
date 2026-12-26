# Preserve JNI bridge and native symbol signatures for libmma_evm.so
-keep class com.mma.motionamp.nativebridge.** { *; }
-keepclasseswithmembernames,includedescriptorclasses class * {
    native <methods>;
}
