# ONNX Runtime binds its Java classes from native code (JNI): R8 must keep
# their names and members or inference fails only in release builds.
-keep class ai.onnxruntime.** { *; }
-keepclasseswithmembernames class * { native <methods>; }
