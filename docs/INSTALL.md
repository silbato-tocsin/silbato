# Install a test build on your phone

Every push to GitHub builds a test APK automatically (see `.github/workflows/build-apk.yml`).

1. On GitHub, open the repo's **Actions** tab and click the latest **Build APK** run.
2. If it failed, copy the red error text; the app has not been compiled before, so the first runs may need small fixes.
3. If it passed, download **silbato-debug-apk** under Artifacts. It arrives as a .zip; unzip it to get `app-debug.apk`.
4. On the Pixel, open the APK. GrapheneOS will ask you to allow installs from that app (Files or your browser). Allow it once.
5. Open Silbato, load `samples/sample_watchlist.csv`, and start scanning.

To test matching without driving, print one of the fake plates from the sample list (e.g. TEST001) in large bold letters and point the camera at it.

This is a debug build signed with a throwaway key. A real release needs its own signing key, kept off GitHub.
