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

In a watched local folder, closing a file after writing or moving a file into the folder triggers a check of that file. If you move an entire folder into a watched tree, files already inside it are picked up by the next scheduled scan or **Run once** when **Include subfolders** is on.

Rules with different file filters can share one source folder. If a watched source folder is moved away and recreated, monitoring resumes at the configured path. When enabling or saving rules, MoveTasker checks for routes that could repeatedly transfer the same file between folders. Edit a folder or file filter to resolve the conflict.

Some document providers give folders opaque IDs. MoveTasker can recognize the same selected folder by its ID. When you grant access to a parent and its child separately, their IDs may hide that relationship. Check those rules for a route back to the source.

For downloads and recordings, enable **Wait for stable files** on the rule. MoveTasker compares the file size and modification time on two checks at least 60 seconds apart. A newly seen file may wait for the next background scan, normally scheduled every 30 minutes. The option is off by default and applies to both **Copy** and **Move**.

For a folder selected with Android’s document picker, grant read access to a copy source and read/write access to a move source or destination. Turning off **Move Automation** stops background scans. **Run once** lets you start a rule manually.

Saving changes to a running rule stops the old batch before it removes another source. An already completed transfer stays at its destination. **Wi-Fi only (background)** uses the active Wi-Fi connection, including metered Wi-Fi. **Run once** can use another connection.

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

- **Copy with Overwrite:** MoveTasker checks source content even when size and modification time match an earlier backup. A full scan may read those source files again. If a document provider marks the destination incomplete, the result shows that it is waiting. A later scan checks the published copy before counting it as complete. If you delete the rule or change its folders while an overwrite is waiting, check the transfer log for the location of the retained backup.
- If a **Copy** overwrite stops before MoveTasker can verify the previous version, the rule pauses while its backup remains in place. Check the transfer log for the backup path, enable hidden files, and move the backup to a safe folder before running the rule again.
- **Interrupted moves:** MoveTasker records a source rename before it happens. When the app restarts, it tries to restore the source under its original name or an available name if another file has taken that name. Check the transfer log if the folder or provider is unavailable. Hidden `.movetasker.del.*` files left by earlier versions have no recovery record. Verify their contents and the destination copy before removing them manually.

- **`.nomedia` protection:** MoveTasker always skips `.nomedia` files in source folders (including under **All** file rules) so Google Photos hiding markers stay intact.
- **Moving a file another app is writing:** For a source selected with the Android document picker, MoveTasker skips files the provider marks as incomplete on every run. Before deleting a source, it verifies the copy. An app that keeps the source open can still write more data later. Choose **Copy** if you need to keep those later changes.
- **Wait for stable files:** With this option on, MoveTasker also skips files ending in `.part` or `.crdownload` and leaves files in place when their size or modification time is unavailable. A writer can pause longer than 60 seconds and resume later. If you control the writing app, have it close each file and then move it into a watched folder for completed files. Alternatively, write under a temporary extension, close the file, and rename it to a final extension matched by the rule.
- If a local destination changes during MOVE verification, the operation records a failure and keeps the source. When replacing an existing file, check the error in the transfer log for the previous version’s backup location. Enable hidden files in your file manager to see `.movetasker.bak.*` files.
