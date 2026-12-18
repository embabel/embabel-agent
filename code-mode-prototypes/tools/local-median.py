"""Run the optional live Action with the two class paths recorded by the local Maven builds."""
import os
from pathlib import Path
import subprocess
import sys
import xml.etree.ElementTree as ET

root = Path(__file__).resolve().parents[1]
provider = root / 'providers' / 'javascript-isolate'


def test_property(module, test, key):
    reports = module / 'target' / 'surefire-reports'
    report, = reports.glob(f'TEST-*.{test}.xml')
    prop = ET.parse(report).find(f".//property[@name='{key}']")
    return prop.attrib['value']


if len(sys.argv) != 2 or not os.getenv('CODE_MODE_AUTHOR'):
    raise SystemExit('Set CODE_MODE_AUTHOR and supply a new output directory')
subprocess.run([
    'java', '--module-path', test_property(provider, 'JavaScriptIsolateTest', 'jdk.module.path'),
    '--add-modules', 'ALL-MODULE-PATH', '--enable-native-access=org.graalvm.truffle',
    f'-Dpolyglot.engine.userResourceCache={provider / "target" / "graal"}',
    '-cp', test_property(root, 'ValueSandboxTest', 'java.class.path'),
    str(root / 'providers' / 'LocalMedianDemo.java'), str(Path(sys.argv[1]).resolve()),
], cwd=root, check=True, timeout=360)
