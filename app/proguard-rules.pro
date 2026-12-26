# R8 / ProGuard rules for :app

# NativeBridge is looked up dynamically by name in JNI_OnLoad via FindClass
# ("com/bitlockerdroid/util/NativeBridge") and bound via RegisterNatives.
-keep class com.bitlockerdroid.util.NativeBridge {
    native <methods>;
}

-keep class com.bitlockerdroid.usb.PipelinedUsbCommunication {
    native <methods>;
}

-keep class me.jahnen.libaums.** { *; }

# Preserve source file names and line numbers for readable crash stack traces
# when deobfuscated with mapping.txt.
-keepattributes SourceFile,LineNumberTable

# Entry point loaded by name from the installed APK by Android app_process.
-keep class com.bitlockerdroid.cli.Bld {
    public static void main(java.lang.String[]);
}

# Shizuku constructs this Binder implementation in a separate shell process.
-keep class com.bitlockerdroid.service.ShizukuVolumeService { public <init>(); }
