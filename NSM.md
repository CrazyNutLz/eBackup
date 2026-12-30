# eBackup 只读摘要 v1

本分支从 1.3.1-nut.3 派生，标识为 `1.3.1-nut.4-nsm.1`，仅供隔离联调。插件位于 `plugins`，无需安装桥接即可单独备份。回退须等备份与上传结束，正常停服后换回原 nut.3，保留原有配置和归档。不要同时放置两版。

每次查询从 Bukkit 插件管理器重新取得已启用的 eBackup 实例，在主线程调用其公开无参实例方法 `String nutSnapshotV1()`。不得缓存停用实例。返回 JSON 字符串，根字段为 `v=1`、`source=backup`、`version`、`sampledAtMs`。时间采用 Unix 毫秒。超过 3 秒的结果失效，插件停用、缺失、无方法、超时均视为未知。

- `phase` 可能为 idle、preparing、copying、restoring、uploading、failed 或 stopping。排队中的手动本地备份也属于 preparing。实际开始后才有 `startedAtMs`。
- `savingPaused` 表示插件持有待恢复的自动保存状态。restoring 期间、上传排队、上传执行中及无法查询时都不能假定空闲。
- `uploadQueued` 和 `uploadActive` 独立计数，可同时为真。提交和执行之间的交接以同一次原子更新计入。被调度器丢弃且没有回调的任务可能保留忙碌提示，应结合运行记录复核。
- `lastResult` 和 `lastResultAtMs` 只指最近一次实际开始的本地流程，允许为 ok 或 failed。即使为 ok，也须另查跳过文件、覆盖、外部依赖、上传和试恢复。

查询不读文件、不请求外部接口、不发起备份。没有维护锁，空闲也不能保证下一刻不会开始备份。观测不更改既有准入、自动保存恢复、归档或保留规则。隔离测试覆盖入队、并发工作者、提交异常、取消、文件损坏和重试。与 [Crucible Nut](https://github.com/CrazyNutLz/Crucible/blob/nsm/readonly-v1/nut/NSM.md) 联测时，合成世界本地归档跳过零项。独立复核 1,045 个 ZIP 条目、36 个区域、2,842 个区块和 109 个新旧世界元数据文件。真实远端上传和生产存档恢复不在本次范围内。
