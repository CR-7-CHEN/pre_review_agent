# Linux 单实例部署

这套配置用于一台 Linux 主机：Nginx 监听公网 HTTPS，Docker 服务使用宿主机网络并且只监听 `127.0.0.1:8080`。不配置 `ports:`，不要开放安全组 8080。可先用 `ss -ltn` 确认回环端口未被占用。需要宿主机 Nginx、可信证书、域名、Docker Engine 与 Compose v2。

## 1. 准备白名单与凭据

私有仓库的 PR 信息、diff、选中的代码可被发送至所配置的外部模型供应商。启用前，确认仓库授权和模型供应商的数据保留、用途条款；只将允许外发的仓库加入白名单。白名单在管理页"评审仓库"卡片中维护，不再使用 `REVIEW_REPOSITORIES` 环境变量。不要把真实凭据放进测试样本或提交到仓库。

从主机的密钥管理器向 Compose **运行时环境**注入下列变量，或在受信的运维终端中交互赋值。不要开启 shell 跟踪，不要把展开过的 Compose 配置、环境变量或 Docker inspect 输出粘贴到日志。构建阶段不需要凭据。必须保存原主密钥；不要在每次启动时重新生成。

| 变量 | 内容 |
| --- | --- |
| `GITHUB_TOKEN`、`GITHUB_WEBHOOK_SECRET` | **可不设置**。在「仓库接入 → GitHub」连接令牌。首次连接自动生成 Webhook Secret，已有配置优先，环境变量用作回退。 |
| `GITLAB_URL`、`GITLAB_TOKEN`、`GITLAB_WEBHOOK_SECRET` | **可不设置**。在「仓库接入 → GitLab」填写实例地址（默认 `https://gitlab.com`）和令牌。令牌和 Secret 的环境变量仅用于相同实例的回退配置。 |
| `APP_MASTER_KEY` | 32 个随机字节的标准 Base64 编码，用于 AES-GCM。安全生成一次：`openssl rand -base64 32`；将结果保存到密钥管理器并在启动时注入。 |
| `APP_ADMIN_USERNAME` | 部署者账号，是首个空间的管理员；启用 MySQL 后同时是平台运维账号，可在「用户管理」中管理注册账号 |
| `APP_ADMIN_PASSWORD` | 管理员登录密码（明文）。服务启动时在内存中做 BCrypt 处理，不落盘。更换密码后重新创建容器。 |
| `DB_URL`、`DB_USERNAME`、`DB_PASSWORD` | **可选（推荐生产配置 MySQL）**。例如 `jdbc:mysql://host:3306/pre_review_agent?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=UTC&characterEncoding=utf8`。设置后所有 7 类数据（配置、规则、评审/复查记录、PR 会话、队列、Outbox、智能体状态）自动建表并存入 MySQL；首次启动默认开启 `APP_DB_AUTO_MIGRATE=true`，自动幂等迁入 `APP_DATA_DIR` 下已有本地文件（不删除原文件）。也可运行 `java -jar app.jar --migrate-db` 单独执行一次迁移。 |

| `APP_REGISTRATION_ENABLED` | **可选，默认 `false`**。设为 `true` 后登录页显示注册入口，任何人都可以注册个人账号或创建团队。需要启用 MySQL。关闭时仍可凭邀请码加入已有团队。验收完成前建议保持关闭。 |
| `APP_OUTBOUND_ALLOWED_HOSTS` | **可选**。注册用户填写的模型、GitLab、邮件服务器和通知地址不能指向本机或内网，这里列出例外的主机名或 IP，逗号分隔、精确匹配。名单对**所有**注册用户生效，只加入可以让所有用户访问的服务。首个空间不受此限制，因此只应把可信的人设为首个空间的管理员。 |

可交互读取用户名和密码，避免把密码放进命令行：

```bash
read -rp '管理员用户名: ' APP_ADMIN_USERNAME
read -rsp '管理员密码: ' APP_ADMIN_PASSWORD
export APP_ADMIN_USERNAME APP_ADMIN_PASSWORD
```

密码明文存在于环境变量中，请保存到受信密钥管理器，并使用足够长的随机密码。其他敏感值可通过密钥管理器注入，或使用 Bash 内置 `read -rs` 读取后 `export`；不要把真实值写成命令参数、镜像 ARG、.env 或项目里的配置文件。

