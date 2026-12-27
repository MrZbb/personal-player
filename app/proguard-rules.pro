# JNI looks up LibVLC classes, callbacks and fields by name.
-keep class org.videolan.** { *; }
# SMBJ uses reflective dispatch for file information and session events.
-keep class com.hierynomus.** { *; }
-keep class net.engio.mbassy.** { *; }
-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod
# SMBJ does not instantiate SPNEGO on Android.
-dontwarn org.ietf.jgss.**
-dontwarn javax.security.auth.kerberos.**
# The event bus only uses Java listeners here, never Java EE EL filters.
-dontwarn javax.el.**
# libmpv calls the instance and observer methods through JNI.
-keep class dev.jdtech.mpv.** { *; }
