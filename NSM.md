# eBackup 只读摘要 v1

本分支从 1.3.1-nut.3 派生，当前标识为 `1.3.1-nut.4-nsm.3`，仅供隔离联调。插件位于 `plugins`，无需安装桥接即可单独备份。回退须等备份与上传结束，正常停服后换回原 nut.3，保留原有配置和归档。不要同时放置两版。

## 首次初始化和重载

混合端的上级类加载器可能先找到其他 MOD 根目录的同名 config.yml。旧版在空数据目录拿到了无关配置，缺少备份路径，启用异常后仍被 Bukkit 标为可用。本分支首次运行时从自身插件 JAR 提取默认文件，校验后再发布。已有文件不覆盖，重载时缺文件也不新建。配置解析及资源读取只在启用和重载时进行。

配置须有非空的 crontask、backup-path、backup-format、backup-date-format，整数 max-backups 及列表 backup.ignore。不能确定实际排除范围或保留规则时由管理员核对原配置。不要用默认文件直接覆盖自定义备份策略。若原文件仅有其他 MOD 的字段，请在离线核对原配置来源和内容后再安排修复。备份目录的父级须存在。

首次初始化失败会禁用插件，未完成初始化时读数为 null，命令和备份准入均关闭。配置重载失败保留原有效设置。不会输出 YAML 内容。重载复用定时回调，同一份新计划仅在校验通过后生效。

nsm.2 在精简配置中会把未写出的布尔选项读成 false，这会造成插件目录或插件包漏备。nsm.3 按打包文件为 `backup.pluginjars`、`backup.pluginconfs`、`only-backup-if-players-were-on` 提供 true 缺省值。管理员明确填写的 false 继续优先，错误类型拒绝，磁盘文件不补写。定时计划和玩家条件使用同一把短锁检查，实际归档、等待主线程和网络操作都在锁外。

离线配置回归使用现有测试入口 `tests/check.py --config --reproduce`，另以 EBACKUP_TEST_LIBRARIES 指向独立开发套件的 libraries。包含父加载器同名资源、正常首次生成、保留自定义路径及保留数、错误文件不覆盖、重载缺失和无效 JAR。原版分支 `nsm/readonly-v1` 保留作对照。

## 读取语义

这一版已在空白合成世界验证首次创建配置、拒绝无效计划、重载精简配置、按玩家条件跳过、备份去重、手动本地归档、保存暂停与恢复、正常退出。检查 ZIP 中的插件 JAR 和精简配置与测试输入逐字节相同，区域内压缩流、区块坐标及 NBT 均通过。测试有一个跳过项，属于 WorldEdit 的日志锁文件。本地 ok 不能代替跳过项检查。旧版结果为下方最初的只读接口基线，不能用于推断本版没有跳过项。未验证管理器直接托管或生产环境。

每次查询从 Bukkit 插件管理器重新取得已启用的 eBackup 实例，在主线程调用其公开无参实例方法 `String nutSnapshotV1()`。不得缓存停用实例。返回 JSON 字符串，根字段为 `v=1`、`source=backup`、`version`、`sampledAtMs`。时间采用 Unix 毫秒。超过 3 秒的结果失效，插件停用、缺失、无方法、超时均视为未知。

- `phase` 可能为 idle、preparing、copying、restoring、uploading、failed 或 stopping。排队中的手动本地备份也属于 preparing。实际开始后才有 `startedAtMs`。
- `savingPaused` 表示插件持有待恢复的自动保存状态。restoring 期间、上传排队、上传执行中及无法查询时都不能假定空闲。
- `uploadQueued` 和 `uploadActive` 独立计数，可同时为真。提交和执行之间的交接以同一次原子更新计入。被调度器丢弃且没有回调的任务可能保留忙碌提示，应结合运行记录复核。
- `lastResult` 和 `lastResultAtMs` 只指最近一次实际开始的本地流程，允许为 ok 或 failed。即使为 ok，也须另查跳过文件、覆盖、外部依赖、上传和试恢复。

查询不读文件、不请求外部接口、不发起备份。没有维护锁，空闲也不能保证下一刻不会开始备份。观测不更改既有准入、自动保存恢复、归档或保留规则。隔离测试覆盖入队、并发工作者、提交异常、取消、文件损坏和重试。与 [Crucible Nut](https://github.com/CrazyNutLz/Crucible/blob/nsm/readonly-v1/nut/NSM.md) 联测时，合成世界本地归档跳过零项。独立复核 1,045 个 ZIP 条目、36 个区域、2,842 个区块和 109 个新旧世界元数据文件。真实远端上传和生产存档恢复不在本次范围内。
