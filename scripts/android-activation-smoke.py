#!/usr/bin/env python3
"""Exercise the installed release app through its Android accessibility tree."""
import os
import re
import subprocess
import sys
import time
from xml.etree import ElementTree


PACKAGE = "com.unitrading.demo"
ACTIVITY = f"{PACKAGE}/com.unitrading.android.MainActivity"
DUMP = "/sdcard/unitrading-activation-smoke.xml"


def adb(*args, check=True, timeout=20):
    result = subprocess.run(["adb", *args], capture_output=True, text=True, timeout=timeout)
    if check and result.returncode:
        raise RuntimeError(f"adb {args[0]} failed: {result.stderr.strip()}")
    return result.stdout.strip()


def nodes():
    adb("shell", "uiautomator", "dump", DUMP)
    tree = ElementTree.fromstring(adb("exec-out", "cat", DUMP))
    return [item.attrib for item in tree.iter("node") if item.get("package") == PACKAGE]


def wait_until(find, label, timeout):
    end = time.monotonic() + timeout
    while time.monotonic() < end:
        try:
            result = find(nodes())
            if result:
                return result
        except (RuntimeError, subprocess.TimeoutExpired, ElementTree.ParseError):
            pass
        time.sleep(1)
    raise RuntimeError(f"The app did not display {label}")


def labeled(items, text):
    return next((node for node in items if text in (node.get("text"), node.get("content-desc"))), None)


def tap(node):
    left, top, right, bottom = map(int, re.findall(r"\d+", node["bounds"]))
    adb("shell", "input", "tap", str((left + right) // 2), str((top + bottom) // 2))


key = os.environ.get("UNITRADING_LICENSE_KEY")
if not key or not re.fullmatch(r"[A-Za-z0-9]+", key):
    raise SystemExit("The mobile smoke test needs its activation code")
adb("install", "-r", sys.argv[1], timeout=120)
adb("shell", "pm", "clear", PACKAGE)
adb("logcat", "-b", "crash", "-c")
try:
    output = adb("shell", "am", "start", "-W", "-n", ACTIVITY)
    if "Status: ok" not in output:
        raise RuntimeError(output)
    wait_until(lambda items: labeled(items, "输入授权码"), "the activation page after a cold start", 90)
    print("ANDROID_COLD_START PASS", flush=True)
    field = wait_until(lambda items: next((item for item in items if item.get("class") == "android.widget.EditText"), None),
                       "the activation field", 30)
    tap(field)
    adb("shell", "input", "text", key)
    if "mInputShown=true" in adb("shell", "dumpsys", "input_method", check=False):
        adb("shell", "input", "keyevent", "KEYCODE_BACK")
    try:
        submit = wait_until(lambda items: labeled(items, "验证并进入"), "the activation submit button", 8)
    except RuntimeError:
        # A focused single-line password field also submits through its Done action.
        adb("shell", "input", "keyevent", "KEYCODE_ENTER")
    else:
        if submit.get("enabled") == "false":
            raise RuntimeError("The activation submit button remained disabled after typing")
        tap(submit)
    wait_until(lambda items: labeled(items, "登录交易账户"), "the account login page after activation", 120)
    time.sleep(3)
    if not adb("shell", "pidof", PACKAGE) or not labeled(nodes(), "登录交易账户"):
        raise RuntimeError("The app did not remain on the account login page")
    print("ANDROID_ACTIVATION PASS", flush=True)
finally:
    crashes = adb("logcat", "-b", "crash", "-d", check=False)
    if PACKAGE in crashes:
        print(crashes, file=sys.stderr)
        raise SystemExit("The Android app crashed during the smoke test")
