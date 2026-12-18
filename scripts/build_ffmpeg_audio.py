#!/usr/bin/env python3
"""Build the bundled audio-only FFmpeg AAR. Requires Linux, NDK r27c and make.

Sources/build trees stay in ~/.cache/spotipuk-native; only the resulting AAR
and provenance manifest enter the repository. No runtime engine download.
"""
import argparse
import concurrent.futures
import hashlib
import io
import json
import os
from pathlib import Path
import re
import subprocess
import tarfile
import urllib.request
import zipfile

ROOT = Path(__file__).resolve().parents[1]
CACHE = Path.home() / ".cache/spotipuk-native"
VERSION = "7.1.6"
SOURCES = {
    "ffmpeg.tar.xz": (f"https://ffmpeg.org/releases/ffmpeg-{VERSION}.tar.xz", "d1406dea139dba8b99409d78222272fe25fe30cc5dad7e11c70874f45e4ed17f"),
    "lame.tar.gz": ("https://downloads.sourceforge.net/project/lame/lame/3.100/lame-3.100.tar.gz", "ddfe36cab873794038ae2c1210557ad34857a4b6bdc515785d1da9e175b1da1e"),
    "ffmpeg-upstream.aar": ("https://repo.maven.apache.org/maven2/io/github/junkfood02/youtubedl-android/ffmpeg/0.18.1/ffmpeg-0.18.1.aar", "0a87ffa6cf912b0fe76c1a99b9107f543ee2f247935fae2c71f0822eb7bc5f49"),
}
TARGETS = {
    "arm64-v8a": ("aarch64-linux-android", "aarch64", "aarch64-linux-android"),
    "armeabi-v7a": ("armv7a-linux-androideabi", "arm", "arm-linux-androideabi"),
    "x86_64": ("x86_64-linux-android", "x86_64", "x86_64-linux-android"),
    "x86": ("i686-linux-android", "x86", "i686-linux-android"),
}


