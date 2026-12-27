-keep class com.ultron.assistant.bridge.UltronJsBridge { *; }
-keepattributes JavascriptInterface
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}
