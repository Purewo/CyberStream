#!/usr/bin/env python3
"""Gate backend startup on the configured provider's public readiness endpoint."""
import argparse
import json
import sys
import time
from urllib.error import HTTPError, URLError
from urllib.request import ProxyHandler, build_opener


def wait_ready(url, timeout=30, interval=0.5):
    opener = build_opener(ProxyHandler({}))
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        remaining = deadline - time.monotonic()
        try:
            with opener.open(url.rstrip('/') + '/api/public/settings', timeout=max(0.01, min(2, remaining))) as response:
                payload = json.load(response)
                data = payload.get('data') or {}
                if isinstance(data, list):
                    data = {item.get('key'): item.get('value') for item in data if isinstance(item, dict)}
                if response.status == 200 and payload.get('code') == 200 and isinstance(data, dict) and data.get('version'):
                    return str(data['version'])
        except (HTTPError, URLError, OSError, ValueError, TypeError, AttributeError):
            pass
        time.sleep(max(0, min(interval, deadline - time.monotonic())))
    return None


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--url', required=True)
    parser.add_argument('--name', required=True)
    parser.add_argument('--timeout', type=float, default=30)
    args = parser.parse_args()
    if args.timeout <= 0:
        parser.error('--timeout must be positive')
    version = wait_ready(args.url, args.timeout)
    if version is None:
        print(f'{args.name} readiness failed after {args.timeout:g}s', file=sys.stderr)
        return 1
    print(f'{args.name} ready: {version}')
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
