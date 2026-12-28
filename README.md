Lite Browser TV 18-tv
Use Android SDK 37 and Android Studio JBR 21 with the included Gradle wrapper.
Set ANDROID_HOME to your SDK. Run from this folder in PowerShell.

QA APKs using the development certificate
.\gradlew.bat -PqaSigning=true :app:assembleRelease

Unsigned inspection bundle and Android lint
.\gradlew.bat :app:bundleRelease :app:lintRelease

Production build
Set LITE_PRIVACY_URL to the approved public HTTPS policy and configure LITE_UPLOAD_STORE (absolute keystore path), LITE_STORE_PASSWORD, LITE_KEY_ALIAS and LITE_KEY_PASSWORD using a private environment or secret manager. Never commit them. Confirm the package and version first. Omit qaSigning.
.\gradlew.bat clean :app:bundleRelease :app:lintRelease
Verify the upload signature and test the resulting app/build/outputs/bundle/release/app-release.aab in Play internal testing. Archive its own mapping file. Review PUBLICATION.md before distribution.

Regression checks
node tests/tv-navigation.test.cjs
.\gradlew.bat :app:testHttpRules
Additional Java harnesses in tests need compiled classes and dependencies. DriveListTest takes a Drive text list and a saved folder page as input.

