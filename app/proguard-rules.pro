-keepattributes Exceptions,InnerClasses,Signature,Deprecated,SourceFile,LineNumberTable,*Annotation*,EnclosingMethod
-keep class com.startapp.** { *; }
-dontwarn com.startapp.**
-keep class com.unity3d.** { *; }
-dontwarn com.unity3d.**
-keepclassmembers class site.smartcaptcha.app.MainActivity$NativeAdsBridge {
    @android.webkit.JavascriptInterface <methods>;
}
