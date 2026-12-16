"""Optional local integration test using the isolated GTNH fixture and a new loopback-only server."""
from pathlib import Path
import datetime, importlib.util, json, os, re, shutil, subprocess, sys, tempfile, time, zipfile

ROOT = Path(__file__).resolve().parents[1]
SEED = ROOT.parent / "PersonalDimensionProfiler/build/lab"
RESTORE = ROOT.parent / "PersonalDimensionRollback/scripts/rollback.py"
SERVER = Path(r"G:\0---------服务端---------0\MCSS\servers\GTNH-290")
ORIGINAL = SERVER / "plugins/[备份]ebackup-1.3.1.jar"
BUILT = ROOT / "target/eBackup-1.3.1-nut.1.jar"


def write(path, content):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(content, encoding="utf-8")


def setup(base):
    if SEED.resolve() != SEED.absolute() or not (SEED / "Workload.java").is_file():
        raise ValueError("Isolated seed missing")
    lab = base / "server"
    lab.mkdir()
    for name in ("config", "World", "mods", "falsepattern", "libraries"):
        shutil.copytree(SEED / name, lab / name, ignore=shutil.ignore_patterns(
            "NutMSPT.*", "LabFixture.jar", "PersonalDimensionProfiler-*.jar"))
    for pattern in ("Crucible-*-server.jar", "forge-*-universal.jar", "minecraft_server*.jar",
                    "lwjgl3ify-forgePatches.jar", "crucible-java9args.txt", "Crucible.yml",
                    "bukkit.yml", "spigot.yml", "cauldron.yml", "eula.txt"):
        for file in SEED.glob(pattern):
            shutil.copyfile(file, lab / file.name)
    cfg = (SEED / "server.properties").read_text().replace("server-port=35972", "server-port=35973")
    for value in ("server-ip=127.0.0.1", "server-port=35973", "white-list=true", "enable-rcon=false"):
        assert value in cfg.splitlines()
    write(lab / "server.properties", cfg)
    write(lab / "plugins/bStats/config.yml", "enabled: false\n")
    write(lab / "plugins/PluginMetrics/config.yml", "opt-out: true\n")
    # Only use the ignore entries. Never copy credentials, endpoints, or the real destination.
    scope = re.findall(r"^        - '([^']+)'", (SERVER / "plugins/eBackup/config.yml").read_text("utf8"), re.M)
    assert all(re.fullmatch(r"[\w./-]+", n) and ".." not in n and not n.startswith("/") for n in scope)
    config = (ROOT / "src/main/resources/config.yml").read_text("utf8").split("    ignore:")[0]
    config = re.sub(r"^crontask:.*", "crontask: '0 0 0 29 2 *'", config, flags=re.M)
    assert "backup-path: 'plugins/eBackup/backups'" in config and "    enable: false" in config
    write(lab / "plugins/eBackup/config.yml", config + "    ignore:\n" + "".join("        - '%s'\n" % n for n in scope))
    for marker in ["World/buildcraft/zonemap", "World/AE2/spawndata", "nutmspt-web", "World/region", "logs"]:
        write(lab / marker / "must-skip", "excluded")
    for marker in ["World/buildcraft/blueprints", "World/AE2", "World/playerdata", "World/opencomputers", "World/betterquesting"]:
        write(lab / marker / "must-keep", "preserved")
    for i in range(1500):
        write(lab / ("World/opencomputers/测试-%02d/%04d.lua" % (i % 32, i)), "print('small file')\n" * 23)
    write(lab / "plugins/TestPlugin/locked.db", "not empty")
    return lab


def verify(archive, lab, patched):
    spec = importlib.util.spec_from_file_location("rollback", RESTORE)
    rb = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(rb)
    dim = 1100
    dest = archive.parents[4] / ("restored-" + archive.stem)
    dest.mkdir()
    with zipfile.ZipFile(archive) as z:
        names = z.namelist()
        assert z.testzip() is None
        assert len(set(names)) == len(names)
        assert not any(n.endswith("must-skip") for n in names)
        assert sum(n.endswith("must-keep") for n in names) == 5
        assert sum(n.endswith(".lua") and "测试-" in n for n in names) == 1500
        if patched:
            assert all(not n.startswith("/") and "\\" not in n for n in names)
            assert "plugins/TestPlugin/locked.db" not in names
        for n in range(1100, 1116):
            rb.entries(z, n)
    rb.BACKUPS = archive.parent
    assert next(rb.catalog())[1] == archive
    rb.extract(archive, dim, dest, lab / "World" / rb.folder(dim))
    assert rb.identity(dest, dim) == rb.identity(lab / "World" / rb.folder(dim), dim)
    return len(names)


