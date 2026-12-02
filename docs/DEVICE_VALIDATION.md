# Luca device and competitor validation

Use the same Android phone, network, storage volume, and test URLs for Luca, 1DM, and ADM. Record app and Android versions, network, and whether battery optimization is enabled. Use your own files and an HTTP server supporting byte ranges and a strong ETag. Generate known SHA-256 hashes before the run.

| Run | Steps | Record |
| --- | --- | --- |
| Large HTTP file | Download 2 GiB over Wi-Fi. Repeat three times per app. | Median time, sustained throughput, checksum, peak and final storage usage. |
| Interrupted transfer | Disconnect 30 seconds at 40%. Reconnect on Wi-Fi, then repeat with a Wi-Fi/mobile switch. | Bytes re-downloaded, seconds to resume, final checksum. |
| Lifecycle | Swipe the app away mid-transfer, then repeat with a device reboot. | Whether resuming is automatic or needs reopening, final checksum. |
| Charging and network | Queue three links with charging-only and unmetered-only settings. Plug in, disconnect power, then unplug Wi-Fi. | State transitions, partial size, whether manual reopening is needed. |
| Shared files | Save and open an MP4, MP3, and binary file from Luca and Files. Share one, then delete one with Luca's delete-file option. | Open/share/delete success; one final non-torrent copy. Test a seeded torrent separately. |

Repeat on Samsung, Pixel, and an entry-level Android device, with Android 10 or later represented. Measure battery drain over the same fixed test duration with identical display brightness. Do not publish comparison claims until measurements have been recorded. For the short demo, record the interrupted transfer with the progress bar visible, reconnect, and open the finished file from Download/Luca.
