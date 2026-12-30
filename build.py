"""Build from local Crucible and original 1.3.1 dependencies. Never installs the result."""
import argparse
import hashlib
import os
from pathlib import Path
import subprocess
import tempfile
import zipfile
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parent
SERVER = Path(os.environ.get("EBACKUP_SERVER", ROOT / "local-server"))
ORIGINAL_JAR = Path(os.environ.get("EBACKUP_ORIGINAL", SERVER / "plugins/ebackup-1.3.1.jar"))
CORE_JAR = Path(os.environ.get("EBACKUP_CORE", SERVER / "Crucible-1.7.10-staging-cd1de3d-dev-283-server.jar"))
ORIGINAL = "77d4739d0e41fbe1c86b2638383ad07377226558401fd8b48d0cdbb7c493a9ab"
VERSION = ET.parse(ROOT / "pom.xml").findtext("{*}version")
TARGET = ROOT / "target"
ARTIFACT = TARGET / ("eBackup-" + VERSION + ".jar")
PACKAGE = "dev/espi/ebackup/"


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def build(original, core):
    status = (ROOT / "src/main/java/dev/espi/ebackup/BackupStatus.java").read_text("utf-8")
    if f'private static final String VERSION = "{VERSION}";' not in status:
        raise ValueError("Snapshot and plugin versions differ")
    if digest(original) not in (ORIGINAL, "843cc3acd38181b1ea924326e5a90288f08cf65ab1f2b6095cbfa040f5594495"):
        raise ValueError("Expected the original 1.3.1 or verified nut.2 dependency JAR")
    TARGET.mkdir(exist_ok=True)
    with tempfile.TemporaryDirectory(dir=TARGET) as tmp:
        work = Path(tmp)
        classes = work / "classes"
        classes.mkdir()
        sources = []
        for source in (ROOT / "src/main/java").rglob("*.java"):
            # The distributed dependency is already relocated by Maven Shade.
            copy = work / source.name
            text = source.read_text(encoding="utf-8").replace(
                "import org.bstats.bukkit.Metrics;", "import dev.espi.ebackup.bukkit.Metrics;")
            copy.write_text(text, encoding="utf-8")
            sources.append(str(copy))
        subprocess.run(["javac", "--release", "8", "-Xlint:-options", "-encoding", "UTF-8", "-proc:none",
                        "-cp", os.pathsep.join(map(str, (core, original))), "-d", str(classes), *sources], check=True)
        built = work / "plugin.jar"
        with zipfile.ZipFile(original) as base, zipfile.ZipFile(built, "w", zipfile.ZIP_DEFLATED) as out:
            for info in base.infolist():
                name = info.filename
                if name in ("plugin.yml", "config.yml", "META-INF/eBackup-LICENSE") or name.startswith("META-INF/maven/net.espi.ebackup/"):
                    continue
                if name.startswith(PACKAGE) and not name.startswith(PACKAGE + "bukkit/"):
                    continue
                out.writestr(info, base.read(info))
            for file in sorted(classes.rglob("*.class")):
                out.write(file, file.relative_to(classes).as_posix())
            resources = ROOT / "src/main/resources"
            out.writestr("plugin.yml", (resources / "plugin.yml").read_text(encoding="utf-8").replace(
                "$"+"{version}", VERSION))
            out.write(resources / "config.yml", "config.yml")
            out.write(ROOT / "LICENSE", "META-INF/eBackup-LICENSE")
            out.write(ROOT / "pom.xml", "META-INF/maven/net.espi.ebackup/ebackup/pom.xml")
        with zipfile.ZipFile(built) as check:
            if check.testzip() or len(check.namelist()) != len(set(check.namelist())):
                raise ValueError("Invalid JAR")
            if VERSION.encode() not in check.read("plugin.yml") or base_config(original) != check.read("config.yml").replace(b"\r\n", b"\n").strip():
                raise ValueError("Version or default config mismatch")
        built.replace(ARTIFACT)
    print(ARTIFACT, digest(ARTIFACT))


def base_config(original):
    with zipfile.ZipFile(original) as base:
        return base.read("config.yml").replace(b"\r\n", b"\n").strip()


if __name__ == "__main__":
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument("--original", type=Path, default=ORIGINAL_JAR)
    cli.add_argument("--core", type=Path, default=CORE_JAR)
    args = cli.parse_args()
    build(args.original.resolve(strict=True), args.core.resolve(strict=True))
