"""Render a local fdroiddata entry pinned to a committed Android source tree."""
from pathlib import Path
import re
import subprocess

here = Path(__file__).resolve().parent


def git(*args):
    return subprocess.check_output(["git", *args], cwd=here.parent, text=True).strip()


commit = git("rev-parse", "HEAD")
if git("status", "--porcelain", "--", "fdroid", "fastlane/metadata/android",
       "levik_vpn_android", "levik_whitelist_relay"):
    raise SystemExit("Commit the reviewed Android and F-Droid changes before generating metadata.")


def read(path):
    return git("show", f"{commit}:{path}")


def field(path, pattern):
    value, = re.findall(pattern, read(path), re.MULTILINE)
    return value


name = field("levik_vpn_android/build.gradle.kts", r'^version = "(\d+\.\d+\.\d+)"$')
code = field("levik_vpn_android/app/build.gradle.kts", r'^ +versionCode = (\d+)$')
package = field("levik_vpn_android/app/build.gradle.kts", r'^ +applicationId = "([a-z.]+)"$')
template = read(f"fdroid/{package}.yml.in")
metadata = template.replace("@COMMIT@", commit).replace("@VERSION@", name).replace("@CODE@", code)
output = here / "build/submission/metadata" / f"{package}.yml"
output.parent.mkdir(parents=True, exist_ok=True)
output.write_text(metadata + "\n")
draft = read("fdroid/merge-request.md").replace(
    "](../fastlane/", f"](https://raw.githubusercontent.com/leviknet/levik-vpn/{commit}/fastlane/"
)
(output.parent.parent / "merge-request.md").write_text(draft + "\n")
print(f"{name} ({code}) {commit} -> {output}")
