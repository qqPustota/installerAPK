# APK Installer

Android application for finding and opening Android installation packages.

## Planned package support
- APK
- XAPK
- APKM
- APKS
- APKX (treated as a candidate ZIP-based bundle; actual structure must be detected)

## Current prototype
- Material 3 / Jetpack Compose interface
- User-selected folder access via Android Storage Access Framework
- Recursive scan for supported extensions
- Search and file-size display
- Standard APK handoff to Android's package installer

## Important Android behavior
Android does not grant unrestricted storage access by default. This app asks the user to select a folder (and retain access to it) using the system document picker. Installation always requires Android's confirmation UI unless a separately authorized privileged installation service is added.

Split bundle extraction, PackageInstaller sessions, OBB handling, archive validation, and install-result reporting are still to be implemented.