def sha(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def fetch(name):
    url, expected = SOURCES[name]
    path = CACHE / name
    if not path.exists() and name.endswith(".aar"):
        cached = Path.home() / ".gradle/caches/modules-2/files-2.1/io.github.junkfood02.youtubedl-android/ffmpeg/0.18.1"
        for candidate in cached.glob("*/*.aar"):
            if sha(candidate) == expected:
                path.write_bytes(candidate.read_bytes())
                break
    if not path.exists():
        with urllib.request.urlopen(url, timeout=120) as response:
            data = response.read()
        if hashlib.sha256(data).hexdigest() != expected:
            raise RuntimeError(f"Source checksum mismatch: {name}")
        path.write_bytes(data)
    if sha(path) != expected:
        raise RuntimeError(f"Cached source checksum mismatch: {name}")
    return path


def build(abi, ndk, jobs):
    triple, arch, host = TARGETS[abi]
    tools = ndk / "toolchains/llvm/prebuilt/linux-x86_64/bin"
    work = CACHE / f"audio-{VERSION}" / abi
    work.mkdir(parents=True, exist_ok=True)
    prefix = work / "prefix"
    env = os.environ.copy()
    env.update(CC=str(tools / f"{triple}28-clang"), AR=str(tools / "llvm-ar"),
               RANLIB=str(tools / "llvm-ranlib"), STRIP=str(tools / "llvm-strip"),
               CFLAGS="-Os -fPIC -ffunction-sections -fdata-sections",
               PKG_CONFIG_LIBDIR=str(prefix / "lib/pkgconfig"), SOURCE_DATE_EPOCH="1797116400")
    log_path = work / "build.log"
    with log_path.open("w") as log:
        def run(args, cwd):
            try:
                subprocess.run(list(map(str, args)), cwd=cwd, env=env, stdout=log, stderr=subprocess.STDOUT, check=True)
            except subprocess.CalledProcessError:
                log.flush()
                raise RuntimeError(f"{abi}: {log_path}\n" + "\n".join(log_path.read_text().splitlines()[-15:]))
        lame = work / "lame"
        lame.mkdir(exist_ok=True)
        run([CACHE / "lame-3.100/configure", f"--host={host}", f"--prefix={prefix}",
             "--disable-shared", "--enable-static", "--with-pic", "--disable-frontend",
             "--disable-decoder", "--disable-nasm", "--disable-dependency-tracking"], lame)
        run(["make", f"-j{jobs}"], lame)
        run(["make", "install"], lame)
        ff = work / "ffmpeg"
        ff.mkdir(exist_ok=True)
        run([CACHE / f"ffmpeg-{VERSION}/configure", "--target-os=android", f"--arch={arch}",
             "--enable-cross-compile", f"--cc={env['CC']}", f"--ar={env['AR']}",
             f"--ranlib={env['RANLIB']}", f"--strip={env['STRIP']}",
             "--pkg-config=pkg-config", "--pkg-config-flags=--static",
             "--disable-autodetect", "--disable-everything", "--disable-network",
             "--disable-doc", "--disable-debug", "--disable-shared", "--enable-static",
             "--disable-avdevice", "--disable-swscale", "--disable-ffplay", "--disable-x86asm",
             "--enable-small", "--enable-pic", "--enable-ffmpeg", "--enable-ffprobe",
             "--enable-libmp3lame", "--enable-encoder=libmp3lame",
             "--enable-decoder=aac,aac_fixed,opus,vorbis,mp3,mp3float,flac,pcm_s16le,pcm_s24le,pcm_s32le,pcm_f32le,pcm_f64le,pcm_u8",
             "--enable-demuxer=mov,matroska,ogg,mp3,aac,flac,wav",
             "--enable-muxer=mp3,mp4,ipod,adts,ogg,wav",
             "--enable-parser=aac,aac_latm,flac,mpegaudio,opus,vorbis",
             "--enable-bsf=aac_adtstoasc,mp3_header_decompress,opus_metadata",
             "--enable-protocol=file,pipe", "--enable-filter=aresample,aformat,anull",
             f"--extra-cflags=-Os -ffunction-sections -fdata-sections -I{prefix}/include",
             f"--extra-ldflags=-L{prefix}/lib -Wl,--gc-sections -Wl,-z,max-page-size=16384"], ff)
        run(["make", f"-j{jobs}", "ffmpeg", "ffprobe"], ff)
        for name in ("ffmpeg", "ffprobe"):
            run([tools / "llvm-strip", "--strip-all", ff / name], ff)
            binary = ff / name
            dynamic = subprocess.check_output([tools / "llvm-readelf", "-d", binary], text=True)
            needed = set(re.findall(r"Shared library: \[(.*?)\]", dynamic))
            if not needed <= {"libc.so", "libm.so", "libdl.so", "liblog.so"}:
                raise RuntimeError(f"{abi}/{name}: unexpected runtime dependencies {needed}")
            headers = subprocess.check_output([tools / "llvm-readelf", "-lW", binary], text=True)
            loads = [line for line in headers.splitlines() if line.strip().startswith("LOAD ")]
            if not loads or any(int(line.split()[-1], 16) < 16384 for line in loads):
                raise RuntimeError(f"{abi}/{name}: load segments are not 16 KiB aligned")
    print(f"{abi}: ffmpeg + ffprobe {(ff/'ffmpeg').stat().st_size + (ff/'ffprobe').stat().st_size:,} bytes", flush=True)
    return abi, ff


def write(z, name, data):
    info = zipfile.ZipInfo(name, (1980, 1, 1, 0, 0, 0))
    info.compress_type = zipfile.ZIP_DEFLATED
    info.external_attr = (0o100755 if name.endswith(".so") else 0o100644) << 16
    z.writestr(info, data, compresslevel=9)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--ndk", type=Path, required=True)
    parser.add_argument("--jobs", type=int, default=3, help="make jobs per ABI (four ABIs run concurrently)")
    args = parser.parse_args()
    if "27.2.12479018" not in (args.ndk / "source.properties").read_text():
        raise RuntimeError("Use pinned Android NDK r27c (27.2.12479018)")
    CACHE.mkdir(parents=True, exist_ok=True)
    for name in ("ffmpeg.tar.xz", "lame.tar.gz"):
        archive = fetch(name)
        with tarfile.open(archive) as source:
            source.extractall(CACHE, filter="data")
    upstream = fetch("ffmpeg-upstream.aar")
    with concurrent.futures.ThreadPoolExecutor(max_workers=4) as pool:
        outputs = dict(pool.map(lambda abi: build(abi, args.ndk.resolve(), args.jobs), TARGETS))
    # Statically linked binaries need only Android's system libraries. The SDK
    # still expects a ZIP payload and uses its size to invalidate the old bundle.
    empty = io.BytesIO()
    with zipfile.ZipFile(empty, "w") as z:
        write(z, "usr/lib/.keep", b"")
    out = ROOT / f"app/libs/ffmpeg-audio-{VERSION}.aar"
    out.parent.mkdir(parents=True, exist_ok=True)
    with zipfile.ZipFile(upstream) as original, zipfile.ZipFile(out, "w") as z:
        for item in original.infolist():
            if not item.is_dir() and not item.filename.startswith("jni/"):
                write(z, item.filename, original.read(item))
        for abi in TARGETS:
            for name in ("ffmpeg", "ffprobe"):
                write(z, f"jni/{abi}/lib{name}.so", (outputs[abi] / name).read_bytes())
            write(z, f"jni/{abi}/libffmpeg.zip.so", empty.getvalue())
    manifest = {"ffmpeg": VERSION, "lame": "3.100", "ndk": "27.2.12479018",
                "aarSha256": sha(out), "sourceSha256": {n: v[1] for n, v in SOURCES.items()},
                "binaries": {f"{abi}/{name}": sha(outputs[abi] / name) for abi in TARGETS for name in ("ffmpeg", "ffprobe")}}
    out.with_suffix(".json").write_text(json.dumps(manifest, indent=2) + "\n")
    print(f"Created {out}: {out.stat().st_size:,} bytes", flush=True)


if __name__ == "__main__":
    main()
