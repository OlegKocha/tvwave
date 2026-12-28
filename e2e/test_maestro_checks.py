import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch

from maestro_checks import emulator, passed


class MaestroChecksTest(unittest.TestCase):
    def test_requires_executed_successful_cases(self):
        with tempfile.TemporaryDirectory() as folder:
            report = Path(folder) / "result.xml"
            self.assertFalse(passed(report))
            for body in ["", "<testcase>", '<testcase status="FAILED"/>', '<testcase><skipped/></testcase>',
                         '<testcase/><testcase><failure/></testcase>', '<testcase><error/></testcase>']:
                report.write_text("<testsuite>" + body + "</testsuite>")
                self.assertFalse(passed(report))
            report.write_text('<testsuites><testsuite><testcase status="SUCCESS"/></testsuite></testsuites>')
            self.assertTrue(passed(report))

    @patch.dict(os.environ, {"TVWAVE_TEST_AVD": "disposable"})
    @patch("maestro_checks.subprocess.check_output")
    def test_refuses_physical_and_unexpected_devices(self, adb):
        with self.assertRaises(SystemExit):
            emulator("192.0.2.1:1234")
        adb.assert_not_called()
        adb.return_value = "other\\nOK"
        with self.assertRaises(SystemExit):
            emulator("emulator-5556")
        adb.return_value = "disposable\r\nOK"
        self.assertEqual("emulator-5556", emulator("emulator-5556"))

    def test_rejects_empty_or_unknown_selections_before_device_access(self):
        with tempfile.TemporaryDirectory() as folder:
            for script, option, bad in [
                ("run_extended_tests.py", "--flow", "diagnostcs"),
                ("run_emulator_tests.py", "--flow", "seach"),
                ("run_full_maestro.py", "--groups", ""),
                ("run_full_maestro.py", "--groups", "core,missing"),
            ]:
                result = subprocess.run([sys.executable, "-B", Path(__file__).with_name(script),
                                         "--output", folder, option, bad], capture_output=True,
                                        env={**os.environ, "TVWAVE_MAESTRO_DEVICE": ""})
                self.assertEqual(2, result.returncode, result.stderr)