### 升级到支持多空间的版本

使用 MySQL 时，新版本首次启动会自动给现有表增加 `space_id` 列并调整主键，现有配置、规则、记录和队列全部归入首个空间，内容和旧 Webhook 地址都不变。**升级前先备份数据库**；升级中途断开后重新启动会接着完成。升级需要该账号有 `ALTER`、`CREATE`、`INDEX` 权限。未配置 `DB_URL` 时没有结构变化。环境变量里的 GitHub / GitLab 令牌只供首个空间使用。

### 开放注册前

1. 反向代理必须把真实客户端 IP 写入 `X-Forwarded-For`（示例配置已包含），并且只有该代理的地址在受信名单中。登录锁定和注册限频按 IP 计算，配置错误时所有用户会被当成同一个 IP。
2. 自定义的 Nginx 路径白名单要放行 `/webhook/github/<标识>` 和 `/webhook/gitlab/<标识>`，注册用户使用带标识的 Webhook 地址。
3. 手机号加密保存，查重用的哈希由 `APP_MASTER_KEY` 派生。更换主密钥后，已注册的账号无法用手机号登录，已保存的各类密钥也无法解密。
4. 用户的访问请求不经过系统代理；服务器只能通过代理上网时，注册用户的评审无法连接外部服务。

## 2. 构建与启动

在项目根目录运行，Compose 会在缺少三个必需变量（`APP_MASTER_KEY`、`APP_ADMIN_USERNAME`、`APP_ADMIN_PASSWORD`）时给出变量名。该镜像分阶段构建前端并运行测试、打包 Java 与静态文件，最终以 UID/GID 10001 运行：

```bash
docker compose config --quiet
docker compose up -d --build
docker compose ps
curl --fail --silent http://127.0.0.1:8080/health
```

健康接口应返回 `{"status":"ok"}`；缺少主密钥、管理哈希等必需设置会阻止服务启动。单独通过容器 HTTP 直接访问管理接口应收到 426；HTTPS 由下一步配置的代理提供。Docker 健康检查只访问本地 `/health`，不发起模型或 GitHub 请求。

持久化使用 Compose 的命名卷 `review-data`，容器内路径固定为 `/data`。首次启动写入通用评审说明、六条初始规则及四个子智能体声明（`subagents/security.md`、`testing.md`、`style.md`、`team.md`；仓库专属规则只交给 `team` 子智能体；纯文档或纯配置改动跳过 `testing` 与 `style`，`security` 与 `team` 照常执行；构建与依赖文件（如 `pom.xml`、`build.gradle`、`package.json`、`requirements*.txt`、`pyproject.toml`、`go.mod`、`Cargo.toml`、`CMakeLists.txt`、`Makefile`、`Dockerfile`）不算文档或配置，改动里有这类文件时四个子智能体都执行）。管理员通过「评审规范 → 管理规则」维护全局规则，各仓库可在目标分支 `.pr-review/rules/*.md` 维护仓库专属规则（须含判为问题、不判为问题、默认严重度三项）。备份整个 `/data/rules/` 目录，包括通用说明 `AGENTS.md`、子智能体声明 `subagents/*.md`、规则正文 `skills/R*.md` 和记录已分配编号的隐藏文件 `.last-rule-id`。重启后，已删除的规则不会恢复，已删除的编号也不会分配给新规则。保留好 `settings.json`（加密后的平台凭据、模型密钥及通知配置）、`queue.json`（排队及投递去重）、`sessions/`、`sessions-gitlab-scoped/`（按 GitLab 实例隔离）及旧版 `sessions-gitlab/`、`agent-state/`、`reviews/` 和 `outbox/`（恢复未交付结果）。智能体上下文和 outbox 中通知凭据均用主密钥加密。临时检出位于 `checkouts/`，评审结束清理；启动时清除上次异常停止的受管检出目录，不要手动在此存放文件。停止服务后备份数据卷，并在单独受保护位置备份主密钥。重启或升级复用原卷；不要执行会移除卷的命令，也不要启动两个实例共用同一卷。

