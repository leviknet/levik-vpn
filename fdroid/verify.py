"""Check the unsigned F-Droid artifact before submission. Requires Android build-tools on PATH."""
from pathlib import Path
import subprocess
import sys
import zipfile

apk = Path(sys.argv[1]) if len(sys.argv) > 1 else Path(__file__).resolve().parent / (
    "project/app/build/outputs/apk/fdroid/release/app-fdroid-release-unsigned.apk"
)
manifest = subprocess.check_output(["aapt", "dump", "xmltree", apk, "AndroidManifest.xml"], text=True)
for required in ("com.leviknet.vpn.vpn.LevikVpnService", "android.permission.BIND_VPN_SERVICE"):
    if required not in manifest:
        raise SystemExit(f"Missing VPN declaration: {required}")
for prohibited in ("REQUEST_INSTALL_PACKAGES", "com.leviknet.vpn.fileprovider", "android:debuggable("):
    if prohibited in manifest:
        raise SystemExit(f"Unexpected manifest entry: {prohibited}")

abis = {"arm64-v8a": 183, "armeabi-v7a": 40, "x86_64": 62}
libraries = ("gojni", "levikrelay", "levikyandex", "leviktuic", "levikgame", "leviktrusttunnel")
with zipfile.ZipFile(apk) as archive:
    entries = archive.namelist()
    packaged = {item.split("/")[1] for item in entries if item.startswith("lib/")}
    if packaged != set(abis):
        raise SystemExit(f"Unexpected APK architectures: {packaged}")
    for abi, machine in abis.items():
        for library in libraries:
            name = f"lib/{abi}/lib{library}.so"
            with archive.open(name) as binary:
                header = binary.read(20)
            if header[:4] != b"\x7fELF" or int.from_bytes(header[18:20], "little") != machine:
                raise SystemExit(f"Incorrect native library: {name}")
            if library == "gojni" and b"github.com/xtls/libxray\tv1.260728.0\t" not in archive.read(name):
                raise SystemExit(f"Expected versioned libXray source in {name}")
    for item in entries:
        if item.startswith("classes") and item.endswith(".dex"):
            dex = archive.read(item)
            for marker in (b"Lcom/google/android/play/", b"Lcom/google/android/gms/",
                           b"Lcom/google/firebase/", b"application/vnd.android.package-archive"):
                if marker in dex:
                    raise SystemExit(f"Unexpected code in {item}: {marker!r}")
print(f"Verified F-Droid VPN manifest, DEX and {len(abis) * len(libraries)} native components")
