# 架构说明

## 设计目标

系统以完整闭环和最少基础设施为优先。业务 API 位于单个 Spring Boot 服务；Python Worker 保持统一切片门面，Go Parser 隔离多格式算法与可选厂家依赖。所有服务通过 Compose 内部网络连接。

## 数据链路

```text
Mock/医院 MySQL
 -> collect_task (last_sync_time)
 -> MappingEngine
 -> 字典转换与基础清洗
 -> 标准医疗表 (source_system + source_id 去重)
 -> ValidationService
 -> validation_error
 -> 人工修正 / 重新校验
 -> ReportPackageBuilder (患者 / 病理 / 病理+切片)
 -> ReportExporter
 -> ReportSender
 -> report_batch / report_record
```

## 切片链路

```text
上传 -> Spring Boot ingress 临时文件 + MD5/扩展名限制
     -> /data/slides/{slideId}/source.ext + manifest.json（原子发布）
     -> StorageProvider -> StorageTarget 持久化
     -> slide_file: PARSING -> slide-worker Adapter
     -> OpenSlide 元数据 -> slide_file: READY
Browser -> /api/slides/{id}/tiles/{level}/{x}/{y}
        -> Spring Boot 统一代理 -> slide-worker
                                  +-> SVS -> OpenSlide
                                  +-> KFB/TMAP/MDSX/DMETRIX/FENLAN/ZYP/SDPC/CSP/HWP/TRON -> Go Parser
```

Backend、Worker 与 Go Parser 共享 `slide_cache`。`SlideMaterializationService` 是外部存储到本地标准文件的唯一 seam：上传时直接发布本地 source，缓存丢失时按 `storage_target_id` 经 `StorageProvider.read()` 恢复。Worker 与 Go Parser 只读取 manifest 指定的 `source.ext`，不理解 endpoint、bucket、objectKey、basePath 或凭据；Go Parser 挂载保持只读。HWP/TRON 由私有 `go-parser-vendor` 镜像从镜像内路径动态加载 SDK，普通 `go-parser` 镜像不含厂家文件。

## v0.3 Parser 服务

Go Parser 使用 `net/http` 提供 health、formats、analyze、thumbnail、label、macro 和 tile API。Registry 只把有构造器的格式交给解析器，格式扩展名只是路由入口，解析器仍需校验 header/magic 和元数据。

ParserCache 只接受 manifest 指定且大小一致的标准 `source.ext`；`.part`、manifest 自身和其他辅助文件不会被选为切片。缓存键包含路径、文件大小和 mtime，TTL 30 分钟，最多 128 项。每个切片条目有独立互斥锁；不同切片可以并发。浏览器层级统一为低分辨率 0 到高分辨率 maxLevel，Tile 统一输出 256 x 256 JPEG，边缘白色补齐。

Go 镜像基于 Debian/glibc 并启用 CGO，以兼容 HWP/TRON Linux SDK；普通 `runtime` target 不含 SDK，私有 `vendor` target 将两份 Linux `.so` 写入镜像并在运行时 `dlopen`。CSP 是纯 Go 分段读取实现。详细边界见 `docs/v0.3-parser-architecture.md`。

## v0.2 局部重构

```text
SlideController -> SlideService
                -> SlideFileService
                -> SlideWorkerClient
                -> ArchiveService -> ArchiveTaskService

StorageProvider -> S3StorageProvider -> HOT / ARCHIVE / BACKUP storage_target
FileAssetService -> file_asset / file_version -> BackupService
ReportService -> ReportPackageBuilder -> ReportExporter -> ReportSender
```

归档和备份均执行真实对象复制、存在性/大小/MD5 校验。归档不删除 HOT 源对象；逻辑删除也不物理删除对象。生成的上报文件同时进入文件中心。

Spring Scheduler 承担上传时间归档、每日/每周备份、上报计划、失败重试和告警扫描，不引入 MQ、Quartz 或工作流。

Backend 负责持久化与本地物化；`slide-worker` 不访问对象存储。Spring Boot 不加载任何厂商 DLL/SO/SDK。

## 安全边界

- BCrypt 保存平台用户密码。
- AES-GCM 保存外部数据源密码；密钥来自 `APP_SECRET`。
- 上传只允许声明的切片扩展名，文件名被净化并使用 UUID 对象键。
- Go Parser 只解析固定缓存根下的数字 ID 目录，拒绝符号链接、非普通文件和路径逃逸。
- 随机读取、元数据、层数、尺寸、索引数、编码图片和 HTTP 输出均有显式上限；Parser panic 被转换为失败响应。
- 动态医疗表访问使用固定白名单；采集 SQL 只允许单条带 `:lastSyncTime` 的 SELECT。
- API 使用统一异常响应，不向前端返回数据库密码或堆栈。
- `@RequirePermission` 在 AuthInterceptor 中执行后端授权；前端菜单过滤只用于体验，不能代替服务端 403。
