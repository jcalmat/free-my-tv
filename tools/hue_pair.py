#!/usr/bin/env python3
"""Pairs Free My TV with your Philips Hue bridge and sends the key it makes to the TV, so it never goes into the APK
(any app on the TV can read an installed APK) or into config.properties, and is never printed.

    python3 tools/hue_pair.py 192.168.1.50                  # pairs, then sends the key to the TV at 192.168.1.50
    python3 tools/hue_pair.py                               # the TV adb is already connected to
    python3 tools/hue_pair.py 192.168.1.50 http://192.168.1.18   # the bridge, when config.properties has none

Press the round button on top of the bridge when asked: the bridge only makes a key within 30 seconds of that press.
The bridge is hue_bridge from config.properties. The key opens every light in your home, as the Hue app does: send it
to your own TV only. `python3 tools/send_key.py --remove hue_key` takes it off the TV, and the Hue app's
Settings > Bridge > Apps lists "freemytv" to remove it from the bridge.
"""
import json
import os
import subprocess
import sys
import time
import urllib.error
import urllib.request

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
import send_key   # noqa: E402


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, *args):
        return None


def pair(server):
    """The key the bridge makes once its button was pressed (None after about a minute without a press)."""
    opener = urllib.request.build_opener(NoRedirect)
    body = json.dumps({'devicetype': 'freemytv#tv'}).encode()
    for attempt in range(30):
        req = urllib.request.Request(server + '/api', data=body, headers={'Content-Type': 'application/json'})
        with opener.open(req, timeout=8) as r:
            answer = json.load(r)
        item = answer[0] if answer else {}
        if 'success' in item:
            return item['success']['username']
        error = item.get('error', {})
        if error.get('type') != 101:   # 101: the link button wasn't pressed (yet)
            raise RuntimeError(error.get('description') or 'the bridge refused')
        if attempt == 0:
            print('Press the round button on top of the Hue bridge now…')
        time.sleep(2)
    return None


def main():
    args = sys.argv[1:]
    if args and args[0] in ('-h', '--help'):
        print(__doc__.strip())
        return 0
    ip = args[0] if args and args[0][0].isdigit() else None
    rest = args[1:] if ip else args
    server = (rest[0] if rest else send_key.prop('hue_bridge')).rstrip('/')
    if not server.startswith('http://'):
        print('Which bridge? Put hue_bridge=http://<its address> in config.properties, or give it as the last argument.')
        return 2
    try:
        key = pair(server)
    except (urllib.error.URLError, OSError, RuntimeError, ValueError) as e:
        print(f'Could not pair with {server}: {e}')
        return 1
    if not key:
        print('The button wasn\'t pressed in time: run this again, then press it.')
        return 1
    print('Paired. Sending the key to the TV…')
    # The key goes straight into send_key.py's standard input: never printed, never in a file.
    cmd = [sys.executable, os.path.join(HERE, 'send_key.py')] + ([ip] if ip else []) + ['hue_key']
    return subprocess.run(cmd, input=key.encode() + b'\n').returncode


if __name__ == '__main__':
    sys.exit(main())
