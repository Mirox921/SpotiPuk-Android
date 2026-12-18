# Bundled audio conversion runtime

`scripts/build_ffmpeg_audio.py` builds FFmpeg 7.1.6 and LAME 3.100 for the
application's local audio-to-MP3 conversion. The pinned yt-dlp Python bundle
continues to handle source lookup and downloading; Media3 owns playback.

The recipe keeps AAC, Opus, Vorbis, MP3, FLAC and PCM decoding; MOV/M4A,
Matroska/WebM, Ogg, MP3, AAC, FLAC and WAV input; the MP3 encoder and audio
format/resampling filters. Binaries link their codec libraries statically and
use Android system libraries at runtime. All four existing ABIs are retained.

## Rebuild

Requirements: Linux x86-64, Python 3.12+, `make`, `pkg-config`, a C toolchain for
configure probes, and Android NDK r27c (`27.2.12479018`).

```bash
python3 scripts/build_ffmpeg_audio.py --ndk /path/to/android-ndk-r27c
```

Four ABI builds run concurrently with three make jobs each; adjust `--jobs`
for the build machine. Sources and intermediate files stay under
`~/.cache/spotipuk-native`. Build errors identify the per-ABI log there.
The script verifies source SHA-256 values before extraction. FFmpeg's pinned
source archive was also verified against its official release signing key
`FCF986EA15E6E293A5644F10B4322F04D67658D8` when establishing the pin.

Outputs are `app/libs/ffmpeg-audio-7.1.6.aar` and its JSON provenance manifest.
The AAR retains the unmodified, checksum-pinned youtubedl-android 0.18.1
initialization wrapper. Its native payload contains the new `ffmpeg` and
`ffprobe` executables and a small compatibility ZIP. On initialization the
wrapper invalidates the previous extracted FFmpeg libraries using the ZIP's
changed length. Downloads, account state and other app files are separate.

## Verification before shipping

- Run unit tests, debug assembly and release assembly after replacing the AAR.
- Check each executable's ELF architecture, Android system dependencies and
  16 KiB load-segment alignment.
- Exercise WebM/Opus and M4A/AAC conversion at 128/192/256 kbit/s on ARM64 and
  x86-64, probing and decoding the resulting MP3 files.
- Verify an actual in-app download after an in-place, backed-up update. Confirm
  that the old extracted FFmpeg dependency tree is removed, originals remain
  intact, and completed audio has valid duration, tags and artwork.
- Compare the same release variant before/after; debug APKs also include
  emulator ABIs and unminified code, so their sizes are not interchangeable.

The matching build recipe, exact source URLs/hashes and upstream license files
must accompany the native runtime's source distribution. License notices ship
under `app/src/main/assets/third_party/`.

## Verified checkpoint — 2026-12-13

| Artifact | Before | Audio runtime |
| --- | ---: | ---: |
| FFmpeg AAR, four ABIs | 139,371,444 bytes | 8,351,892 bytes |
| Release APK, ARM64 + ARMv7 | 111,099,847 bytes | 48,990,401 bytes |
| Extracted FFmpeg dependencies on OPPO | 76,565 KiB | 11 KiB |

164 unit tests, debug/release assembly and diff checks passed. All eight native
executables have only Android system dependencies and 16 KiB load alignment.
The packaged executable hashes match the provenance manifest. On OPPO ARM64
and emulator x86-64, all 12 WebM/Opus + M4A/AAC conversions at 128/192/256 kbit/s
passed bitrate/duration checks and full MP3 decoding. No 32-bit device was
available; ARMv7/x86 were built and ELF-checked, not executed.

A backed-up, release-signed debug QA update (local vc19) preserved OPPO UID
10567 and all 1303 prelaunch file hashes. An actual SpotiPukDL download then
completed with the new runtime: 213.186667 s, 192 kbit/s, SHA-256, metadata,
640 px embedded cover and complete MP3 decoding verified. The SDK removed the
old extracted FFmpeg tree. Removed only the test song afterwards; all original
44 cache files match (14 tracks), queue empty. No public release was published.

Incremental debug packaging retained unused ZIP space during this change;
its raw output size is not a useful size comparison. The on-device QA copy
was losslessly repacked, zip-aligned and signed with the same release key
(154,853,484 bytes); all eight executable hashes were checked again. The
release APK above has no comparable unused ZIP space.
