# Fastboot Flasher

Android app that flashes a device in fastboot mode over USB OTG, with an in-app file picker.

- Flash / boot / erase partitions, reboot (system, bootloader, recovery, fastbootd), custom fastboot commands
- Handles raw and Android-sparse images, splitting big ones to fit the device's max-download-size
- A/B slot handling like the desktop tool (auto / a / b / none)

Use: boot the target device into fastboot mode, connect it to this phone/tablet with an OTG cable,
open the app, tap Connect, allow USB access, pick a partition and an image, tap Flash.

Build: pushing to `main` runs GitHub Actions, which builds `FastbootFlasher.apk` and attaches it to the
`latest` release.