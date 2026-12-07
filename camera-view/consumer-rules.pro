# What an app that minifies with R8 needs to keep for CameraView, and to excuse. CI's
# minified-sample job builds the sample through R8 with none of the optional dependencies below
# and with every one, and checks R8 kept what these rules name.

# The optional dependencies. CameraView compiles against each, an app adds only those whose
# features it uses, and CameraView looks a dependency up by name before it touches it. R8 fails
# the build on a reference it cannot resolve in code it keeps, so without these an app that
# leaves any of them out does not build.
# ML Kit's selfie segmentation (optional in the core build), and Play services' subject
# segmentation, in the package below it.
-dontwarn com.google.mlkit.vision.segmentation.**
# ML Kit's barcode scanning (optional in the core build).
-dontwarn com.google.mlkit.vision.barcode.**
# What every ML Kit vision model brings with it, which the core build may go without entirely.
-dontwarn com.google.mlkit.vision.common.**
-dontwarn com.google.android.gms.tasks.**
# ML Kit's common library, which every ML Kit model brings. Text recognition asks its
# MlKitContext whether ML Kit was initialised before it builds a client off the main thread
# (#493).
-dontwarn com.google.mlkit.common.sdkinternal.**
# ML Kit's face detection, text recognition (one package per script) and entity extraction.
-dontwarn com.google.mlkit.vision.face.**
-dontwarn com.google.mlkit.vision.text.**
-dontwarn com.google.mlkit.nl.entityextraction.**
# MediaPipe's tasks-vision.
-dontwarn com.google.mediapipe.framework.image.**
-dontwarn com.google.mediapipe.tasks.**
# ARCore, which an app that enters AR adds.
-dontwarn com.google.ar.core.**

# ML Kit builds each model's client from components it finds through registrars named in the
# manifest, made by reflection with their no-argument constructors. The rule Firebase's
# components library ships, at the version ML Kit pins, keeps those classes but not, in R8's
# full mode, their constructors, so every ML Kit client fails to build.
-keep class com.google.mlkit.** implements com.google.firebase.components.ComponentRegistrar {
    <init>();
}

# Classes CameraView looks up by name to see whether the app added a dependency. R8 renames them
# or removes them, and rewrites the name only where the lookup is given it as a constant; these
# names reach the lookup through a helper or an array, where R8 does not follow them.
# ObjectSelector's segmenters.
-keep class com.google.mlkit.vision.segmentation.Segmentation
-keep class com.google.mlkit.vision.segmentation.subject.SubjectSegmentation
-keep class com.google.mediapipe.tasks.vision.interactivesegmenter.InteractiveSegmenter
# TextRecognizer's scripts.
-keep class com.google.mlkit.vision.text.latin.TextRecognizerOptions
-keep class com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
-keep class com.google.mlkit.vision.text.devanagari.DevanagariTextRecognizerOptions
-keep class com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
-keep class com.google.mlkit.vision.text.korean.KoreanTextRecognizerOptions
# PalmDetector's and FaceTracker's MediaPipe tasks.
-keep class com.google.mediapipe.tasks.vision.gesturerecognizer.GestureRecognizer
-keep class com.google.mediapipe.tasks.vision.facelandmarker.FaceLandmarker

# VideoView reaches media3's feed player by name, so that the core build, which leaves it out,
# still runs. R8 follows the class name, a constant, but not the method looked up on it.
-keep class com.xlythe.view.camera.Media3FeedPlayer {
    static com.xlythe.view.camera.FeedPlayer create(android.content.Context, android.net.Uri);
}

# MediaPipe's tasks-vision ships no rules of its own.
# Its native code finds these classes, and these members of them, by name.
-keep class com.google.mediapipe.framework.MediaPipeException {
    <init>(int, byte[]);
}
-keep class com.google.mediapipe.framework.ProtoUtil$SerializedMessage {
    <fields>;
    <init>();
}
-keep class com.google.mediapipe.framework.Packet { *; }
-keep class com.google.mediapipe.framework.PacketCreator { *; }
-keep interface com.google.mediapipe.framework.PacketListCallback { *; }
-keep interface com.google.mediapipe.framework.TextureReleaseCallback { *; }
# Protobuf's lite runtime reads a message's fields by reflection, by name, and neither MediaPipe
# nor protobuf-javalite ships a rule to keep them. MediaPipe's messages, and the one well-known
# type its code uses, Any, are the ones it parses.
-keepclassmembers class com.google.mediapipe.**, com.google.protobuf.Any
        extends com.google.protobuf.GeneratedMessageLite {
    <fields>;
}
# MediaPipe logs with Flogger, which names each logger after the class that made it by finding
# the frame below its own on the stack. Inlined into their callers, these two leave no frame of
# Flogger's to find, and MediaPipe's graph fails to load.
-keepclassmembers,allowobfuscation class com.google.common.flogger.FluentLogger {
    public static com.google.common.flogger.FluentLogger forEnclosingClass();
}
-keepclassmembers,allowobfuscation class com.google.common.flogger.backend.system.StackBasedCallerFinder {
    public java.lang.String findLoggingClass(java.lang.Class);
}

# Entity extraction runs WorkManager 2.7, whose Room 2.2 keeps its databases but not, in R8's
# full mode, the constructor Room makes them with, so an app with entity extraction stops as it
# starts, when WorkManager opens its database.
-keep class androidx.work.impl.WorkDatabase_Impl {
    <init>();
}
