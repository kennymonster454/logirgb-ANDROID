# LogiRGB Android

Native Android app for the **wired Logitech G515 TKL** (USB ID `046D:C358`).

## Implemented

- Android USB Host device discovery and permission request.
- HID interrupt IN/OUT interface selection and claiming.
- HID++ 2.0 long-report request/response transport.
- Discovery of the keyboard's `0x8071 RGBEffects` feature.
- Discovery of RGB zones and the static effect index.
- Quick color buttons (red, green, blue, purple, orange, white, off).
- Custom hexadecimal RGB color input.
- Applies the selected static color to every detected lighting zone.

## Important limitations

This is an early hardware port. It currently targets the wired G515 TKL only; it does not yet port every feature of the Linux application (breathing/wave/ripple effects, brightness, timers, profile editing, or other Logitech devices). Actual operation depends on Android exposing the keyboard's HID++ interrupt endpoints to the app. USB permission and endpoint access can vary by tablet, adapter, and firmware.

The app uses Android's public USB Host API instead of Linux `/dev/hidraw`. No root, Shizuku, or PC is required.

## Build

From the repository root:

```sh
gradle -p android assembleDebug
```

APK output:

`android/app/build/outputs/apk/debug/app-debug.apk`

GitHub Actions also builds a debug APK on pushes that change `android/**` or the Android workflow. The workflow artifact is a test build, not a signed Play Store release.
