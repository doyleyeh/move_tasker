# MoveTasker

MoveTasker is an Android tool that watches selected folders and automatically moves new files based on custom rules. Ideal for Samsung users who want Google Photos backup without uploading unwanted images like Facebook, Screenshots, or Screen recordings.

## Why MoveTasker?

- Keep Google Photos clean by relocating screenshots, Facebook downloads, or screen recordings before they sync.
- Build a personal automation workflow using simple, rule-based folder actions.
- Maintain privacy by ensuring sensitive folders are excluded from cloud uploads.

## Samsung + Google Photos Workflow

1. **Prepare the folder:** before adding a rule, open your file manager and create a file named `.nomedia` inside the source folder (e.g., `Internal Storage/DCIM/Facebook`). This hides the folder from Google Photos.
2. **Automate with MoveTasker:** create a rule targeting the same folder so MoveTasker moves every new file to a safe destination automatically.

## Folder rules

Choose **Copy** to keep the source or **Move** to remove it after a successful transfer. Enable **Include subfolders** to preserve the directory structure. When a destination name already exists, choose **Rename (keep both)**, **Skip**, or **Overwrite**.

For a folder selected with Android’s document picker, grant read access to a copy source and read/write access to a move source or destination. Turning off **Move Automation** stops background scans. **Run once** lets you start a rule manually.

## Building and testing

Install Android SDK Platform 34, NDK 27.0.12077973 and CMake 3.22.1 through Android Studio’s SDK Manager. The native library provides atomic file renames. Linux and macOS also need a host C compiler with JNI headers for the JVM tests.

Run `./gradlew :app:testDebugUnitTest :app:assembleDebug` (use `gradlew.bat` on Windows). Use a dedicated Android emulator for `:app:connectedDebugAndroidTest`, including the system document picker tests.

## Project Structure

```
app/
  src/
    main/
      java/com/example/movetasker/   # Core source, features, view models, services
      res/                           # Android resources (layouts, icons, strings)
  build.gradle.kts                   # Module build configuration
build.gradle.kts                     # Root Gradle setup
settings.gradle.kts                  # Multi-module coordination
gradle/                              # Wrapper scripts and properties
```

## Use-Case Examples

- **Social media cleanup:** move everything added to `DCIM/Facebook` into an archive folder so only camera photos reach Google Photos.
- **Screenshot sorting:** send screenshots from `Pictures/Screenshots` to a work or projects folder the moment they are captured.
- **Screen recordings:** relocate large screen recordings from `Movies/Screen recordings` to external storage automatically to save internal space if applicable.

## Data-Safety Notes

- **`.nomedia` protection:** MoveTasker always skips `.nomedia` files in source folders (including under **All** file rules) so Google Photos hiding markers stay intact.
- **SAF source `MOVE` vs `COPY`:** On Android, Storage Access Framework (`DocumentsContract`) does not expose whether another app currently holds an open writable file descriptor to a document owned by an external provider UID. MoveTasker isolates and SHA-256 verifies source files before deletion, but if another app actively keeps files open for writing inside a SAF source folder, prefer **Copy** mode.
- If a local destination changes during MOVE verification, the operation records a failure and keeps the source. When replacing an existing file, check the error in the transfer log for the previous version’s backup location. Enable hidden files in your file manager to see `.movetasker.bak.*` files.
