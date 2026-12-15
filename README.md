## KeyNote Android — early Android Studio project
This is the first Android application shell built around the Kotlin KeyNote NF 2.1.3.1 file engine. It is a development preview, not a feature-complete KeyNote replacement.

## Included in this build

    • Android document picker to open an existing .knt file.
    • Password prompt and decryption using the ported KeyNote 2.1.3.1 crypto implementation.
    • Structural parsing and validation of the decrypted notebook.
    • Folder tabs and note lists, including tree indentation.
    • Search across note titles in the selected folder.
    • Rename an existing note title.
    • Preview note contents, including common RTF formatting such as bold, italic, underline, font size, text color, and paragraph breaks.
    • Save As to a new .knt file, retaining the original encryption scheme.
    • The parser/writer preserve unedited RTF bodies and embedded picture data byte-for-byte.
    
## Not included yet

    • Editing note bodies or saving modified RTF content.
    • Full RTF feature coverage; unusual fields, embedded objects, and pictures are not rendered in the preview (their original data is retained).
    • Adding/deleting notes or folders from the Android UI (the Kotlin core writer has prototype operations, but they are not wired into this screen yet).
    • Moving notes from the Android UI.
    • Image insertion/editing.
    • Broad compatibility testing against other KeyNote versions and file variants.
The app currently supports browsing, safe title editing, and a read-only preview of common RTF content. It does not yet include a visual RTF editor.

## Open and build
    1. Install Android Studio with Android SDK Platform 35 and a Java 17 JDK.
    2. Extract this project folder.
    3. In Android Studio choose File → Open, then select the KeyNoteAndroid folder (the one containing settings.gradle.kts).
    4. Allow Gradle sync to complete. The first sync needs internet access to fetch the Android Gradle Plugin and AndroidX dependencies.
    5. Connect an Android device with USB debugging enabled, or create an emulator, then press Run.
Build an APK from Android Studio using Build → Build Bundle(s) / APK(s) → Build APK(s). The debug APK is normally placed at app/build/outputs/apk/debug/app-debug.apk.

## Technical details

    • Namespace/application ID: org.keynote.android.app
    • Minimum Android version: Android 8.0 (API 26)
    • Compile/target SDK: 35
    • UI: Kotlin + Jetpack Compose Material 3
    • File engine: Kotlin/JVM sources under app/src/main/java/org/keynote/android/core/
    
## Important safety note

Always work on copies of important notebooks. This early app only supports Save As, so it does not overwrite the source file. Test saved files in Windows KeyNote NF 2.1.3.1 before relying on them as your only copy.

## Original Program Credit

- Original project: KeyNote-NF
- Author: Daniel Prado (dpradov)
- Original repository: https://github.com/dpradov/keynote-nf
- Licence: Mozilla Public License 2.0
