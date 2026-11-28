#!/usr/bin/env python3
"""Optional operator tool for changing hosts/port/issuer after first launch.
Caddy is bundled with the manager; this script never installs/downloads it.
"""
import argparse
import ipaddress
import json
from pathlib import Path
import re

parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument('--data-root', type=Path, required=True)
parser.add_argument('--hosts', nargs='+', required=True)
parser.add_argument('--https-port', type=int, default=443)
parser.add_argument('--internal', action='store_true', help='Use the local CA rather than public certificate automation')
args = parser.parse_args()
if not 1 <= args.https_port <= 65535:
    parser.error('HTTPS port must be 1..65535')
for host in args.hosts:
    try:
        ipaddress.ip_address(host)
    except ValueError:
        if len(host) > 253 or not all(re.fullmatch(r'[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?', label) for label in host.split('.')):
            parser.error('Invalid host name (use a domain/IP, not a URL)')
path = args.data_root.expanduser().resolve()/'config/gateway.json'
if not path.is_file():
    parser.error('Launch the installed Server Manager once to initialize its bundled Caddy.')
config = json.loads(path.read_text(encoding='utf-8'))
config.update(hosts=args.hosts, httpsPort=args.https_port, internalTls=args.internal, autoHosts=False)
temporary = path.with_suffix('.json.tmp')
temporary.write_text(json.dumps(config, indent=2)+'\n', encoding='utf-8')
temporary.replace(path)
print('Gateway settings saved. Restart KNU from Server Manager.')
