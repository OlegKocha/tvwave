"""Place a fixture in the test picker. The target app can access it only via a URI grant."""
import re
import subprocess

def stage_document(adb, name, payload):
    if not re.fullmatch(r'[\w-]+\.(m3u8|tvwb|tvwavebackup)', name):
        raise ValueError('Invalid fixture name')
    command = [*adb, 'shell', '-T', 'run-as', 'tv.tvwave.app.debug.test']
    subprocess.run([*command, 'mkdir', '-p', 'files/documents'], check=True)
    subprocess.run([*command, 'tee', 'files/documents/' + name], input=payload,
                   stdout=subprocess.DEVNULL, check=True)
