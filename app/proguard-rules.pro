# Keep WebView JS bridge methods
-keepclassmembers class com.ultron.assistant.Bridge {
    @android.webkit.JavascriptInterface <methods>;
}
