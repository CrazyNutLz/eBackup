# eBackup 1.3.1-nut.2

基于 [EspiDev/eBackup 6f4beab](https://github.com/EspiDev/eBackup/tree/6f4beab)。原版 1.3.1 没有对应 Git 标签。选择的提交与本服原版 JAR 中的 Maven 依赖清单及默认配置一致，保留原版依赖和现有配置格式。

## nut.2 修复异步存档与备份冲突

- 在每次 Bukkit 世界保存返回后，由备份工作线程等待 Hodgepodge 完成写入。每 10 毫秒检查一次，单次最多等待 30 秒。等待期间不持锁休眠，不在游戏主线程等待，也不调用全服 flush。
- 适配 Hodgepodge 2.7.221。在 pendingData 的锁内只读检查 queued、pendingData 和 failedData。任务出队后可能仍在写盘，因此三个状态都要核对。发现写入失败、超时或已找到的类字段不兼容时，终止本次备份。找不到该类时走无 Hodgepodge 的兼容流程。升级整合包后请重新验证。
- 跳过已识别的 NBT 轮换临时文件，例如 `.level.dat-old-2959510409066241391.tmp`。保留 level.dat 和 level.dat_old，不全局排除 .tmp。
- 真实世界文件打开或首次读取失败，按 25、50、100、200 毫秒在工作线程重试。超过次数或 ZIP 条目写入后中途读取失败时终止，避免发布残缺备份。不会因此清理上一份成功的 ZIP。
- 此处等待的是 Hodgepodge 世界数据写入队列，不保证其他模组或区块后台写入全部完成。在线备份仍然是逐世界保存。

## 继承自 nut.1 的改动

- 每轮将排除目录规范化后装入集合。遍历遇到排除目录就跳过整个子树。每个目录只访问一次，复用 64 KiB 读缓冲和 256 KiB 输出缓冲。日志输出实际文件数、字节数、跳过数、主要目录耗时和整轮耗时。
- 先处理嵌套的私人维度，再处理主世界，避免主世界先把尚未执行本轮保存的子维度打包。世界保存和自动保存开关在主线程执行，后台等待任务完成、读文件及压缩。保持此前的自动保存状态。备份期间禁止并发备份和配置重载。
- 使用同目录临时文件，关闭 ZIP 并检查中央目录条目数后再发布。发布成功后才按现有日期格式清理过期备份。同名 ZIP 不覆盖。手动备份失败不再报告成功。停服中断或世界被切换时检查控制台，不要将未完成的 .part 当成备份。
- 世界文件不可读、读取中断或压缩写入失败时整轮失败。插件等非世界文件在打开或首次读取时无法访问会警告并跳过，避免写出误导性的空文件。出现 skipped 时检查相应警告，尤其是单独需要一致性备份的数据库。
- 保留 ZIP 文件名、世界前缀、Cron 表达式、压缩等级和保留份数的配置方式。没有把备份改成增量格式。生产环境关闭远程上传，本次只验证本地 ZIP。

## 构建和测试

使用 Python 3.11、JDK 21，在仓库根目录执行下列命令。插件源码按 Java 8 字节码编译，测试使用 JDK 21。

```powershell
$env:EBACKUP_ORIGINAL = 'D:\deps\ebackup-1.3.1.jar'
$env:EBACKUP_CORE = 'D:\deps\Crucible-1.7.10-staging-cd1de3d-dev-283-server.jar'
python -B -X utf8 build.py
python -B -X utf8 tests/check.py

# 下列扩展测试需准备额外的本地测试资料
$env:EBACKUP_SERVER = 'D:\servers\GTNH'
python -B -X utf8 tests/check.py --large
python -B -X utf8 tests/lab.py --compare
# 另开一轮，使用实际的 Crucible Nut 核心、Hodgepodge 和隔离世界
$env:EBACKUP_HODGE = Join-Path $env:EBACKUP_SERVER 'mods/hodgepodge-2.7.221.jar'
python -B -X utf8 tests/lab.py --hodge
```

构建脚本只读原始 eBackup 及 Crucible JAR。运行时可用 `--original` 和 `--core` 指向本机其他位置的相同构建。输出在 `target/eBackup-1.3.1-nut.2.jar`。依赖从原版 1.3.1 包中复用，插件 Java 类从源码重新编译。后续替换正式插件时保留原版 JAR，供回退和重新构建使用。

普通测试覆盖嵌套、排除、空文件、中文路径、失败中断、同名冲突和轮换。大文件数测试使用系统临时目录。两项扩展测试依赖相邻的 PersonalDimensionProfiler 隔离测试资料和 PersonalDimensionRollback 的回档脚本。隔离服测试读取正式配置的排除项，使用独立备份目录与测试世界，监听 127.0.0.1:35973。测试资料和构建产物不进 Git。

## 2026-12-16 nut.2 隔离验证

待部署的 JAR SHA-256 为 `843CC3ACD38181B1EA924326E5A90288F08CF65AB1F2B6095CBFA040F5594495`。仅本地测试，未部署。

同一版 Crucible Nut 1.0.0 核心和 Hodgepodge 2.7.221，实际启用 threadedWorldDataSaving。对照归档内的 NBT LastPlayed 与本轮发起时间。

| 版本 | 本轮更新的 level.dat | 混入的轮换临时文件 |
| --- | ---: | ---: |
| nut.1 | 0 / 17 | 17 |
| nut.2 | 17 / 17 | 0 |

- 旧版的对照轮次显示成功，却读到了上一轮的元数据。新版核对了 17 份新元数据和 17 份可解压的旧元数据。ZIP 全量 CRC、16 个私人维度的回档识别和 1100 实际提取及身份校验通过。
- Windows 持续锁定测试世界文件，任务按预期失败且未发布 ZIP。解除持久锁后在同一进程重试，短时锁在重试中释放，归档包含完整文件。测试故意锁定非世界插件数据库，出现 skipped=1 属于预期。
- 无 Hodgepodge 的隔离服、超时及中断测试、66011 个文件的 ZIP64 回档验证通过。尚未覆盖正式服全部维度的并发负载。

本机对照日志位于 `target/lab-8n8d0qwq/optimized.log`，最终复测位于 `target/lab-bae2a6iw/optimized.log`。复测时故意锁定同名轮换文件，rotationTemps=1，短时锁触发 worldReadRetries=3。17 个世界的工作线程等待写盘共 178 毫秒。

## 2026-12-16 nut.1 历史隔离验证

历史 nut.1 构建的 SHA-256 为 `58F38CCED0FB0350BB4432F9A483BE852D56B024536AC4B978E045E58380DA8E`，与测试服加载的 JAR 一致。正式服插件、配置和备份目录均未替换。

Windows、GraalVM 21、Crucible dev-283。回环测试服沿用正式服的 36 条排除规则，使用合成世界和独立的本地备份目录，禁用远程上传。三轮实际执行 backuplocal，按从发出命令到读取完成日志的时间计，轮询间隔 150 毫秒。

| 运行顺序 | 用时 | ZIP 文件数 |
| --- | ---: | ---: |
| 优化版 | 1.66 秒 | 1713 |
| 正式服原版 1.3.1 | 24.72 秒 | 1713 |
| 优化版，故障解除后重试 | 1.81 秒 | 1713 |

- 合成负载包括 1500 个小文件，优化版实际保存 17 个世界。三次文件名集合一致，所有 ZIP 通过 CRC。对 16 个私人维度逐一检查回档脚本能否识别，在临时目录实际提取 1100 并核对 UID。各次世界存档会变化，不要求文件内容逐字节相同。
- 故意锁住插件测试文件时记录 skipped=1。另锁住一个世界文件，任务失败且未发布 ZIP、未清理任何已有备份。解锁后同一进程重试成功。该次错误是测试预期。
- 另外测试 66000 个小文件加测试维度，共 66011 个文件，ZIP64 全量 CRC 与回档提取校验通过。没有测试单个超过 4 GiB 的归档条目或整服同等规模的在线负载。
- 本次测试日志在本机 `target/lab-hg6zc93i/`。以上结果仅说明测试环境和指定负载下的表现，不能直接换算正式服备份用时。
