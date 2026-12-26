// Version shown on the watch so phone/watch builds can be matched
// during real-device checks (issue #67). Update COMMIT to the short
// git commit before building a .prg for a device check; the Android
// app embeds its commit automatically via BuildConfig.
module BuildInfo {
    const VERSION = "0.1.0";
    const COMMIT = "dev";
}
