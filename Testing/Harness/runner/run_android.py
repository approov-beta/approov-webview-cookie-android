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

"""Run the harness modes on a dedicated read-only emulator; stop only the emulator started here.

usage: run_android.py <avd> <port> [mode ...] [--lifetime N] [--loop N] [--settle N]
--settle waits N seconds after boot before the first mode. Play Store images restart Google Play services shortly
after a fresh boot, and Android then kills every app that holds one of its providers (the WebView font provider).
Real-SDK modes need APPROOV_CONFIG and (on emulators) APPROOV_DEV_KEY in the environment, and an account with Custom JWTs.
"""
import json
import os
import shlex
import subprocess
import sys
import time
from pathlib import Path

root = Path(__file__).resolve().parents[1]          # <repo>/Testing/Harness
testing = root.parent                                 # <repo>/Testing
results = Path(os.environ.get('HARNESS_RESULTS_DIR') or os.environ.get('HARNESS_RESULTS') or root / 'results')
results.mkdir(parents=True, exist_ok=True)
sdk = Path(os.environ.get('ANDROID_HOME', str(Path.home() / 'Library/Android/sdk')))
adb = str(sdk / 'platform-tools/adb')
flags = sys.argv[1:]
args = [a for i, a in enumerate(flags) if not a.startswith('--') and (i == 0 or not flags[i - 1].startswith('--'))]
avd = args[0] if args else 'Medium_Phone_API_36.0'
port = args[1] if len(args) > 1 else '5590'
modes = args[2:]
lifetime = flags[flags.index('--lifetime') + 1] if '--lifetime' in flags else '20'
loop = flags[flags.index('--loop') + 1] if '--loop' in flags else '45'
settle = int(flags[flags.index('--settle') + 1]) if '--settle' in flags else 0
serial = 'emulator-' + port
package = 'io.approov.webviewcookie.harness'
apk = testing / 'HarnessApp/build/outputs/apk/debug/harness-app-debug.apk'


def run(*cmd, check=True):
    result = subprocess.run(cmd, text=True, capture_output=True)
    if check and result.returncode:
        raise RuntimeError(f'{cmd[:4]}: {result.stderr[-1600:]} {result.stdout[-1600:]}')
    return result.stdout.strip()


def device(*cmd, check=True):
    return run(adb, '-s', serial, *cmd, check=check)


for _ in range(30):                      # a just-stopped emulator can linger in adb's list for a few seconds
    if serial not in run(adb, 'devices'):
        break
    time.sleep(2)
else:
    raise RuntimeError('refusing to reuse existing emulator ' + serial)
log_path = root / f'.runtime/emulator-{port}.log'
log = log_path.open('w')
# CI creates a private AVD in the runner temp directory. Its first boot initializes userdata.
private_ci_avd = (os.environ.get('GITHUB_ACTIONS') == 'true' and avd == 'binding-api36'
                  and os.environ.get('ANDROID_AVD_HOME') == str(Path(os.environ.get('RUNNER_TEMP', '')) / 'binding-avds'))
overlay = [] if private_ci_avd else ['-read-only']
graphics = ['-gpu', 'swiftshader_indirect', '-feature', '-Vulkan'] if private_ci_avd else ['-gpu', 'swiftshader']
emulator = subprocess.Popen([str(sdk / 'emulator/emulator'), '-avd', avd, *overlay, '-no-snapshot', '-port', port, '-no-window', '-no-audio',
                             '-no-boot-anim', '-memory', '3072' if private_ci_avd else '2048', *graphics], stdout=log, stderr=log)
