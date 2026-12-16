"""Offline tests. The plugin and Crucible dependencies are loaded without starting a server."""
from pathlib import Path
import os, subprocess, sys, tempfile, zipfile, shutil, importlib.util

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT))
from build import TARGET, ARTIFACT, SERVER

core = next(SERVER.glob("Crucible-*-server.jar"))
with tempfile.TemporaryDirectory(dir=TARGET) as tmp:
    classes = Path(tmp) / "classes"
    fixture = Path(tmp) / "server"
    fixture.mkdir()
    cp = os.pathsep.join(map(str, (classes, ARTIFACT, core)))
    subprocess.run(["javac", "-encoding", "UTF-8", "-proc:none", "-cp", cp, "-d", str(classes),
                    str(ROOT / "tests/ArchiveTest.java")], check=True)
    test = ["java", "-Xmx384m", "-Xverify:all", "-cp", cp, "dev.espi.ebackup.ArchiveTest"]
    subprocess.run([*test, str(fixture)], check=True)
    if "--large" in sys.argv:
        seed = ROOT.parent / "PersonalDimensionProfiler/build/lab/World/PERSONAL_DIM_1100"
        spec = importlib.util.spec_from_file_location("rollback", ROOT.parent / "PersonalDimensionRollback/scripts/rollback.py")
        rb = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(rb)
        with tempfile.TemporaryDirectory(prefix="ebackup-zip64-") as work:
            root = Path(work)
            dimension = root / "World" / seed.name
            shutil.copytree(seed, dimension)
            for i in range(66):
                group = root / "World/opencomputers" / str(i)
                group.mkdir(parents=True)
                for j in range(1000):
                    (group / f"{j}.lua").write_bytes(b"return true\n")
            print("Created 66000 test files", flush=True)
            subprocess.run([*test, str(root), "zip64"], check=True)
            rb.BACKUPS = root / "out"
            archive = next(rb.catalog())[1]
            with zipfile.ZipFile(archive) as z:
                assert sum(n.endswith(".lua") for n in z.namelist()) == 66000
                assert z.testzip() is None
            dest = root / "restored"
            dest.mkdir()
            rb.extract(archive, 1100, dest, dimension)
            assert rb.identity(dest, 1100) == rb.identity(dimension, 1100)
            print("PASS ZIP64 + rollback")
