#
# MIT License
#
# Copyright (c) 2016-present, Approov Ltd.
#
# Permission is hereby granted, free of charge, to any person obtaining a copy of this software and associated documentation files
# (the "Software"), to deal in the Software without restriction, including without limitation the rights to use, copy, modify, merge,
# publish, distribute, sublicense, and/or sell copies of the Software, and to permit persons to whom the Software is furnished to do so,
# subject to the following conditions:
#
# The above copyright notice and this permission notice shall be included in all copies or substantial portions of the Software.
#
# THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF
# MERCHANTABILITY, FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR
# ANY CLAIM, DAMAGES OR OTHER LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM, OUT OF OR IN CONNECTION WITH
# THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE SOFTWARE.

"""Boot each AVD read-only, report API level and stock WebView package version, then stop it."""
import os, subprocess, sys, time
from pathlib import Path
sdk = Path(os.environ.get('ANDROID_HOME', str(Path.home() / 'Library/Android/sdk')))
adb = str(sdk / 'platform-tools/adb')
port = 5620
for avd in sys.argv[1:]:
    serial = f'emulator-{port}'
    log = open(f'/tmp/probe-{port}.log', 'w')
    emu = subprocess.Popen([str(sdk / 'emulator/emulator'), '-avd', avd, '-read-only', '-no-snapshot', '-port', str(port), '-no-window', '-no-audio', '-no-boot-anim', '-gpu', 'swiftshader'], stdout=log, stderr=log)
    end = time.monotonic() + 240
    booted = False
    while time.monotonic() < end and emu.poll() is None:
        if subprocess.run([adb, '-s', serial, 'shell', 'getprop', 'sys.boot_completed'], capture_output=True, text=True).stdout.strip() == '1':
            booted = True; break
        time.sleep(3)
    if booted:
        api = subprocess.run([adb, '-s', serial, 'shell', 'getprop', 'ro.build.version.sdk'], capture_output=True, text=True).stdout.strip()
        rel = subprocess.run([adb, '-s', serial, 'shell', 'getprop', 'ro.build.version.release'], capture_output=True, text=True).stdout.strip()
        versions = {}
        for pkg in ('com.google.android.webview', 'com.android.webview', 'com.android.chrome'):
            out = subprocess.run([adb, '-s', serial, 'shell', 'dumpsys', 'package', pkg], capture_output=True, text=True).stdout
            for line in out.splitlines():
                if 'versionName=' in line:
                    versions[pkg] = line.strip().split('=', 1)[1]; break
        print({'avd': avd, 'api': api, 'release': rel, 'webview': versions}, flush=True)
    else:
        print({'avd': avd, 'error': 'did not boot'}, flush=True)
    subprocess.run([adb, '-s', serial, 'emu', 'kill'], capture_output=True)
    try: emu.wait(timeout=30)
    except subprocess.TimeoutExpired: emu.terminate()
    port += 2
