#!/usr/bin/env python3
"""Build JCam from source into a dev-package APK, reusing the released APK's assets/libs."""
import os, shutil, subprocess, sys, zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent
SDK = Path.home() / "Library/Android/sdk"
BT = SDK / "build-tools/35.0.0"
AJAR = SDK / "platforms/android-35/android.jar"
JAVA_HOME = Path("/Library/Java/JavaVirtualMachines/temurin-17.jdk/Contents/Home")
DONOR = Path.home() / "Downloads/JCam-V7.3.apk"
DONOR_SHA256 = "2ab5ff562286b7c50a1cb9812960c06dd09dbee5d204dbd324e989287aad261a"  # official v7.3.0
OUT = Path("/Users/ddd/Documents/ai/cam-J/jcam-mod")
BUILD = OUT / "build"


def verify_donor():
    import hashlib
    if not DONOR.is_file():
        raise SystemExit(f"missing donor {DONOR}; download the official JCam-V7.3.apk")
    digest = hashlib.sha256(DONOR.read_bytes()).hexdigest()
    if digest != DONOR_SHA256:
        raise SystemExit(f"donor is not the official v7.3.0 build (sha256 {digest})")
    return digest

env = dict(os.environ, JAVA_HOME=str(JAVA_HOME), PATH=f"{JAVA_HOME}/bin:{BT}:{os.environ['PATH']}")


def run(*cmd):
    r = subprocess.run(list(map(str, cmd)), env=env, capture_output=True, text=True)
    if r.returncode:
        print(r.stdout[-3000:], r.stderr[-3000:])
        raise SystemExit("failed: " + " ".join(map(str, cmd)))
    return r.stdout


def patch_jsr_runtime(data):
    """Make the shipped JSR-SF runtime honour the burst length written into job.json."""
    import io
    source = zipfile.ZipFile(io.BytesIO(data))
    buffer = io.BytesIO()
    with zipfile.ZipFile(buffer, "w", zipfile.ZIP_DEFLATED) as out:
        for info in source.infolist():
            payload = source.read(info.filename)
            if info.filename == "run.py":
                text = payload.decode("utf-8")
                old = "paths = [str(job / f'{i:02d}.dng') for i in range(10)]"
                new = "paths = [str(job / f'{i:02d}.dng') for i in range(int(spec.get('frameCount', 10)))]"
                if old not in text:
                    raise SystemExit("JSR runtime run.py frame list not found")
                payload = text.replace(old, new).encode("utf-8")
            out.writestr(info, payload)
    return buffer.getvalue()


def main():
    verify_donor()
    BUILD.mkdir(parents=True, exist_ok=True)
    OUT.mkdir(parents=True, exist_ok=True)
    classes, dex = BUILD / "classes", BUILD / "dex"
    for d in (classes, dex):
        shutil.rmtree(d, ignore_errors=True)
        d.mkdir(parents=True)

    jars = [ROOT / ".cache/java" / n for n in ("litert.jar", "litert-api.jar", "qnn-litert-delegate.jar")]
    if not all(j.is_file() for j in jars):
        run(sys.executable, ROOT / "tools/fetch_dependencies.py", "--out", ROOT / ".cache/java")

    sources = sorted(str(p) for p in (ROOT / "app/src").rglob("*.java"))
    print(f"[1/5] javac {len(sources)} files")
    run("javac", "-encoding", "UTF-8", "-source", "8", "-target", "8", "-Xlint:-options",
        "-classpath", os.pathsep.join([str(AJAR), *map(str, jars)]),
        "-d", classes, *sources)

    print("[2/5] d8")
    run(BT / "d8", "--lib", AJAR, "--min-api", "29", "--output", dex,
        *(str(p) for p in classes.rglob("*.class")),
        *(str(j) for j in jars))

    print("[3/5] aapt2")
    run(BT / "aapt2", "compile", "--dir", ROOT / "app/res", "-o", BUILD / "res.zip")
    run(BT / "aapt2", "link", "-I", AJAR,
        "--manifest", ROOT / "app/AndroidManifest-dev.xml",
        "--min-sdk-version", "29", "--target-sdk-version", "35",
        "-o", BUILD / "framework.apk", BUILD / "res.zip")

    print("[4/5] assemble")
    final = BUILD / "unsigned.apk"
    with zipfile.ZipFile(BUILD / "framework.apk") as fw, \
            zipfile.ZipFile(DONOR) as dn, zipfile.ZipFile(final, "w") as z:
        for info in fw.infolist():
            z.writestr(info, fw.read(info.filename))
        for info in dn.infolist():
            n = info.filename
            if n == "classes.dex" or n.startswith("META-INF/") or n.startswith("res/") \
                    or n in ("AndroidManifest.xml", "resources.arsc") or n.endswith("/"):
                continue
            if n == "assets/jsr-sf-runtime.zip":
                z.writestr(info, patch_jsr_runtime(dn.read(n)))
                continue
            z.writestr(info, dn.read(n))
        z.writestr("classes.dex", (dex / "classes.dex").read_bytes(), zipfile.ZIP_DEFLATED)

    print("[5/5] zipalign + sign")
    aligned = BUILD / "aligned.apk"
    run(BT / "zipalign", "-f", "-P", "16", "4", final, aligned)
    out = OUT / "JCam-7.3.0-dev.apk"
    out.unlink(missing_ok=True)
    run(BT / "apksigner", "sign", "--v1-signing-enabled", "false", "--ks", Path.home() / ".android/debug.keystore",
        "--ks-pass", "pass:android", "--key-pass", "pass:android",
        "--ks-key-alias", "androiddebugkey", "--out", out, aligned)
    run(BT / "apksigner", "verify", out)
    with zipfile.ZipFile(out) as check:
        if check.testzip() is not None:
            raise SystemExit("APK 校验失败")
    print(out, f"{out.stat().st_size / 2**20:.1f} MB")


if __name__ == "__main__":
    main()
