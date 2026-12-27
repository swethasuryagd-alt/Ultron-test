# Keep WebView JS bridge methods
-keepclassmembers class com.ultron.assistant.UltronBridge {
    @android.webkit.JavascriptInterface <methods>;
}
-keepattributes JavascriptInterface
