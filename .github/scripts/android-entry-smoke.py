"""On an ephemeral emulator, exercise the release APKs through the Android launcher."""
import re
import subprocess
import time
import xml.etree.ElementTree as ET

PKG = "com.unitrading.demo"
ACTIVITY = PKG + "/com.unitrading.android.MainActivity"

def adb(*args, check=True):
    return subprocess.run(["adb", *args], capture_output=True, text=True,
                          check=check, timeout=30).stdout.strip()

def launch():
    adb("shell", "am", "force-stop", PKG)
    adb("logcat", "-c")
    adb("shell", "am", "start", "-W", "-n", ACTIVITY)

def wait_for(find, label):
    deadline = time.monotonic() + 90
    while time.monotonic() < deadline:
        crash = adb("logcat", "-b", "crash", "-d", "-t", "100", check=False)
        if "Process: " + PKG + "," in crash:
            raise RuntimeError(crash[-16000:])
        try:
            out = adb("exec-out", "uiautomator", "dump", "/dev/tty", check=False)
            start, end = out.index("<?xml"), out.index("</hierarchy>") + len("</hierarchy>")
            for node in ET.fromstring(out[start:end]).iter("node"):
                if node.get("package") == PKG and find(node):
                    return node
        except (ValueError, ET.ParseError, subprocess.TimeoutExpired):
            pass
        time.sleep(0.5)
    raise RuntimeError("Missing " + label)

def tap(node):
    x1, y1, x2, y2 = map(int, re.findall(r"\d+", node.get("bounds")))
    adb("shell", "input", "tap", str((x1+x2)//2), str((y1+y2)//2))

def login(label):
    wait_for(lambda n: "登录交易账户" in n.get("text",""), label)
    assert adb("shell","pidof",PKG)
    print(label, flush=True)

def activate(label):
    field = wait_for(lambda n:n.get("class") == "android.widget.EditText" and n.get("enabled") == "true", "activation field")
    tap(field)
    adb("shell", "input", "text", "propfirmvip")
    # The field's Done IME action submits using the same handler as its button.
    adb("shell", "input", "keyevent", "66")
    login(label)

adb("shell", "wm", "size", "1080x2400")
adb("shell", "wm", "density", "420")
adb("install", "/tmp/old-test.apk")
launch()
activate("1.8.3 phone activation reached broker login")
adb("install", "-r", "/tmp/current-test.apk")
launch()
deadline = time.monotonic() + 35
while time.monotonic() < deadline:
    crash = adb("logcat","-b","crash","-d",check=False)
    if "java.lang.VerifyError" in crash and "com.unitrading.ui.TradingScreenKt" in crash:
        print("Reproduced original v1.8.4 VerifyError after an in-place upgrade", flush=True)
        break
    time.sleep(1)
else:
    raise RuntimeError("Original v1.8.4 crash was not reproduced")
adb("install", "-r", "/tmp/fixed-test.apk")
launch()
login("Fixed release recovered original activation after upgrade")
adb("shell","pm","clear",PKG)
launch()
activate("Fresh fixed release activation reached broker login")
adb("shell","wm","size","1600x1000")
adb("shell","wm","density","160")
launch()
login("Fixed release restored activation on tablet cold start")