完成结果先写入 outbox，恢复时补齐会话、记录和通知。若进程恰在外部通知已送达、确认落盘之前退出，恢复后可能再次发送该条通知；SMTP 不提供本系统可用的跨服务原子提交，因此不能保证这种窗口下通知恰好一次。行内意见仍以 GitHub 上的固定标记去重。

## 3. 配置反向代理

使用 `compose.ip.yaml` 部署到 `/pr/` 时，将 [子路径配置示例](../deploy/nginx-pr.conf.example) 复制到 `nginx/pr-location.conf`，在副本中把 `review.example.org` 全部替换为自己的域名。将副本引入现有的 HTTPS `server` 块。运行时配置放在 `runtime/app.env`，仅允许部署账号读取。

参考 [Nginx 配置](../deploy/nginx.conf.example)。使用专用域名，替换域名与证书路径，在宿主机既有 Nginx 的 `http` 上下文中加入对应 server 块，检查后再加载：

```bash
nginx -t
nginx -s reload
```

示例只代理管理页、对应静态资源与 API、webhook 和健康检查，其余返回 404。Nginx 覆盖 `X-Forwarded-Proto` 等转发头，后端使用 Tomcat native 模式且只信任回环地址 `127.0.0.1`。不要把信任匹配放宽为所有 IP，也不要直接把容器 HTTP 暴露到公网。该设计假定同机进程受信任；不适用于多租户宿主机。管理会话使用服务端失效策略和 Secure/HttpOnly Cookie，仅在 HTTPS 网页录入模型与邮件信息。公网 `https://你的域名/health` 应只返回状态。

## 4. 连接模型与代码平台（GitHub / GitLab）

1. 用 HTTPS 打开首页并登录。填模型 base URL、API Key 与模型 ID。测试连通后保存。模型地址只接受无 userinfo、查询串和片段的 HTTPS URL；不要附加 `/chat/completions`。
2. 在管理页填写 SMTP 服务器、端口、发件邮箱、账号、密码或授权码、连接安全方式和收件人，再发送测试通知。未保存前为"未配置"，评审照常进行但不发任何消息。通知会逐条附带修改建议，建议中可能含少量代码，会发送到邮件服务；证据代码行不发送。
3. 在「仓库接入」选择平台，填入令牌并点击「连接」。验证账号和仓库列表成功后，后台加密保存令牌，首次接入自动生成并加密保存 Webhook Secret。已有 Secret 会继续用于该平台，避免现有 Webhook 失效。
   - **GitHub** 创建 Fine-grained token，授予目标仓库 **Contents: Read-only** 和 **Pull requests: Read and write**。自动管理 Webhook 还需 **Webhooks: Read and write** 及对应仓库的管理权限。
   - **GitLab** 使用具备 `api` 和 `read_repository` 权限的个人或项目令牌。自建实例填写 HTTPS 根地址，自动配置通常需要项目 Maintainer 或更高权限。切换实例要使用新令牌，后台会生成新 Secret，清除原实例的 GitLab 白名单。请重新勾选新实例的项目，并在原实例清理旧 Webhook。
4. 搜索仓库并打开开关。列表按页加载，已启用的仓库会优先显示。两个平台共用 100 个仓库的上限。开启时加入白名单并按回调地址创建或更新 Webhook。关闭时移出白名单，并尝试移除同地址的 Webhook。清理失败时请根据页面提示到仓库手动删除。
   - 平台可能只允许探测读取权限，写入能力以仓库开关的执行结果为准。权限不足时保留白名单，并展开手动配置。也可在已开启的仓库旁点击「手动配置」，分别复制地址和 Secret。使用正式 HTTPS 入口访问管理台，复制的地址包含部署路径（如 `/pr/`）。
   - **GitHub** 进入仓库 **Settings → Webhooks → Add webhook**，填写 Payload URL 和 Secret，Content type 选 `application/json`，只勾选 **Pull requests**。
   - **GitLab** 进入项目 **Settings → Webhooks**，填写 URL 和 Secret token，只勾选 **Merge request events**，启用 SSL verification。
