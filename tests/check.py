"""Offline tests. The plugin and Crucible dependencies are loaded without starting a server."""
from pathlib import Path
import os, subprocess, sys, tempfile, zipfile, shutil, importlib.util

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT))
from build import TARGET, ARTIFACT, CORE_JAR

core = CORE_JAR.resolve(strict=True)
with tempfile.TemporaryDirectory(dir=TARGET) as tmp:
    classes = Path(tmp) / "classes"
    fixture = Path(tmp) / "server"
    fixture.mkdir()
    cp = os.pathsep.join(map(str, (classes, ARTIFACT, core)))
    subprocess.run(["javac", "-encoding", "UTF-8", "-proc:none", "-cp", cp, "-d", str(classes),
                    str(ROOT / "tests/ArchiveTest.java"), str(ROOT / "tests/RegionRace.java"),
                    str(ROOT / "tests/BackupStatusTest.java")], check=True)
    test = ["java", "-Xmx384m", "-Xverify:all", "-cp", cp, "dev.espi.ebackup.ArchiveTest"]
    subprocess.run([*test[:-1], "dev.espi.ebackup.BackupStatusTest"], check=True)
    if "--config" in sys.argv:
        libraries = Path(os.environ["EBACKUP_TEST_LIBRARIES"]).resolve(strict=True)
        jars = [libraries / path for path in (
            "org/yaml/snakeyaml/1.9/snakeyaml-1.9.jar", "commons-lang/commons-lang/2.6/commons-lang-2.6.jar",
            "com/google/guava/guava/20.0/guava-20.0.jar")]
        config_cp = os.pathsep.join([cp] + [str(p.resolve(strict=True)) for p in jars])
        (classes / "config.yml").write_text("wrong-source: true\n", encoding="utf8")
        subprocess.run(["javac", "-proc:none", "-encoding", "UTF-8", "-cp", config_cp, "-d", str(classes),
                        str(ROOT / "tests/BackupConfigTest.java")], check=True)
        subprocess.run(["java", "-Xmx192m", "-Xverify:all", "-cp", config_cp, "dev.espi.ebackup.BackupConfigTest",
                        str(ARTIFACT), str(Path(tmp) / "config-test")], check=True)
    subprocess.run([*test, str(fixture)], check=True)
    race = [*test[:-1], "dev.espi.ebackup.RegionRace"]
    if "--reproduce" in sys.argv:
        from build import ORIGINAL_JAR, digest
        assert digest(ORIGINAL_JAR) == "843cc3acd38181b1ea924326e5a90288f08cf65ab1f2b6095cbfa040f5594495"
        subprocess.run([*race[:-2], cp.replace(str(ARTIFACT), str(ORIGINAL_JAR)),
                        race[-1], str(Path(tmp) / "old"), "old"], check=True)
    subprocess.run([*race, str(Path(tmp) / "new")], check=True)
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
