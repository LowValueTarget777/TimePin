# 实例自动备份

在「服务器后台 → 实例设置 → 自动备份计划」选择「每天备份」，填写执行时间、时区和保留份数，点击「保存备份计划」。新实例和旧库升级后默认关闭，初始设置为上海时间每天 02:30，保留 7 份。关闭后不再执行或清理，现有备份仍可使用。

在计划卡片查看下次执行时间、上次尝试、执行结果和最近成功的文件。右上角「刷新」读取最新情况。下方「数据库备份」按时间列出已登记的手动和自动备份，仍可手动创建。

## 从 CLI 维护

使用独立的后台账号登录 `timepinctl admin.login`。以下示例在该实例的后台会话下运行。

```sh
timepinctl instance.backupSchedule
echo '{"operationId":"nightly-001","enabled":true,"time":"02:30","timeZone":"Asia/Shanghai","retention":7}' | timepinctl instance.backupScheduleSave
timepinctl instance.backups
echo '{"operationId":"nightly-002","enabled":false,"time":"02:30","timeZone":"Asia/Shanghai","retention":7}' | timepinctl instance.backupScheduleSave
```

每次更改使用新编号。通信中断时重发同一编号和原参数可取得原回执，当前状态另查 `instance.backupSchedule`。备份正在进行时保存可能返回 409，稍后重试。管理 MCP 的工具名为 `instance_backupSchedule` 和 `instance_backupScheduleSave`。HTTP 使用独立后台会话向 `POST /api/v1/admin/manage` 提交相同 JSON，并加上 `op` 字段。个人账号、日历令牌和成员 MCP 没有后台权限。

## 时间、保留与恢复

- 时间采用 24 小时制和 IANA 时区。夏令时跳过的时刻向后顺延，秋季同一时间只执行一次。关机期间错过多个时段，重启后只补一次。计划关闭时调度器等待设置变化，不定时查询数据库。
- 备份写入数据库旁的私有 `backups` 目录，容器内默认为 `/data/backups/`。快照经过 SQLite 完整性检查才登记。最新自动备份登记成功后，才按保留份数清理本实例登记的旧自动备份。手动快照、升级前的文件和未登记的副本不参与轮换。减少保留份数会在下次自动备份时生效。
- 失败时检查「执行结果」、服务日志、磁盘空间和目录写权限。服务间隔 15 分钟重试。若已校验的文件在登记前遇到进程退出，重试核对完整性和所属计划后继续登记。备份过程中仍可用日历，手动与自动备份串行执行。
- 文件含账号、会话和日历数据。限制目录访问，并另存异机副本与部署配置。后台只列元数据，不提供数据库下载。按[备份与恢复步骤](../README.md#备份升级与恢复)将快照复制到独立目录，切换前执行 `-reset-sync`。快照也包含备份计划，恢复测试请使用独立目录，注意避免与原实例共享备份目录。

## 回归验证

从仓库根运行 `go test -count=1 -run 'TestScheduledBackup|TestConsoleOperations|TestConsoleLAN|TestInstanceAdministration' ./internal/server`。覆盖权限、参数、幂等回执、旧库迁移、时区换日、失败重试、重启补跑和只清理自动备份。在隔离实例用浏览器把执行时间设到下一分钟，刷新核对成功文件和手动备份，关闭计划后重载检查状态。
