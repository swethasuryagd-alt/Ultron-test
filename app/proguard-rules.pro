# Keep WebView JS bridge methods
-keepclassmembers class com.ultron.assistant.bridge.UltronJsBridge {
    @android.webkit.JavascriptInterface <methods>;
}
-keep class com.ultron.assistant.data.db.** { *; }
-keep class org.tensorflow.lite.** { *; }
