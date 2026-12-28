#!/usr/bin/env python3
"""Sequential regression groups. Set TVWAVE_TEST_AVD to the disposable AVD name."""
import argparse
import json
import os
from pathlib import Path
import subprocess
import sys
from maestro_checks import emulator, passed

# Script, options, expected JUnit reports. new-features runs AndroidJUnitRunner.
groups = {
    'extended': ('extended_tests', [], 'channels diagnostics epg-mapping export-before-restore files playlists restore search-delete settings'),
    'core': ('emulator_tests', ['--mode','maestro'], 'appearance backup-export epg-edit-cancel epg-interval epg-roundtrip import-playlist import-playlist-direct player recent-channels reminder-settings search'),
    'programmes': ('programme_tests', [], 'browser-100 details-100 details-130 details-60 hud-100 hud-130 hud-60 time-navigation-100'),
    'network': ('network_tests', [], 'epg-receive phone-background phone-background-open phone-cancel phone-cancel-open phone-epg-open phone-expired phone-open phone-renew phone-renew-open phone-return phone-settings-open phone-welcome-open playlist-receive recovery-denied recovery-disconnect recovery-exhausted recovery-fail2 recovery-manual settings-receive welcome-receive'),
    'epg-management': ('epg_management_tests', [], 'assignment export merged-guide progress refresh-one reorder reorder-ten restore-empty restore-use'),
    'playlist-refresh': ('playlist_refresh_tests', [], 'automatic epg-all epg-one file http-error invalid-content manual retry'),
    'remote-reliability': ('remote_reliability', ['--full-suite'], 'burst-0-down burst-0-up burst-1-down burst-1-up burst-2-down burst-2-up keyboard open update wake-focus'),
    'menu-rail': ('menu_rail_tests', [], 'menu-100 menu-130 menu-60'),
    'channel-logos': ('logo_tests', [], 'logos'),
    'new-features': ('new_feature_tests', [], ''),
    'file-access': ('file_access_tests', [], 'export owned-restore privacy protected restore'),
}

parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument('--output', type=Path, required=True)
parser.add_argument('--device', help='Disposable emulator serial')
parser.add_argument('--groups', help='Comma-separated groups to rerun')
args = parser.parse_args()
selected = list(groups) if args.groups is None else [x.strip() for x in args.groups.split(',')]
if set(selected) - groups.keys() or len(set(selected)) != len(selected):
    parser.error('Select distinct groups from ' + ', '.join(groups))
device = emulator(args.device)
env = dict(os.environ, TVWAVE_MAESTRO_DEVICE=device)
out = args.output.resolve()
out.mkdir(parents=True, exist_ok=True)
results = []
for name in selected:
    script, options, reports = groups[name]
    folder = out / name
    expected = [folder / (stem + '.xml') for stem in reports.split()]
    for path in expected:
        path.unlink(missing_ok=True)
    if name == 'file-access':
        options = ['--device', device]
    cmd = [sys.executable, str(Path(__file__).with_name('run_' + script + '.py')), '--output', str(folder), *options]
    print(name, 'START', flush=True)
    with (out / (name + '.log')).open('w') as log:
        try:
            code = subprocess.run(cmd, env=env, stdout=log, stderr=subprocess.STDOUT, timeout=3600).returncode
        except subprocess.TimeoutExpired:
            code = 124
    failed = [p.stem for p in expected if not passed(p)]
    success = code == 0 and not failed
    results.append(dict(group=name, passed=success, code=code, missing_or_failed=failed))
    (out / 'groups.json').write_text(json.dumps(results, indent=2))
    print(name, success, failed, flush=True)
sys.exit(0 if results and all(r['passed'] for r in results) else 1)
