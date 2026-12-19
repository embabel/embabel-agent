"""Replay the reviewed fixtures with the current module's Surefire classpath."""
import os
from pathlib import Path
import subprocess
from tempfile import TemporaryDirectory
from xml.etree import ElementTree

source = Path(__file__).resolve().parent
module = source.parents[1]
reports = list((module / "target/surefire-reports").glob("TEST-*JavaInvocationTest.xml"))
if len(reports) != 1:
    raise SystemExit("Run JavaInvocationTest in this checkout before running the comparison.")
props = {p.get("name"): p.get("value") for p in ElementTree.parse(reports[0]).findall(".//property")}
jdk = Path(props["java.home"]) / "bin"
cache = Path(os.environ.get("MAVEN_REPO_LOCAL", Path.home() / ".m2" / "repository"))
extra = [
    cache / "org/springframework/spring-webmvc/7.0.9/spring-webmvc-7.0.9.jar",
    cache / "jakarta/servlet/jakarta.servlet-api/6.1.0/jakarta.servlet-api-6.1.0.jar",
]
for jar in extra:
    if not jar.is_file():
        raise SystemExit(f"Missing local dependency {jar}. Check MAVEN_REPO_LOCAL.")
cp = os.pathsep.join([props["java.class.path"], *map(str, extra)])
cases = {
    "RenewalComparisonProbe": [module / "services/flows/renewals/js"],
    "ProxyComparison": [],
    "ReturnBoundary": [],
    "SqlComparisonProbe": [module / "services/flows"],
    "AboveAverage": [],
}
with TemporaryDirectory() as tmp:
    subprocess.run([jdk / "javac", "-proc:none", "-parameters", "-d", tmp, "-cp", cp,
                    *[source / (n + ".java") for n in cases]], cwd=tmp, check=True, timeout=45)
    for name, args in cases.items():
        subprocess.run([jdk / "java", "-cp", os.pathsep.join([tmp, cp]), name, *args],
                       cwd=tmp, check=True, timeout=90)
