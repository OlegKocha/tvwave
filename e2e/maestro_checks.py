"""Shared guards for destructive Android TV test flows."""
import os
import re
import subprocess
from xml.etree import ElementTree


def emulator(serial=None):
    serial = serial or os.environ.get('TVWAVE_MAESTRO_DEVICE', '')
    if not re.fullmatch(r'emulator-\d+', serial):
        raise SystemExit('Specify an emulator with TVWAVE_MAESTRO_DEVICE or --device')
    expected = os.environ.get('TVWAVE_TEST_AVD')
    if not expected:
        raise SystemExit('Set TVWAVE_TEST_AVD to the disposable AVD name before resetting data')
    name = subprocess.check_output(['adb', '-s', serial, 'emu', 'avd', 'name'],
                                   text=True, timeout=15).splitlines()
    if not name or name[0].strip() != expected:
        raise SystemExit(f'Unexpected emulator on {serial}')
    return serial


def passed(report):
    try:
        cases = list(ElementTree.parse(report).iter('testcase'))
    except (OSError, ElementTree.ParseError):
        return False
    return bool(cases) and all(
        case.get('status', 'SUCCESS').upper() in ('SUCCESS', 'PASSED') and
        all(case.find(tag) is None for tag in ('error', 'failure', 'skipped'))
        for case in cases
    )
