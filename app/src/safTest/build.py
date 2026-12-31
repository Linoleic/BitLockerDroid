"""Build the standalone SAF test caller without changing the app build or device."""
import os
from pathlib import Path
import subprocess
import tempfile
import zipfile

source = Path(__file__).resolve().parent
sdk = Path(os.environ.get("ANDROID_HOME") or os.environ["ANDROID_SDK_ROOT"])
tools = sdk / "build-tools/35.0.0"
jar = sdk / "platforms/android-35/android.jar"
apk = source.parents[1] / "build/safTest/check.apk"
apk.parent.mkdir(parents=True, exist_ok=True)
bat = ".bat" if os.name == "nt" else ""


def run(*args):
    subprocess.run([str(arg) for arg in args], check=True)


with tempfile.TemporaryDirectory() as temp:
    work = Path(temp)
    raw = work / "raw.apk"
    run("javac", "--release", "11", "-cp", jar, "-d", work, source / "CheckActivity.java")
    run(tools / ("d8" + bat), "--min-api", "33", "--lib", jar, "--output", work,
        *work.rglob("*.class"))
    run(tools / ("aapt2.exe" if bat else "aapt2"), "link", "-I", jar,
        "--manifest", source / "AndroidManifest.xml", "-o", raw)
    with zipfile.ZipFile(raw, "a") as archive:
        archive.write(work / "classes.dex", "classes.dex")
    signer = tools / ("apksigner" + bat)
    run(signer, "sign", "--ks", Path.home() / ".android/debug.keystore",
        "--ks-pass", "pass:android", "--out", apk, raw)
    run(signer, "verify", apk)
    print(apk)