print('started emulator', serial, flush=True)
try:
    end = time.monotonic() + 240
    while time.monotonic() < end:
        if emulator.poll() is not None:
            raise RuntimeError('Emulator exited before boot:\n' + log_path.read_text(errors='replace')[-5000:])
        if device('shell', 'getprop', 'sys.boot_completed', check=False) == '1':
            break
        time.sleep(2)
    else:
        raise RuntimeError('emulator did not boot')
    # Emulator boot can leave wall time behind its host. Use the system time service on this
    # disposable overlay; both the JWT issuer and strict HTTPS verifier then evaluate the same expiry.
    api = device('shell', 'getprop', 'ro.build.version.sdk')
    if int(api) >= 30:
        device('shell', 'settings', 'put', 'global', 'auto_time', '0')
        for _ in range(5):
            skew = abs(int(device('shell', 'date', '+%s')) - int(time.time()))
            if skew <= 1:
                break
            # The adb shell has SET_TIME on stock images. SUGGEST_MANUAL_TIME_AND_ZONE
            # is a separate permission unavailable on the Play Store emulator.
            response = device('shell', 'cmd', 'alarm', 'set-time', str(int(time.time() * 1000)), check=False)
            time.sleep(1)
        else:
            raise RuntimeError(f'Emulator clock differs from HTTPS verifier by {skew}s: {response}')
    # The pages always use 18843 and 18844 on the device. HARNESS_LISTEN_PORTS names the host ports of the backend.
    host_ports = os.environ.get('HARNESS_LISTEN_PORTS', '18843,18844').split(',')
    device('reverse', 'tcp:18843', 'tcp:' + host_ports[0])
    device('reverse', 'tcp:18844', 'tcp:' + host_ports[1])
    for key in ['global_http_proxy_host', 'global_http_proxy_port', 'global_http_proxy_exclusion_list', 'global_proxy_pac_url']:
        device('shell', 'settings', 'delete', 'global', key, check=False)
    device('shell', 'settings', 'put', 'global', 'http_proxy', ':0')
    if int(api) < 24:
        # No Network Security Configuration before API 24: trust the disposable CA through the user store of this
        # read-only emulator overlay instead (user CAs are trusted by apps on these API levels).
        import hashlib, subprocess as sp
        name = sp.run(['openssl', 'x509', '-in', str(root / '.runtime/ca.pem'), '-subject_hash_old', '-noout'], capture_output=True, text=True).stdout.strip() + '.0'
        device('root'); time.sleep(3)
        device('push', str(root / '.runtime/ca.pem'), '/data/misc/user/0/cacerts-added/' + name)
        device('shell', 'chmod', '644', '/data/misc/user/0/cacerts-added/' + name)
    if private_ci_avd:
        device('shell', 'wm', 'dismiss-keyguard')
        for _ in range(60):
            if device('shell', 'am', 'get-started-user-state', '0', check=False) == 'RUNNING_UNLOCKED':
                break
            time.sleep(1)
        else:
            raise RuntimeError('Android user storage did not unlock')
    for attempt in range(3):
        try:
            device('install', '-r', str(apk))
            break
        except RuntimeError as error:
            # A fresh emulator can restart the package service during first boot, as with the activity service below.
            # Retry this infrastructure error only.
            if not private_ci_avd or 'Broken pipe' not in str(error) or attempt == 2:
                raise
            time.sleep(5)
    if settle:
        print('waiting', settle, 's for the image to settle', flush=True)
        time.sleep(settle)
    webview_package = ''
    for pkg in ('com.google.android.webview', 'com.android.webview'):
        for line in device('shell', 'dumpsys', 'package', pkg, check=False).splitlines():
            if 'versionName=' in line:
                webview_package = line.strip().split('=', 1)[1]; break
        if webview_package:
            break
    major = int(webview_package.split('.')[0]) if webview_package else 0
    if not modes:
        modes = ['mock', 'mockFile', 'mockAsset', 'mockMulti']
        if major >= 55:
            modes += ['mockHeader', 'mockRejected']
        if major >= 80:
            modes.append('mockBound')
    if 0 < major < 55 and any(part in mode for mode in modes for part in ('Bound', 'Header')):
        raise RuntimeError('Binding coverage requires the modern harness page (WebView 55 or later)')
    for mode in modes:
        this_loop = loop if not mode.endswith('Long') else '330'
        if mode.startswith('mock'):
            if device('shell', 'pm', 'clear', package) != 'Success':
                raise RuntimeError('Could not reset fixture app data for ' + mode)
        else:
            # Keep the SDK's state (no new attestation identity per mode), but not the WebView's cookies: a session
            # cookie left by a cookie-binding mode would make the next mode's requests fail the binding rule.
            device('shell', 'am', 'force-stop', package)
            device('shell', 'run-as', package, 'rm', '-rf', 'files/result.json', 'app_webview')
        device('shell', 'logcat', '-c', check=False)
        start = ['shell', 'am', 'start', '-n', package + '/.MainActivity', '--es', 'mode', mode, '--el', 'lifetime', lifetime, '--el', 'loop', this_loop]
        if mode.startswith('real'):
            config, devkey = os.environ.get('APPROOV_CONFIG'), os.environ.get('APPROOV_DEV_KEY')
            if not config:
                print(json.dumps({'api': api, 'mode': mode, 'skipped': 'set APPROOV_CONFIG (and APPROOV_DEV_KEY for emulators)'}), flush=True)
                continue
            # adb runs the command through the device shell: quote the values, or a config string that starts with
            # "#" (the current format) is read as a comment and the activity gets no config.
            start += ['--es', 'approovConfig', shlex.quote(config)] \
                + (['--es', 'approovDevKey', shlex.quote(devkey)] if devkey else [])
        print('launching', mode, 'on WebView', webview_package, flush=True)
        for attempt in range(3):
            try:
                device(*start)
                break
            except RuntimeError as error:
                # A fresh emulator can restart the activity service during first boot.
                # Retry this infrastructure error only, before the test has started.
                if not private_ci_avd or 'Broken pipe' not in str(error) or attempt == 2 or emulator.poll() is not None:
                    raise
                time.sleep(3)
                if device('shell', 'pidof', package, check=False):
                    break
        end = time.monotonic() + int(this_loop) + 150
        output = ''
        while time.monotonic() < end:
            output = device('shell', 'run-as', package, 'cat', 'files/result.json', check=False)
            if output.startswith('{'):
                break
            time.sleep(1)
        if not output.startswith('{'):
            (results / f'android-{api}-{mode}.logcat.txt').write_text(device('shell', 'logcat', '-d', '-s', 'CookieHarness', 'chromium', 'AndroidRuntime', check=False))
            raise RuntimeError('no result for ' + mode)
        result = json.loads(output)
        result['runner'] = {'avd': avd, 'readOnlyOverlay': bool(overlay), 'webViewPackageVersion': webview_package}
        result.setdefault('webViewVersion', webview_package)
        target = results / f'android-{api}-{mode}.json'
        target.write_text(json.dumps(result, indent=2) + '\n')
        checks = result.get('results', [])
        print(json.dumps({'api': api, 'mode': mode, 'webView': result.get('webViewVersion'), 'checks': len(checks), 'failed': [c['name'] for c in checks if not c.get('passed')],
                          'loop': (result.get('observations') or {}).get('loop'), 'stats': result.get('publisherStats'), 'approov': result.get('approovFetchStatuses')}), flush=True)
        required = {'mockBound': 'first_request_after_login_is_bound', 'mockHeader': 'cross_origin_header_bound'}
        if (not checks or result.get('mode') != mode or any(c.get('passed') is not True for c in checks)
                or mode in required and not any(c.get('name') == required[mode] for c in checks)):
            raise RuntimeError('incomplete or failed checks for ' + mode)
except Exception:
    if private_ci_avd:
        print(log_path.read_text(errors='replace')[-4500:], flush=True)
        diagnostics = device('logcat', '-d', '-t', '160', '-s', 'AndroidRuntime', 'ActivityManager', 'chromium', 'CookieHarness', check=False)
        print(diagnostics[-6000:], flush=True)
    raise
finally:
    if emulator.poll() is None:
        device('emu', 'kill', check=False)
        try:
            emulator.wait(timeout=30)
        except subprocess.TimeoutExpired:
            emulator.terminate()
    log.close()
    print('stopped emulator', serial, flush=True)
