# 一键推送本地镜像到公司仓库

脚本适用于 Windows + Docker Desktop。默认目标来自当前环境：

```text
10.25.13.206:5000/custom-develop
```

脚本不会保存账号、密码或 token。

公司环境部署时使用项目根目录的 `docker-compose.company.yml`。该文件只引用公司镜像仓库，不包含任何本地 `build`：

使用部署脚本拉取镜像、强制重建业务容器，并校验 Backend、Worker、两个 Parser 是否挂载同一个物理 `slide_cache`：

```powershell
.\scripts\deploy-company.ps1 -Tag '<已发布的业务镜像标签>'
```

也可以双击根目录的 `deploy-company.bat`（默认部署 `latest`）。不要只执行 `docker compose pull`：拉取镜像不会替换已经运行的容器。

`slide_cache` 使用固定物理卷名 `medical-report-mvp_slide_cache`。部署脚本会确认 Backend 对 `/data/slides` 为读写挂载，Slide Worker、Go Parser、Vendor Parser 为只读挂载；任一服务使用其他卷或缺少挂载时，部署会明确失败。

部署目录还需要保留 `deploy/mysql/00-init.sql` 和 `deploy/nginx/nginx.conf`，因为 Compose 会挂载这两个配置文件。

## 使用方式

1. 先连接公司 VPN，并确认 Docker Desktop 正在运行。
2. 在项目根目录双击 `push-images-to-company-registry.bat`（也可以双击 `scripts/push-images-to-registry.bat`）。
3. 如果尚未登录公司仓库，选择 `Y`；否则选择 `N`。
4. 输入 `YES`（大小写均可）确认推送。

如果尚未登录仓库，可在 PowerShell 中执行：

```powershell
.\scripts\push-images-to-registry.ps1 -Login
```

Docker 会交互式读取账号和密码，凭据由 Docker Desktop 管理，不会写入项目文件。

## 遇到 `Get https://10.25.13.206:5000/v2/: EOF`

这通常表示 Docker daemon 正在按 HTTPS 访问一个 HTTP 私有仓库，或者 Docker Desktop 的代理/VPN 没有把内网仓库直连出去。账号密码还没有进入校验阶段。

先确认公司 VPN 已连接，然后在 Docker Desktop 的 **Settings → Docker Engine** 中，根据公司仓库实际协议处理：

如果仓库是 HTTP，在 JSON 配置中加入（保留原有配置项）：

```json
"insecure-registries": ["10.25.13.206:5000"]
```

点击 **Apply & Restart**。如果仓库是 HTTPS + 公司私有 CA，则应安装对应 CA 证书，不要添加 `insecure-registries`。如果 Docker Desktop 配置了代理，还要把 `10.25.13.206` 加入代理绕过（`noProxy`）列表。

重启 Docker Desktop 后重新双击 `.bat`。脚本遇到登录/推送连接错误时也会显示这段处理提示。

## 常用参数

```powershell
# 推送不可变版本标签，同时更新 latest
.\scripts\push-images-to-registry.ps1 -Tag 20260905-1200 -PushLatest

# 使用另一个仓库地址或命名空间
.\scripts\push-images-to-registry.ps1 -Registry 10.25.13.206:5000 -Namespace custom-develop

# 不推送厂商 SDK Parser 镜像
.\scripts\push-images-to-registry.ps1 -SkipVendor

# 公司环境可以直接访问 Docker Hub 时，才跳过 MySQL/MinIO/Nginx 基础镜像
.\scripts\push-images-to-registry.ps1 -SkipRuntime

# 调整单个镜像的推送尝试次数和基础等待秒数
.\scripts\push-images-to-registry.ps1 -PushRetryCount 8 -PushRetryDelaySeconds 10
```

默认推送完整运行栈的 8 个镜像：5 个业务镜像（backend、frontend、go-parser、go-parser-vendor、slide-worker）和 3 个基础镜像（MySQL 8.4、MinIO `RELEASE.2025-04-22T22-12-26Z`、Nginx 1.29-alpine）。推送前脚本会检查 VPN 到仓库的 TCP 连通性、本地镜像是否存在，并列出分类及完整目标清单，只有输入 `YES` 才会执行。每个镜像默认最多尝试推送 5 次，失败后的等待时间依次为 5、10、15、20 秒；重试只针对当前失败的镜像，Docker 会复用仓库中已存在的镜像层。`.bat` 完成后会停留在窗口中，方便查看成功或失败信息。

## 如何保证和本地一致

脚本不会重新构建镜像，而是直接使用当前本地已经验证过的镜像标签。对每个镜像，脚本会：

1. 记录本地镜像 ID。
2. `docker tag` 后确认目标标签仍指向同一个镜像 ID。
3. `docker push` 必须返回公司仓库确认的 manifest digest，并在推送后再次核对本地目标标签仍指向同一个镜像 ID；任一步失败都不会报告成功。

如果本地 Compose 服务正在运行，脚本还会先核对服务实际使用的镜像 ID；发现服务和待推送标签不是同一个镜像时会停止，避免把“未运行/未验收”的旧标签推到仓库。

因此，推送成功后，镜像中的代码、依赖和文件层与本地完全相同。建议使用不可变版本标签，并同时更新 `latest`：

```powershell
.\scripts\push-images-to-registry.ps1 -Tag 20260905-1200 -PushLatest
```

镜像内容一致不等于运行环境的所有状态自动复制。公司侧启动时还必须使用相同的 Compose/启动配置、环境变量、CPU 架构，以及对应的数据库和 MinIO 等挂载卷；脚本不会复制数据卷，也不会把账号密码写入镜像。部署端应使用上面列出的完整镜像地址和同一个版本标签。

## CI/部署侧镜像名

```text
10.25.13.206:5000/custom-develop/medical-report-mvp-backend:<tag>
10.25.13.206:5000/custom-develop/medical-report-mvp-frontend:<tag>
10.25.13.206:5000/custom-develop/medical-report-mvp-go-parser:<tag>
10.25.13.206:5000/custom-develop/medical-report-mvp-slide-worker:<tag>
10.25.13.206:5000/custom-develop/medical-report-mvp-go-parser-vendor:<tag>
10.25.13.206:5000/custom-develop/mysql:8.4
10.25.13.206:5000/custom-develop/minio/minio:RELEASE.2025-04-22T22-12-26Z
10.25.13.206:5000/custom-develop/nginx:1.29-alpine
```

其中 vendor 镜像包含厂商 Parser 依赖；没有对应依赖时，可使用 `-SkipVendor`。只有确认公司部署环境能从 Docker Hub 获取 MySQL、MinIO、Nginx 时，才使用 `-SkipRuntime`；否则会导致部署缺少基础服务镜像。
