# Keep JNI entry points and callback methods invoked from Rust (librustauto.so).
-keep class ca.gureet.rustauto.RustAuto { *; }
-keep interface ca.gureet.rustauto.RustAutoCallback { *; }
-keep class * implements ca.gureet.rustauto.RustAutoCallback {
    public <methods>;
}
