# Linux 单实例部署

这套配置用于一台 Linux 主机：Nginx 监听公网 HTTPS，Docker 服务使用宿主机网络并且只监听 `127.0.0.1:8080`。不配置 `ports:`，不要开放安全组 8080。可先用 `ss -ltn` 确认回环端口未被占用。需要宿主机 Nginx、可信证书、域名、Docker Engine 与 Compose v2。

## 1. 准备白名单与凭据

私有仓库的 PR 信息、diff、选中的代码可被发送至所配置的外部模型供应商。启用前，确认仓库授权和模型供应商的数据保留、用途条款；只将允许外发的仓库加入白名单。白名单在管理页"评审仓库"卡片中维护，不再使用 `REVIEW_REPOSITORIES` 环境变量。不要把真实凭据放进测试样本或提交到仓库。

从主机的密钥管理器向 Compose **运行时环境**注入下列变量，或在受信的运维终端中交互赋值。不要开启 shell 跟踪，不要把展开过的 Compose 配置、环境变量或 Docker inspect 输出粘贴到日志。构建阶段不需要凭据。必须保存原主密钥；不要在每次启动时重新生成。

| 变量 | 内容 |
| --- | --- |
| `GITHUB_TOKEN`、`GITHUB_WEBHOOK_SECRET` | **可不设置**。令牌和 Webhook Secret 现在在管理页由使用者自己填写；这两个变量只作为旧部署的回退，页面保存后以页面为准。 |
| `APP_MASTER_KEY` | 32 个随机字节的标准 Base64 编码，用于 AES-GCM。安全生成一次：`openssl rand -base64 32`；将结果保存到密钥管理器并在启动时注入。 |
| `APP_ADMIN_USERNAME` | 管理员用户名，仅一个账号 |
| `APP_ADMIN_PASSWORD` | 管理员登录密码（明文）。服务启动时在内存中做 BCrypt 处理，不落盘。更换密码后重新创建容器。 |

可交互读取用户名和密码，避免把密码放进命令行：

```bash
read -rp '管理员用户名: ' APP_ADMIN_USERNAME
read -rsp '管理员密码: ' APP_ADMIN_PASSWORD
export APP_ADMIN_USERNAME APP_ADMIN_PASSWORD
```

密码明文存在于环境变量中，请保存到受信密钥管理器，并使用足够长的随机密码。其他敏感值可通过密钥管理器注入，或使用 Bash 内置 `read -rs` 读取后 `export`；不要把真实值写成命令参数、镜像 ARG、.env 或项目里的配置文件。

## 2. 构建与启动

在项目根目录运行，Compose 会在缺少三个必需变量（`APP_MASTER_KEY`、`APP_ADMIN_USERNAME`、`APP_ADMIN_PASSWORD`）时给出变量名。该镜像分阶段构建前端并运行测试、打包 Java 与静态文件，最终以 UID/GID 10001 运行：

```bash
docker compose config --quiet
docker compose up -d --build
docker compose ps
curl --fail --silent http://127.0.0.1:8080/health
```

健康接口应返回 `{"status":"ok"}`；缺少主密钥、管理哈希等必需设置会阻止服务启动。单独通过容器 HTTP 直接访问管理接口应收到 426；HTTPS 由下一步配置的代理提供。Docker 健康检查只访问本地 `/health`，不发起模型或 GitHub 请求。

持久化使用 Compose 的命名卷 `review-data`，容器内路径固定为 `/data`。首次启动写入通用评审说明和六条初始规则。管理员通过「评审规范 → 管理规则」维护规则，保存后从下一次新评审生效，运行中的评审沿用开始时的规则。备份整个 `/data/rules/` 目录，包括通用说明 `AGENTS.md`、规则正文 `skills/R*.md` 和记录已分配编号的隐藏文件 `.last-rule-id`。重启后，已删除的规则不会恢复，已删除的编号也不会分配给新规则。保留好 `settings.json`（加密后的密钥及通知配置）、`queue.json`（排队及投递去重）、`sessions/`、`agent-state/`、`reviews/` 和 `outbox/`（恢复未交付结果）。智能体上下文和 outbox 中通知凭据均用主密钥加密。临时检出位于 `checkouts/`，评审结束清理；启动时清除上次异常停止的受管检出目录，不要手动在此存放文件。停止服务后备份数据卷，并在单独受保护位置备份主密钥。重启或升级复用原卷；不要执行会移除卷的命令，也不要启动两个实例共用同一卷。

完成结果先写入 outbox，恢复时补齐会话、记录和通知。若进程恰在外部通知已送达、确认落盘之前退出，恢复后可能再次发送该条通知；SMTP 不提供本系统可用的跨服务原子提交，因此不能保证这种窗口下通知恰好一次。行内意见仍以 GitHub 上的固定标记去重。

## 3. 配置反向代理

参考 [Nginx 配置](../deploy/nginx.conf.example)。使用专用域名，替换域名与证书路径，在宿主机既有 Nginx 的 `http` 上下文中加入对应 server 块，检查后再加载：

```bash
nginx -t
nginx -s reload
```

示例只代理管理页、对应静态资源与 API、webhook 和健康检查，其余返回 404。Nginx 覆盖 `X-Forwarded-Proto` 等转发头，后端使用 Tomcat native 模式且只信任回环地址 `127.0.0.1`。不要把信任匹配放宽为所有 IP，也不要直接把容器 HTTP 暴露到公网。该设计假定同机进程受信任；不适用于多租户宿主机。管理会话使用服务端失效策略和 Secure/HttpOnly Cookie，仅在 HTTPS 网页录入模型与邮件信息。公网 `https://你的域名/health` 应只返回状态。

