# PR 评审助手

GitHub PR 或 GitLab MR 创建、更新后，助手用 AgentScope Java 2.0.4 的 HarnessAgent 与 Markdown 子智能体声明（安全、测试覆盖、风格与聚焦、仓库专属规则）并行读取改动，结合管理页全局规范与目标分支 `.pr-review/rules/*.md` 仓库专属规则生成中文意见。纯文档或纯配置改动自动跳过测试和风格子智能体；行级意见经过位置、证据和去重校验才回写；整体问题写进同一条持续更新的总结。只发评论，不修改仓库、审批或合并，也不执行待评仓库的脚本和测试。

**日常使用流程**：推代码 → 建 PR 评审 → 在 Grok Bot 看结果决定修还是合（PR 合并前继续往源分支推送新提交会自动触发增量评审；合并操作本身不再触发评审）。

- [在 Linux 部署](docs/deployment.md)：Docker 单实例、HTTPS、环境变量、GitHub / GitLab webhook 与邮件通知。
- [验收指南](docs/acceptance.md)：本地回归与真实环境验收的边界，含 V0 样本与 AC-01 至 AC-25 的核对方式。
- [合成样本说明](src/test/resources/quality/README.md)：六类规则、干净对照、增量与提示词注入样本。

## 本地构建

需要 JDK 17+、Maven 3.9、Node.js 22（22.12+）或 24。下面命令在项目根目录的 Bash 中执行：

```bash
(cd admin-ui && npm ci && npm test && npm run build)
mvn -B -ntp clean package
```

前端构建输出在 `admin-ui/dist/`，Maven 随后自动把它打入可执行 JAR 的静态资源目录。本机和生产镜像均由同一个 JAR 提供前后端。

## V0：在合成样本上运行

在项目根目录执行以下命令（Windows PowerShell 可将其写成一行）。离线回放不需要 GitHub、模型账号或管理账号：

```bash
java -jar target/pr-review-agent-0.1.0.jar \
  --review-dir src/test/resources/quality/r5-before-tests \
  --fixture-response src/test/resources/quality/r5-before-tests/response.json
```

输入目录含 `pr.json`、`files.json` 和 `snippets/`，输出为结构化评审结果。上例回放人工固定响应，只验证接入后的处理结果。要测真实模型，先确认样本可外发，注入 `V0_MODEL_BASE_URL`、`V0_MODEL_API_KEY`、`V0_MODEL_ID` 后去掉 `--fixture-response`。V1 服务通过管理页配置模型；这三个变量只用于 V0。

## 使用管理页

在「评审规范 → 管理规则」中可以新增、编辑或删除全局规则（最多 20 条），并查看每条规则的触发数与被丢弃数。初始提供 R1 至 R6，自定义规则从 R7 起编号。各仓库还可在目标分支 `.pr-review/rules/*.md` 维护团队专属规则（须写明「判为问题」「不判为问题」「默认严重度（P0/P1/P2）」三项，缺项不加载并记录警告日志；评审时只读取目标分支已合并版本，防止 PR/MR 自带放行规则）。在「仓库接入」选择 GitHub 或 GitLab，填入令牌并点击「连接」，再搜索并开启要评审的仓库。后台负责生成和加密保存 Webhook Secret。自动配置权限不足时，在该仓库下方复制 Webhook 地址和 Secret，按提示手动配置。删除所有全局规则且仓库无专属规则时，新评审会记录「未配置评审规则」并跳过模型调用。

通过部署域名的 HTTPS 根路径访问。登录后设置兼容 OpenAI Chat Completions 的模型服务根地址（例如 `https://api.example.org/v1`）、模型 ID、API Key，先测试连通再保存。不要在地址中嵌入密钥或附加 `/chat/completions`。更换服务或密钥会在下一次评审生效；留空保留已存密钥。

通知方式为邮件，首次部署为"未配置"，此时只在 PR 上发评论、不额外提醒。在页面填写 SMTP 服务器、端口、发件邮箱、账号、密码或授权码、连接安全方式和收件邮箱。账号留空表示无需认证；密码保存后只显示已设置，留空保留原值。所有 SMTP 参数都从页面配置，保存后下一次评审生效，无需重启。通知逐条列出本次全部问题和修改建议（不含证据代码行），保存前可用「发送测试通知」验证当前填写的配置，测试失败仍可保存。评审记录可查看每次的状态、耗时、完整意见及丢弃原因。

## 目录

| 位置 | 职责 |
| --- | --- |
| `src/main/java/dev/prreview/` | 接收 webhook、任务队列、平台适配、只读检出、模型评审、意见校验、管理与通知 |
| `src/main/resources/workspace-default/` | 首次启动复制到数据卷的六条规则与评审说明 |
| `admin-ui/` | React + Ant Design 单人管理页 |
| `src/test/` | 后端测试与合成样本，无生产凭据 |
| `compose.yaml`、`deploy/` | Linux 单实例配置和 Nginx 示例 |
