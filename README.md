# eBackup for Crucible

[1.3.1-nut.4-nsm.1 只读摘要与隔离验证](NSM.md) · 本分支是联调版本，以下为原 nut.3 基线。

GTNH 1.7.10 / Crucible Nut d88cd04 本地优化版 1.3.1-nut.3。见[部署与验证](部署与验证.md)。

This unofficial fork of [EspiDev/eBackup](https://github.com/EspiDev/eBackup/tree/6f4beab) targets servers with nested dimensions and many small files. It keeps the original plugin name, commands, configuration keys, and ZIP layout.

- Compile exclusions once per run and skip entire directory trees.
- Save nested worlds before archiving their parent. Bukkit world operations run on the server thread and compression runs on a worker.
- Wait on the worker for Hodgepodge 2.7.221 to finish writing world metadata. Ignore recognized NBT rotation files and retry transient read conflicts before starting a ZIP entry.
- Require the Crucible Nut chunk writer probe. Compare two reads of each Anvil region and validate sector ranges, compressed NBT and chunk coordinates before archiving.
- Verify entry lengths and CRCs in the closed ZIP. Publish a completed ZIP before rotating old backups. Check the log for skipped files and per-directory timings.

## Build and test

Use Python 3.11 and JDK 21. The local build reuses dependencies from the original [eBackup 1.3.1](https://www.spigotmc.org/resources/69917/) JAR and compiles the plugin for Java 8. Supply both JARs locally.

```powershell
$env:EBACKUP_ORIGINAL = 'D:\deps\ebackup-1.3.1.jar'
$env:EBACKUP_CORE = 'D:\deps\Crucible-1.7.10-nut-1.3.0-rc.1-d88cd04-server.jar'
python -B -X utf8 build.py
python -B -X utf8 tests/check.py
```

The output is `target/eBackup-1.3.1-nut.3.jar`. The optional large archive and integration tests need separate local fixtures. Replace the old JAR while the server is stopped. Keep only one copy in the plugins folder.

Tests covered local backups on an isolated server. FTP/SFTP was not tested. Online backups capture different worlds at different times. Verify a restore before relying on an archive.

This plugin is licensed under the **GPLv3**, as is required by Bukkit plugins.
