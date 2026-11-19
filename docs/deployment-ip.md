# www.crongcr7.xyz 与 /pr 路径部署

正式入口为 `https://www.crongcr7.xyz/pr`，应用部署目录为 `/dev-ops/pr_review_agent`，由现有 HTTPS 入口转发 `/pr/` 到回环地址 `127.0.0.1:9797`。访问 `/pr` 会跳转到该域名的 `/pr/`；其他主机名下的 `/pr/` 路径也跳转到正式域名并保留路径和查询参数。前后端由同一 JAR 提供，不需要在服务器启动 Vite。

## 构建

在 `admin-ui` 执行 `npm test`、`npm run build -- --base=/pr/`，随后在项目根目录执行 `mvn -B -ntp clean verify`。前端 API 使用同一个构建路径，因此页面、静态资源、登录、CSRF 和管理接口均位于 `/pr/` 下。本地开发的根路径模式与 5797 端口保持可用。

将 JAR 放入独立发布目录，文件名为 `app.jar`，与 `deploy/Dockerfile.runtime` 一起构建运行镜像。该运行镜像使用 Java 21 执行编译目标为 Java 17 的应用，并且不在服务器重新下载 Maven 或 npm 依赖。

## 持久化与启动

目标目录保留 `releases/`、`data/`、`runtime/`、`nginx/` 和 `backups/`。`data/` 属于容器用户 10001。启动密钥保存在仅 root 可读的 `runtime/app.env`，目录权限 700、文件权限 600。该文件包含 `PR_REVIEW_IMAGE`、`APP_ADMIN_USERNAME`、`APP_ADMIN_PASSWORD`、`APP_MASTER_KEY`，以及可选的 `GITHUB_TOKEN`、`GITHUB_WEBHOOK_SECRET`（仅作旧部署回退，令牌和 Secret 现在在管理页填写）；不要加入代码仓库或输出到日志。

迁移已经加密的 `settings.json` 时，必须同时保留原 `APP_MASTER_KEY`；无需复制本地排队任务、会话或历史评审数据。

在目标目录运行：

```bash
docker compose --env-file runtime/app.env -f compose.ip.yaml config --quiet
docker compose --env-file runtime/app.env -f compose.ip.yaml up -d
docker compose --env-file runtime/app.env -f compose.ip.yaml ps
curl --fail --silent http://127.0.0.1:9797/pr/health
```

应用仅监听回环地址，公网不开放 9797。镜像健康检查访问 `/pr/health`，管理接口继续强制 HTTPS。会话 Cookie 的 Path 为 `/pr`，并保留 Secure、HttpOnly 和 SameSite=Strict。

## HTTPS 路由

将 `deploy/nginx-pr.conf` 保存为目标目录下的 `nginx/pr-location.conf`，只在现有监听 443 的 server 块中增加：

```nginx
include /dev-ops/pr_review_agent/nginx/pr-location.conf;
```

添加前备份原配置，执行 `nginx -t` 成功后再平滑加载；不要更改其他项目的路由。现有证书适用于 `www.crongcr7.xyz`，验收必须使用正式域名且开启证书校验。旧 IP 地址会在 TLS 握手时出现证书名称不匹配，握手通过后才可能收到跳转，因此应直接使用域名访问，不能依靠 HTTP 跳转消除 IP 的证书告警。

Webhook 的完整地址为 `https://www.crongcr7.xyz/pr/webhook/github`，Content type 为 `application/json`，Secret 与服务端一致，并保持 SSL verification 启用。GitHub 中已保存的 IP 地址不会随服务部署自动更改，需要在仓库 Webhook 设置中更新 Payload URL。

## 验证与回退

验证 `/pr/` 页面及其静态资源、未登录管理接口、CSRF、真实登录、Cookie 路径、退出后的会话失效和 Webhook 验签。检查原有服务的容器 ID、启动时间、重启次数及路由状态。

首次部署回退时，只停止本项目的 Compose 服务，移除本次增加的 include 并在 `nginx -t` 成功后平滑加载，保留 `data/`、`runtime/`、发布包和备份。后续升级切换回备份中的镜像标签和配置；不要删除数据卷或常规恢复数据库。
