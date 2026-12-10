# API 概览

所有业务 API 以 `/api` 开头，JSON 响应为：

```json
{ "code": 0, "message": "success", "data": {} }
```

除登录、ping 和 Mock 接收端外，请求需携带 `Authorization: Bearer <token>`。应用和 Nginx 对 HTTP PUT 返回 405。旧客户端需升级为 POST。

## 主要端点

- 认证：`POST /api/auth/login`、`GET /api/auth/me`、`GET /api/auth/permissions`、`POST /api/auth/logout`
- 数据源：`GET/POST /api/data-sources`、`POST /api/data-sources/{id}`、`POST /api/data-sources/{id}/test`
- 采集：`GET/POST /api/collect-tasks`、`POST /api/collect-tasks/{id}/execute`、`GET /api/collect-logs`
- 医疗数据：`GET/POST /api/medical-data/{type}`、`POST /api/medical-data/{type}/{id}`（编辑）
- 治理配置：`/api/governance/mapping-templates`、`mapping-fields`、`dictionaries`、`dictionary-items`、`validation-rules`
- 质量异常：`GET /api/validation-errors`、`POST /{id}/value`（人工修正，需填写 `note`）、`POST /{id}/revalidate`、`POST /{id}/ignore`
- 基础数据：`GET /api/basic-data/export/{dictType}`、`POST /api/basic-data/import/{dictType}`（CSV/XLSX）
- 切片：`GET /api/slides`（多条件）、`POST /upload`、`GET /{id}/download`、`POST /{id}/rename`、`DELETE /{id}`、`POST /{id}/analyze`、`GET /{id}/tiles/{level}/{x}/{y}`
- 归档：`GET /api/archive/tasks`、`GET/POST /api/archive/policies`、`POST /api/slides/{id}/archive`
- 存储：`GET/POST /api/storage-targets`、`POST /{id}`、`POST /{id}/test`
- 文件：`GET /api/files`、`POST /upload`、`GET/POST /{id}/versions`、`GET /{id}/download`、`POST /batch/download`、`POST /batch/archive`、`DELETE /batch`
- 备份：`GET /api/backups/tasks`、`POST /api/backups/files/{fileId}`、`GET/POST /api/backups/policies`
- 上报：`GET/POST /api/report-batches`、`GET /pending-cases`、`POST /{id}/send`、`GET /{id}/download`；生成请求可含 `caseIds`、`templateId`
- 上报计划：`GET/POST /api/report-plans`、`POST/DELETE /{id}`、`POST /{id}/run`
- 监控：`GET /api/system/dashboard`、`GET /health`、`GET /metrics`、`GET /adapters`
- 权限：`GET /api/system/roles`、`GET /permissions`、`POST /roles/{id}/permissions`
- 告警：`GET /api/alerts/events`、`GET/POST /rules`、`POST /events/{id}/acknowledge`、`POST /events/{id}/close`

关键权限码包括 `SLIDE_VIEW/UPLOAD/DOWNLOAD/RENAME/DELETE/ARCHIVE`、`DATA_VIEW/EDIT`、`QUALITY_MANAGE`、`REPORT_GENERATE/SEND`、`FILE_MANAGE`、`DICT_MANAGE`、`USER_MANAGE`、`SYSTEM_CONFIG`、`LOG_VIEW`、`MONITOR_VIEW`。无权限时返回 HTTP 403。

Mock 接收端：`POST /api/mock-report/receive`；通过 `POST /api/mock-report/mode` 的 `{ "fail": true }` 切换 HTTP 500 模式。

断点续传接收端使用 `POST /api/mock-resumable/init`、`GET /api/mock-resumable/{uploadId}/status`、`POST /api/mock-resumable/{uploadId}/chunks/{index}` 和 `POST /api/mock-resumable/{uploadId}/complete`。分片写入使用二进制请求体和 `X-Chunk-SHA256`。发送端和接收端需同步升级。
