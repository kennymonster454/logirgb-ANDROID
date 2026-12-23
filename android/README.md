# LogiRGB Android port

This directory is the beginning of the Android-native port of LogiRGB.

## Current milestone

- Native Android app shell (Kotlin).
- USB Host API enumeration.
- Looks for the wired Logitech G515 TKL (USB VID:PID `046D:C358`).
- Requests Android USB permission and attempts to claim the HID interface.
- Displays USB interface and endpoint details for debugging.

## Not implemented yet

- HID++ 2.0 request/response transport.
- Device feature discovery.
- RGB effect, color, brightness, and onboard-profile controls.
- APK release.

The original Go implementation talks directly to Linux `/dev/hidraw` using Unix file descriptors and polling. Android does not provide that interface to ordinary apps, so the Android app needs its own USB Host transport. The protocol and lighting logic can then be ported/reused above that transport.

## Build

From the repository root, run:

```sh
gradle -p android assembleDebug
```

The debug APK is produced at:

`android/app/build/outputs/apk/debug/app-debug.apk`

This is an early development scaffold, not a functional RGB controller yet.
