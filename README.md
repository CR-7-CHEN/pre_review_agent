# PR 评审助手

GitHub PR 创建或更新后，助手用 AgentScope Java 2.0.4 的 HarnessAgent 读取改动，按管理页中保存的 Markdown 评审规范生成中文意见。行级意见经过位置、证据和去重校验才回写；PR 整体问题写进同一条持续更新的总结。只发评论，不修改仓库、审批或合并，也不执行待评仓库的脚本和测试。

- [在 Linux 部署](docs/deployment.md)：Docker 单实例、HTTPS、环境变量、GitHub webhook 与通知。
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

在「评审规范 → 管理规则」中可以新增、编辑或删除规则。初始提供 R1 至 R6，自定义规则从 R7 起编号，可以写入业务约束、触发条件及例外。规则适用于所有已配置的评审仓库，每次评审开始时读取一次。保存规则不会重新触发已有 PR。删除所有规则后，新评审会记录「未配置评审规则」并跳过模型调用。

通过部署域名的 HTTPS 根路径访问。登录后设置兼容 OpenAI Chat Completions 的模型服务根地址（例如 `https://api.example.org/v1`）、模型 ID、API Key，先测试连通再保存。不要在地址中嵌入密钥或附加 `/chat/completions`。更换服务或密钥会在下一次评审生效；留空保留已存密钥。

通知方式为飞书机器人或邮件二选一，首次部署为"未配置"，此时只在 PR 上发评论、不额外提醒。选择邮件后，在页面填写 SMTP 服务器、端口、发件邮箱、账号、密码或授权码、连接安全方式和收件邮箱。账号留空表示无需认证；密码保存后只显示已设置，留空保留原值。所有 SMTP 参数都从页面配置，保存后下一次评审生效，无需重启。通知逐条列出本次全部问题和修改建议（不含证据代码行），保存前可用「发送测试通知」验证当前填写的配置，测试失败仍可保存。评审记录可查看每次的状态、耗时、完整意见及丢弃原因。

## 目录

| 位置 | 职责 |
| --- | --- |
| `src/main/java/dev/prreview/` | 接收 webhook、任务队列、平台适配、只读检出、模型评审、意见校验、管理与通知 |
| `src/main/resources/workspace-default/` | 首次启动复制到数据卷的六条规则与评审说明 |
| `admin-ui/` | React + Ant Design 单人管理页 |
| `src/test/` | 后端测试与合成样本，无生产凭据 |
| `compose.yaml`、`deploy/` | Linux 单实例配置和 Nginx 示例 |