def run(base, lab, jar, label):
    output = base / (label + ".log")
    shutil.copyfile(jar, lab / "plugins/eBackup.jar")
    cmd = ["java", "-XX:ActiveProcessorCount=3", "-Xms512M", "-Xmx2304M",
           "-Dcrucible.skipLibraryVerification=true", "-Duser.language=en", "@crucible-java9args.txt",
           "-jar", next(lab.glob("Crucible-*-server.jar")).name, "nogui"]
    def log():
        return output.read_text("utf8", errors="replace")
    def wait(marker, timeout):
        until = time.monotonic() + timeout
        while time.monotonic() < until:
            if marker in log(): return
            if proc.poll() is not None: break
            time.sleep(.15)
        raise RuntimeError("Missing " + marker + " in " + str(output))
    def command(text):
        proc.stdin.write((text + "\n").encode())
        proc.stdin.flush()
    with output.open("wb") as stream:
        proc = subprocess.Popen(cmd, cwd=lab, stdin=subprocess.PIPE, stdout=stream, stderr=subprocess.STDOUT,
                                creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))
        try:
            wait("Done (", 130)
            wait("Plugin initialized!", 10)
            time.sleep(2)
            command("ebackup reload")
            wait("Reloaded eBackup!", 8)
            if label == "repeat":
                # Fail while a private world is paused, then retry in the same process.
                directory = lab / "plugins/eBackup/backups"
                previous = set(directory.glob("*.zip"))
                probe = lab / "World/PERSONAL_DIM_1100/test-lock.dat"
                write(probe, "fixture")
                lock = exclusive(probe)
                try:
                    command("ebackup backuplocal")
                    wait("Backup failed", 30)
                    wait("Backup failed or already running", 10)
                    assert not list(directory.glob("*.part")) and set(directory.glob("*.zip")) == previous
                    assert "test-lock.dat" in log()
                    print("PASS locked world failed without publishing or pruning", flush=True)
                finally:
                    kernel.CloseHandle(lock)
                    probe.unlink()
            start = time.monotonic()
            command("ebackup backuplocal")
            wait("Local backup complete!", 180)
            seconds = time.monotonic() - start
        finally:
            if proc.poll() is None:
                command("stop")
                try: proc.wait(60)
                except subprocess.TimeoutExpired:
                    proc.terminate()
                    proc.wait()
                    raise
    assert proc.returncode == 0
    archives = sorted((lab / "plugins/eBackup/backups").glob("*.zip"))
    assert archives and not list(archives[-1].parent.glob("*.part"))
    patched = label != "upstream"
    if patched: assert "Worlds saved=" in log() and "skipped=1" in log()
    entries = verify(archives[-1], lab, patched)
    print(label, round(seconds, 2), "s", entries, "entries", flush=True)


if __name__ == "__main__":
    base = Path(tempfile.mkdtemp(prefix="lab-", dir=ROOT / "target"))
    print(base, flush=True)
    lab = setup(base)
    import ctypes
    from ctypes import wintypes
    kernel = ctypes.WinDLL("kernel32", use_last_error=True)
    kernel.CreateFileW.argtypes = [wintypes.LPCWSTR, wintypes.DWORD, wintypes.DWORD, wintypes.LPVOID,
                                   wintypes.DWORD, wintypes.DWORD, wintypes.HANDLE]
    kernel.CreateFileW.restype = wintypes.HANDLE
    kernel.CloseHandle.argtypes = [wintypes.HANDLE]
    def exclusive(path):
        handle = kernel.CreateFileW(str(path), 0x80000000, 0, None, 3, 0, None)
        if handle == wintypes.HANDLE(-1).value: raise ctypes.WinError(ctypes.get_last_error())
        return handle
    handle = exclusive(lab / "plugins/TestPlugin/locked.db")
    try:
        run(base, lab, BUILT, "optimized")
        if "--compare" in sys.argv:
            run(base, lab, ORIGINAL, "upstream")
            run(base, lab, BUILT, "repeat")
            manifests = []
            for path in sorted((lab / "plugins/eBackup/backups").glob("*.zip")):
                with zipfile.ZipFile(path) as z:
                    manifests.append({e.filename for e in z.infolist() if not e.is_dir()})
            assert len(manifests) == 3 and manifests[0] == manifests[1] == manifests[2]
            print("PASS identical file names across three runs")
    finally:
        kernel.CloseHandle(handle)