## 4. 连接模型与 GitHub

1. 用 HTTPS 打开首页并登录。填模型 base URL、API Key 与模型 ID。测试连通后保存。模型地址只接受无 userinfo、查询串和片段的 HTTPS URL；不要附加 `/chat/completions`。
2. 在管理页填写 SMTP 服务器、端口、发件邮箱、账号、密码或授权码、连接安全方式和收件人，再发送测试通知。未保存前为"未配置"，评审照常进行但不发任何消息。通知会逐条附带修改建议，建议中可能含少量代码，会发送到邮件服务；证据代码行不发送。
3. 创建令牌：GitHub 头像 → **Settings → Developer settings → Personal access tokens → Fine-grained tokens → Generate new token**。Resource owner 选仓库所属账号或组织；**Repository access** 选 **Only select repositories**，只勾白名单内的仓库；Repository permissions 只授予 **Contents: Read-only** 与 **Pull requests: Read and write**（Metadata 自动只读）；设置有效期（建议 90 天内，到期前轮换）。生成后立即复制，登录管理页填入"GitHub 接入"卡片的"GitHub 令牌"并保存，不要写进文件。组织仓库如需审批令牌，请先让组织管理员批准。
4. 在管理页"评审仓库"卡片中填写要评审的仓库全名（`owner/repo`，每行一个）并保存，立即生效；未添加任何仓库时不评审任何 PR。移除仓库后，它排队中和进行中的评审会取消。
5. 在每个白名单仓库添加 webhook：仓库 **Settings → Webhooks → Add webhook**。Payload URL 填 `https://你的域名/webhook/github`，Content type 选 `application/json`，Secret 填"GitHub 接入"卡片里保存的同一个 Webhook Secret（可在该卡片点"随机生成"，先复制再保存，保存后不再显示），启用 SSL verification；事件选 **Let me select individual events**，只勾 **Pull requests**。
6. GitHub 的 ping 经过验签后忽略；在 webhook 页的 Recent Deliveries 检查投递。用白名单内、非草稿、同仓库分支的测试 PR 验收。服务用原始请求体验证 `X-Hub-Signature-256`，以 `X-GitHub-Delivery` 去重；不要在代理中修改 JSON 请求体。
7. 评论以令牌所属账号的名义发出（服务首次使用时用 `GET /user` 取得登录名来识别自己的评论）。令牌过期、被撤销或无权访问某仓库时，该次评审会失败并在评审记录和邮件通知中写明原因。

## 5. 可调参数

所有部署参数变化通过重建容器环境生效；重新填写模型和通知配置不需要重启。首次可使用默认值，然后依据自己的样本规模、模型延迟和预算调整。Docker 设置 `APP_DATA_DIR=/data`；本机服务默认 `./data`。

| 环境变量 | 默认值 | 作用 |
| --- | ---: | --- |
| `REVIEW_FORKS` | false | 是否允许白名单仓库的外部 fork PR |
| `REVIEW_CONCURRENCY` | 2 | 全局并发数；每 PR 仍串行 |
| `REVIEW_WINDOW_SECONDS` / `REVIEW_PER_WINDOW` | 300 / 3 | 每 PR 的时间窗（秒）及窗内评审次数 |
| `REVIEW_MAX_FILES` / `REVIEW_MAX_LINES` | 40 / 4000 | 评审文件数及改动行数上限 |
| `REVIEW_MAX_CHARS` | 24000 | 单次文件内容或 diff 的字符预算，最低 256 |
| `REVIEW_GREP_LIMIT` | 50 | 单次检索最多返回的命中数 |
| `REVIEW_COMMENT_LIMIT` | 0 | 0 表示默认不设条数上限 |
| `REVIEW_MAX_ROUNDS` / `REVIEW_TIMEOUT_SECONDS` | 12 / 480 | 每次评审的模型轮数、总时长上限（秒） |
| `REVIEW_DELIVERY_DAYS` / `REVIEW_CLOSED_DAYS` / `REVIEW_RECORD_DAYS` | 7 / 30 / 90 | 投递去重、已关闭 PR 状态、评审记录保留天数 |

邮件通道的 SMTP 参数全部在管理页配置，不再读取 `SMTP_*` 环境变量。页面默认端口为 587、连接安全为 STARTTLS，端口始终可编辑；若供应商要求隐式 TLS，通常选择 TLS 和端口 465。两种方式均校验服务器证书，STARTTLS 要求成功升级加密连接。账号留空表示无需认证，填写账号时必须设置密码或授权码。密码使用主密钥加密存入 `settings.json`，接口和页面不回显，留空保留；清除密码需明确勾选并同时使用无需认证的账号设置。测试通知使用当前尚未保存的表单，保存不会发送邮件。修改配置后下一次评审生效，发送中的通知沿用开始时的配置。

从旧版升级时，原有模型配置仍可读取。旧版飞书通知配置会按未配置通知处理；原 `SMTP_*` 环境变量不会自动迁移，使用邮件的实例需要在页面重新填写一次。已有旧格式待发邮件恢复时会使用页面当前保存的 SMTP 参数；未配置时记录为通知失败。实际收到测试邮件才算投递验证完成，SMTP 接受不等同于投递到收件箱。

应用日志输出至 stdout/stderr。可用 `docker compose logs --tail=100 review` 查看启动状态；不要开启会记录请求体、认证头、模型报文或邮件正文的调试日志。停机用 `docker compose stop`，保留数据卷，恢复用 `docker compose up -d`。发布前按[验收指南](acceptance.md)核对结果。
