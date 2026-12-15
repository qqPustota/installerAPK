# APK Installer

Android application for discovering and installing Android application packages.

## Implemented package handling
- **APK** — staged directly into an Android PackageInstaller session.
- **XAPK / APKM / APKS** — ZIP container is inspected, embedded APK files are extracted, package IDs are checked, and base + split APKs are submitted in one install session.
- **APKX** — treated as a ZIP-based bundle when it contains APK entries. APKX is not a single universally standardized Android package format, so unsupported internal layouts are reported rather than guessed.

## Current app features
- Material 3 / Jetpack Compose interface
- User-selected folder access via Android Storage Access Framework
- Recursive scan for supported extensions
- Search and file-size display
- Android unknown-app install permission check and Settings handoff
- PackageInstaller session creation, split staging, commit, and result callback
- Validation for missing base APK, mixed package IDs, invalid APKs, excessive APK counts, and oversized extracted archives

## Android installation behavior
The app does not silently install software. Android displays its own confirmation/verification UI, and the user must approve the installation. The app must be allowed to request installs in Android settings.

## Current limitations
- XAPK OBB expansion data is not yet copied into Android/obb.
- Encrypted archives and proprietary/non-ZIP bundle layouts are not supported.
- APKX support depends on its actual contents.
- Folder discovery is limited to folders the user explicitly grants through the system document picker; Android does not grant unrestricted storage access by default.

## Build
The GitHub Actions workflow builds the debug APK with JDK 17, Gradle 8.9, and Android SDK platform 35.
