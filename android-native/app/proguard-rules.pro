# JNI resolves the bridge, SQLCipher and WebRTC types by their exact names.
-keep class org.echolinux.android.Native { *; }
-keep class net.zetetic.database.** { *; }
-keep class org.webrtc.** { *; }
# The WebRTC library calls this method as soon as it loads, and without it the process aborts.
-keep class org.jni_zero.JniZero { java.lang.Object[] init(); }
