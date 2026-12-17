```mermaid
flowchart TD
    Event["GitHub PR / GitLab MR<br/>创建、重新打开、更新提交或变更目标分支"]
    Intake["Webhook 验签并检查仓库与事件<br/>任务去重、排队"]
    Prepare["确定全量或增量评审范围<br/>只读检出代码，加载规则快照"]
    Global["管理后台配置的全局规则"]
    TeamRules["目标分支的仓库专属规则"]
    Event --> Intake --> Prepare
    Global --> Prepare
    TeamRules --> Prepare

    Prepare --> FirstReview["按需并行初审<br/>安全 · 测试覆盖 · 风格与聚焦 · 仓库专属规则<br/>个别维度失败时保留已完成的结果"]
    FirstReview --> Filter["校验候选意见的规则、位置和证据<br/>去重并对输出脱敏"]
    Filter --> HasCandidates{"有待复审的模型意见？"}
    HasCandidates -->|有| Verify["独立复审 Agent 逐条核对规则、事实和修改建议<br/>使用脱敏后的只读工具结果"]
    Verify --> Verdict{"复审结论与证据校验"}
    Verdict -->|三项通过且证据匹配| Ready["保留可发布意见"]
    Verdict -->|规则不适用或事实不成立| Rejected["驳回该意见"]
    Verdict -->|首次发现建议不通过且可修正| Fix["生成或采用修正建议<br/>再独立复审一次"]
    Fix --> Verify
    Verdict -->|证据不足、结论冲突或仍无可用建议| Partial["记录未通过原因<br/>评审标为部分完成"]
    Verdict -->|可局部处理的复审失败| Partial
    Prepare --> R2["程序识别 R2 敏感文件<br/>只检查路径，直接生成文件级意见"]
    R2 --> Ready

    HasCandidates -->|无| Publish
    Ready --> Publish["再次确认 PR / MR 状态与提交<br/>发布已确认的行内意见，更新总结评论"]
    Rejected --> Publish
    Partial --> Publish
    FirstReview -->|全局模型错误或初审全部失败| Failed["终止评审并记录失败原因"]
    Verdict -->|全局模型错误| Failed
    Publish -->|发布完成| Baseline{"评审完整完成？"}
    Baseline -->|是| Advance["更新增量评审基准"]
    Baseline -->|部分完成| Keep["保留上次完整评审的基准"]
    Publish -->|关闭或提交已更新| Cancel["记录取消"]
    Publish -->|发布失败| Failed

    Advance --> Archive["归档评审记录与复查记录"]
    Keep --> Archive
    Failed --> Archive
    Cancel --> Archive
    Archive --> Admin["管理后台<br/>评审记录与复查记录均支持服务端分页和筛选"]
    Archive -->|未取消且已配置渠道| Notify["发送邮件或 Webhook 通知"]
```
