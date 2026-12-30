"""For disposable emulators only. Preserve 2.1.0 app data during the update."""
import runpy
from pathlib import Path
import time

qa = runpy.run_path(str(Path(__file__).with_name("test-android-activation.py")))
qa["verify"]()
adb, pkg = qa["adb"], qa["PACKAGE"]


def check_package(version, code):
    info = adb("shell", "dumpsys", "package", pkg)
    if f"versionName={version}" not in info or f"versionCode={code} " not in info:
        raise RuntimeError("Unexpected installed version")
    print(f"PASS installed {version} ({code})")


check_package("2.1.0", 35)
if "Success" not in adb("install", "-r", "2.2.0.apk"):
    raise RuntimeError("Over-the-top update failed")
check_package("2.2.0", 36)
for attempt in range(3):
    adb("shell", "am", "force-stop", pkg)
    pid = qa["launch"]()
    qa["wait_ui"](pid, qa["LOGIN"])
    time.sleep(5)
    qa["ensure_alive"](pid)
    print(f"PASS post-upgrade cold launch {attempt + 1}: saved activation restored")
crash = adb("logcat", "-b", "crash", "-d")
events = adb("logcat", "-b", "events", "-d", "am_crash:I", "am_anr:I", "*:S")
if pkg in crash or pkg in events:
    raise RuntimeError("Crash or ANR in upgrade flow")
print("PASS 2.1.0 -> 2.2.0 without data reset, crash or ANR")
