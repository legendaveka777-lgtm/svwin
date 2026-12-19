# JNI entry points. The Rust core resolves these by their Java names
# (Java_su_svwin_core_NativeCore_*), so the class and its native methods must
# survive R8 with their names.
-keep class su.svwin.core.NativeCore { *; }

# Called from Rust by fully-qualified name
# (org.rustls.platformverifier.CertificateVerifier.verifyCertificateChain);
# the fields `code` and `message` of VerificationResult are read through JNI
# too. The AAR ships no consumer rules of its own.
-keep class org.rustls.platformverifier.** { *; }

# Glance instantiates ActionCallback implementations by class name:
# Class.forName(name).getDeclaredConstructor().newInstance()
# (RunCallbackAction$Companion.run in glance-appwidget). Its consumer rule
# keeps only the class name, so R8 removed the no-arg constructor of
# ToggleVpnAction and tapping the widget's toggle would throw
# NoSuchMethodException ().
-keep class * extends androidx.glance.appwidget.action.ActionCallback {
    <init>();
}

# Room instantiates the generated database implementation reflectively:
# Class.forName("androidx.work.impl.WorkDatabase_Impl").newInstance().
# The AAR's consumer rule keeps the class name but not its members, so R8
# full mode removed the no-arg constructor and WorkManager crashed while
# InitializationProvider was being created, before the first screen ().
-keep class * extends androidx.room.RoomDatabase {
    <init>();
}
