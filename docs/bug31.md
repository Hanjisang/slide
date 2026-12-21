# BUG-31 旧存储配置阻止启动 · dev

基线 f4f9dc2000ea46adef5feb51b40827a1eb37eead。应用提交 81846e28e7255ed951b92ef98e13726669de6be8。**隔离环境 A/B/C 通过，生产恢复待验证，AT-01 BLOCKED。**

## 原因及边界

ce9c29d 的 DemoDataInitializer 第 44–48、77–84 行会创建 S3 HOT、ARCHIVE、BACKUP 并补切片目标。旧库初始化脚本未发现自动插入策略，ArchiveController、BackupController 提供创建入口。不能由异常推断现场策略是谁创建的。原 StorageReferences 在文件或启用策略任一命中时抛同一异常。合成库只有策略时已复现 target 1。生产库尚未取得只读连接，不能由测试库结果判断现场不存在文件。

ProductionInitialization 保留默认 FILE 初始化，存在旧 S3 时正常启动不再擅自绑定无目标切片。StorageReferences 在可串行化事务中先检查全部旧目标，包括切片、归档、软删除、资产版本、任务两端及归属不明记录。任一命中即阻断。无引用时按类别替换策略，保留启停状态，拒绝备份源与目的重合。停用旧目标、保留原配置并写入 SYSTEM 审计，不接触对象。两套 Compose 显式关闭旧协议读取。schema.sql 和 00-init.sql 没有旧存储或策略种子，无需清库或更改建表方式。

## 生产现场处置说明

本次未连接或操作生产。以下仅供获授权运维在变更窗口执行。使用已部署的 Compose 文件和原项目名，禁止用验收 Compose 指向生产。先核对数据库、项目、机构和卷，停止所有业务写入，保存库快照、原密钥、配置和卷，确认可回退。不要删除任何卷、对象、账户或策略。

1. 用只读连接在 medical_report 执行 [检查 SQL](../deploy/mysql/bug31-inspect.sql)。仅需返回目标 ID、类型、类别、挂载别名、引用计数和策略 ID。任何文件、版本、任务或归属不明记录均应停下核查。不要开启旧协议读取来绕开检查。
2. 已有 V0.5 镜像且业务表全空时，可由运维使用 [离线修复 SQL](../deploy/mysql/bug31-empty-only.sql)，无需替换镜像。仅适用于 MySQL 8.4、InnoDB、已存在启用 FILE HOT/LEGACY、ARCHIVE/ARCHIVE、BACKUP/BACKUP 的库。先确认目标和物理卷对应。多目标时核对脚本选取的 ID。默认不改业务数据。要求 empty_and_configured=1。若为 0，请停止，不要移除保护条件。
3. 获得生产变更批准后，使用独立 mysql 批处理会话，将下方 SET 行放在离线 SQL 前一并执行，禁止 --force 或出错后继续提交。任意错误立即断开并核对回滚。确认 authorized_and_eligible=1，再复跑只读检查。旧 S3 应停用，归档指向 FILE ARCHIVE，备份源按原类别、目标指向 FILE BACKUP，原停用策略仍停用。核对 operation_log 中 BUG31_OFFLINE。新修复镜像具备启动时自动处置能力，两种方式无需重复执行。

```sql
SET @bug31_confirm='EMPTY_FILE_DATABASE';
```

4. 运维按原配置启动既有 Backend。核对健康、重启次数、登录、合成切片上传下载、归档、备份下载与原始 SHA-256。异常时停止写入，保留日志及新文件，按变更前快照恢复同一组库、配置及卷。恢复旧策略也会恢复原阻断，需继续排查。

## 实验与证据

- [脚本](../scripts/check-bug31.ps1) 仅新建随机隔离项目，需本地两版 dev 镜像、标准 Worker/Parser、MySQL、PowerShell 7、Node 及空闲网段 10.253.231.0/27。保留测试卷，结束时场景 C 的 Backend 按预期退出。重复执行前使用另一个空闲隔离网段。
- [实测输出](rc2-evidence/bug31.txt)。A 从零表启动。B 将三类目标设为旧配置，加入启用和停用策略，旧镜像失败，固定镜像连续启动两次。验证用户、角色、权限、系统配置内容相同。登录、上传、归档、原件和备份下载哈希一致，观察 35 秒以上无重启。C 将真实上传登记的合成文件资产指向目标 1，阻断且引用不变。未创建 S3 对象，未进行历史业务迁移。
- [离线空库测试](rc2-evidence/bug31-offline.txt) 使用独立空结构副本，仅调整库名断言，预演无变更、确认后生效。[非空保护](rc2-evidence/bug31-guard.txt) 在场景 C 使用原 SQL，确认开关不能绕过保护。
- [新镜像业务回归](rc2-evidence/bug31-business.txt)。[此前门禁](v0.5-rc2-final.md) 中 AT-02 至 AT-08 保留各自证据版本。本轮针对启动、存储及业务链路回归，不替代全套历史验收。
- AT-01 仍需取得隔离抓包授权。此前自动审批拒绝抓包，未绕过。沿用五点操作说明，改用本机临时目录 bug31/rc231.env 和新镜像清单，脚本已更新 Backend ID。已完成八容器预检，未产生新抓包、丢包或全链路 HTTP 统计。保持 dev。
