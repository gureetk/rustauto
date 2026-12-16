# Keep JNI entry points and callback methods invoked from Rust (librustauto.so).
-keep class dev.rustauto.app.RustAuto { *; }
-keep interface dev.rustauto.app.RustAutoCallback { *; }
-keep class * implements dev.rustauto.app.RustAutoCallback {
    public <methods>;
}
