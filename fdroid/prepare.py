"""Stage the F-Droid project in a new directory. No signing inputs or cached binaries."""
from pathlib import Path
from shutil import copy2, copytree, ignore_patterns
import re
import xml.etree.ElementTree as ET

here = Path(__file__).resolve().parent
android = here.parent / "levik_vpn_android"
project = here / "project"
if (project / "settings.gradle.kts").exists():
    raise SystemExit("Use a fresh checkout for staging. The existing project has not been overwritten.")
app = project / "app"
if not (app / "gradle.lockfile").is_file():
    raise SystemExit("Missing F-Droid dependency lock")
for name in ("settings.gradle.kts", "build.gradle.kts", "gradle.properties", "gradle.lockfile"):
    copy2(android / name, project)
(project / "gradle").mkdir()
copy2(android / "gradle/verification-metadata.xml", project / "gradle")
copy2(android / "app/proguard-rules.pro", app)
(project / "gradle/wrapper").mkdir()
copy2(android / "gradle/wrapper/gradle-wrapper.properties", project / "gradle/wrapper")

ignore = ignore_patterns("build", ".git", ".DS_Store", "*.so", "*.aar", "*.jar")
copytree(android / "native", project / "native", ignore=ignore)
copytree(here.parent / "levik_whitelist_relay", project / "relay", ignore=ignore)

src = android / "app/src"
package = Path("java/com/leviknet/vpn")
for name in ("main", "test"):
    copytree(src / name, app / "src" / name, ignore=ignore)
copy2(here / "DistributionPolicyTest.kt", app / "src/test" / package)
flavor = app / "src/fdroid"
copytree(src / "direct", flavor, ignore=ignore_patterns(
    "update", "DistributionUpdateUi.kt", "DistributionPrivacyUi.kt", "file_paths.xml", ".DS_Store"))
copytree(src / "testDirect", app / "src/testFdroid", ignore=ignore_patterns("update"))
tests = app / "src/androidTest" / package
(tests / "ui").mkdir(parents=True)
copy2(src / "androidTest" / package / "HotSwitchTestRunner.kt", tests)
for screen in ("ConnectionOverview", "ServerStats"):
    copy2(src / "androidTest" / package / f"ui/{screen}InstrumentedTest.kt", tests / "ui")
updates = flavor / package / "core/update"
updates.mkdir()
copy2(src / "direct" / package / "core/update/DistributionUpdateLauncher.kt", updates)
copy2(src / "play" / package / "core/update/AppUpdateManagerFactory.kt", updates)
copy2(here / "DistributionUpdateUi.kt", flavor / package / "ui")
copy2(src / "play" / package / "ui/DistributionPrivacyUi.kt", flavor / package / "ui")
for locale in ("values", "values-ru"):
    copy2(src / "play/res" / locale / "strings.xml", flavor / "res" / locale / "disclosures.xml")

ns = "http://schemas.android.com/apk/res/android"
ET.register_namespace("android", ns)
manifest = flavor / "AndroidManifest.xml"
tree = ET.parse(manifest)
for parent, tag, name in (
    (tree.getroot(), "uses-permission", "android.permission.REQUEST_INSTALL_PACKAGES"),
    (tree.find("application"), "provider", "androidx.core.content.FileProvider"),
):
    node = parent.find(f"{tag}[@{{{ns}}}name='{name}']")
    if node is None:
        raise ValueError(f"Distribution manifest changed, review {name}")
    parent.remove(node)
tree.write(manifest, encoding="utf-8", xml_declaration=True)


def replace_once(text, before, after):
    if text.count(before) != 1:
        raise ValueError(f"Review upstream changes to {before!r}")
    return text.replace(before, after)


routing_test = app / "src/test" / package / "core/platform/SignedRoutingCatalogTest.kt"
routing_test.write_text(replace_once(routing_test.read_text(), "../../config/", "../../../config/"))

# Optional reporting must start disabled, including upgrades from another channel.
settings = app / "src/main" / package / "data/AppSettings.kt"
text = settings.read_text()
for key in ("connectionTelemetryPreferenceKey", "whitelistMapPreferenceKey"):
    text = replace_once(text, f"getBoolean({key}, !BuildConfig.IS_PLAY_DISTRIBUTION)",
                        f"getBoolean({key}, false)")
text = replace_once(text, "getBoolean(SHARE_PRESENCE, true)", "getBoolean(SHARE_PRESENCE, false)")
for key in ("connection_telemetry_enabled", "whitelist_map_enabled", "anonymous_telemetry_enabled", "share_presence"):
    text = replace_once(text, f'"{key}"', f'"fdroid_{key}"')
settings.write_text(text)

ui = app / "src/main" / package / "ui"
screen = ui / "LevikVpnApp.kt"
screen.write_text(replace_once(screen.read_text(), "requiresConsent = BuildConfig.IS_PLAY_DISTRIBUTION,",
                               "requiresConsent = true,"))
model = ui / "AppViewModel.kt"
text = model.read_text()
for prompt in ("optionalDataDisclosure = OptionalDataDisclosure.MAP",
               "optionalDataDisclosure = OptionalDataDisclosure.DIAGNOSTICS",
               "connectionTelemetryPromptRequested = true"):
    before = "if (BuildConfig.IS_PLAY_DISTRIBUTION && enabled) {\n            mutableState.update { it.copy(" + prompt
    text = replace_once(text, before, before.replace("BuildConfig.IS_PLAY_DISTRIBUTION && ", ""))
model.write_text(text)

# Share the version, SDK settings, LTE integrity checks and dependency versions.
# Only allow the non-signing sections. Stop if the source layout changes.
base = (android / "app/build.gradle.kts").read_text()


def section(start, end):
    return base[base.index(start):base.index(end, base.index(start))]


gradle = (here / "app.gradle.kts.in").read_text()
gradle = replace_once(gradle, "// SHARED_ASSETS",
                      section("fun sha256(file:", "fun sha256(bytes:") +
                      section("val lteRoutingAssets =", "fun buildConfigString("))
gradle = replace_once(gradle, "// SHARED_ANDROID",
                      section("android {", '        buildConfigField("String", "CABINET_BASE_URL"'))
gradle = replace_once(gradle, "// SHARED_BUILD_TYPES", section("    buildTypes {", "    flavorDimensions"))
gradle = replace_once(gradle, "// SHARED_OPTIONS", section("    buildFeatures {", "androidComponents {"))
gradle = replace_once(gradle, "// SHARED_KOTLIN", section("kotlin {", "fun requireReleaseSigning("))
deps = base[base.index("    implementation(platform("):]
deps = "\n".join(line for line in deps.splitlines() if 'add("playImplementation"' not in line)
gradle = replace_once(gradle, "// SHARED_DEPENDENCIES", deps)
if re.search(r"playImplementation|com\.google\.(android\.(play|gms)|firebase)|signingConfigs\s*\{", gradle):
    raise ValueError("Unexpected Play dependencies or signing configuration")
(app / "build.gradle.kts").write_text(gradle)
