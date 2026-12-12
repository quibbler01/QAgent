# Add project specific ProGuard rules here.

# Mermaid WebView JS 桥：JS 经反射调用 @JavascriptInterface 方法，minify 必须保留
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}