5. GitHub 的 ping 经过验签后忽略；更改 PR/MR 的目标分支（GitHub `edited` 变更 `base`、GitLab `update` 变更 `target_branch`）会触发一次全量重评；只改标题、标签、评审人等不会触发。
6. 评论以令牌所属账号的名义发出（服务首次使用时用 `GET /user` 取得登录名来识别自己的评论）。令牌过期、被撤销或无权访问某仓库时，该次评审会失败并在评审记录和邮件通知中写明原因。

## 5. 可调参数

所有部署参数变化通过重建容器环境生效；重新填写模型和通知配置不需要重启。首次可使用默认值，然后依据自己的样本规模、模型延迟和预算调整。Docker 设置 `APP_DATA_DIR=/data`；本机服务默认 `./data`。

| 环境变量 | 默认值 | 作用 |
| --- | ---: | --- |
| `REVIEW_FORKS` | false | 是否允许白名单仓库的外部 fork PR |
| `REVIEW_CONCURRENCY` | 2 | 全局并发数；每 PR 仍串行 |
| `REVIEW_MODEL_CONCURRENCY` | 4 | 每个空间各自的模型请求并发上限（现有部署只有一个空间，含义不变）；每次评审最多 4 个子智能体同时请求，多个 PR 同时评审时超出的请求排队，等待时间计入 `REVIEW_TIMEOUT_SECONDS`。模型服务经常返回 429 限流时调小，额度充足且需要更快时调大 |
| `REVIEW_WINDOW_SECONDS` / `REVIEW_PER_WINDOW` | 300 / 3 | 每 PR 的时间窗（秒）及窗内评审次数 |
| `REVIEW_MAX_FILES` / `REVIEW_MAX_LINES` | 40 / 4000 | 评审文件数及改动行数上限 |
| `REVIEW_MAX_CHARS` | 24000 | 单次文件内容或 diff 的字符预算，最低 256 |
| `REVIEW_GREP_LIMIT` | 50 | 单次检索最多返回的命中数 |
| `REVIEW_COMMENT_LIMIT` | 0 | 0 表示默认不设条数上限 |
| `REVIEW_MAX_ROUNDS` / `REVIEW_TIMEOUT_SECONDS` | 12 / 480 | 每个子智能体的模型轮数上限（各自计数，最多 4 个子智能体）、整次评审共用的总时长上限（秒），从开始评审到拿到模型结果都计入；有子智能体超时但其余已完成时，评审记为"部分完成"并发布已完成维度的意见 |
| `REVIEW_PUBLISH_GRACE_SECONDS` | 60 | 拿到模型结果（全部或部分完成）后回写评论的宽限（秒）：发布统一截止于总时限到期后再加这个时长，超过即按超时失败 |
| `REVIEW_DELIVERY_DAYS` / `REVIEW_CLOSED_DAYS` / `REVIEW_RECORD_DAYS` | 7 / 30 / 90 | 投递去重、已关闭 PR 状态、评审记录保留天数 |

邮件通道的 SMTP 参数全部在管理页配置，不再读取 `SMTP_*` 环境变量。页面默认端口为 587、连接安全为 STARTTLS，端口始终可编辑；若供应商要求隐式 TLS，通常选择 TLS 和端口 465。两种方式均校验服务器证书，STARTTLS 要求成功升级加密连接。账号留空表示无需认证，填写账号时必须设置密码或授权码。密码使用主密钥加密存入 `settings.json`，接口和页面不回显，留空保留；清除密码需明确勾选并同时使用无需认证的账号设置。测试通知使用当前尚未保存的表单，保存不会发送邮件。修改配置后下一次评审生效，发送中的通知沿用开始时的配置。

从旧版升级时，原有模型配置仍可读取。旧版飞书通知配置会按未配置通知处理；原 `SMTP_*` 环境变量不会自动迁移，使用邮件的实例需要在页面重新填写一次。已有旧格式待发邮件恢复时会使用页面当前保存的 SMTP 参数；未配置时记录为通知失败。实际收到测试邮件才算投递验证完成，SMTP 接受不等同于投递到收件箱。

应用日志输出至 stdout/stderr。可用 `docker compose logs --tail=100 review` 查看启动状态；不要开启会记录请求体、认证头、模型报文或邮件正文的调试日志。停机用 `docker compose stop`，保留数据卷，恢复用 `docker compose up -d`。发布前按[验收指南](acceptance.md)核对结果。
