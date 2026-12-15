-keepattributes Exceptions,InnerClasses,Signature,Deprecated,SourceFile,LineNumberTable,*Annotation*,EnclosingMethod,JavascriptInterface
-keep class kotlin.Metadata { *; }
-keep class com.startapp.** { *; }
-keepclassmembers class com.startapp.** { *; }
-dontwarn com.startapp.**
-keep class com.unity3d.** { *; }
-keepclassmembers class com.unity3d.** { *; }
-dontwarn com.unity3d.**
-keep class com.google.android.gms.ads.identifier.** { *; }
-dontwarn com.google.android.gms.ads.identifier.**
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}
-keepclassmembers class site.smartcaptcha.app.MainActivity$NativeAdsBridge {
    @android.webkit.JavascriptInterface <methods>;
}
