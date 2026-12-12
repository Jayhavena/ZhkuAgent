# 学生查证的记忆和 Skills

## 学生怎么用

登录后在「账号信息 → 我的记忆」保存入学年级、培养层次和回答详略。年级和培养层次可留空。详细模式默认展开「依据与原文」，简洁模式默认收起。两种模式均保留适用条件、风险和引用。清空记忆只影响之后加载的默认值，已提交的查证继续使用当时的条件。其他已打开的标签页可刷新读取修改。

在 `/rules` 输入框下方可逐项取消本次使用的资料。可以这样试用。

1. 保存 2025 级，提问「我是24级本科生，公选课挂科能申请重修吗？」。本题优先按 2024 级查证，匹配「补考与重修」。页面会让你确认是否保存资料，只有点击「保存到账户」才更新账号。
2. 查证完成后勾选「接着上一题」，输入「那要交钱吗？」。系统参考上一题的重修主题和明确条件，重新检索、核验和引用。未勾选时按独立问题处理。
3. 再问「公共选修课有什么学分要求？」可匹配「公选课学分」。也可以手选或为本题关闭技能。自动模式同时命中两个意图时回到普通查证。

本题澄清优先，其次是本题明确条件、主动关联的上一题明确条件、最后是本题勾选的默认资料。条件来自提问者，不能证明学籍或个人资格。规则识别会保守处理否定、转述、比较和代问，无法覆盖所有表达。帮别人提问时请取消自己的资料。可在回答中核对适用条件。

账号只保存三项设置。追问只参考同一登录会话内、仍有效且已完成的直接上一题。系统最多取三个校园主题词，可补充公选课类别，并读取该题明确声明或澄清的年级、培养层次、课程性质和考核状态。上一题勾选的默认资料、从更早任务继承的条件、自由文本和旧答案均不会被复制进追问。连续追问省略较多时，请重新写明主题和关键条件。

## 开发者如何添加技能

在 `knowledge/src/main/resources/skills/<name>/SKILL.md` 新建 UTF-8 文件，随服务重新构建发布。支持 [Agent Skills](https://agentskills.io/specification) 清单的文本子集，自动路由使用本项目的 `metadata` 字符串字段。下例只需创建一个文件。

```markdown
---
name: scholarship
description: 奖学金评选
metadata:
  version: "1.0.0"
  keywords: "奖学金,奖学金评选"
  requires: "申请,评选,资格,条件"
  excludes: "发放时间"
---
先核对奖学金类别、适用对象和时间范围。
分别查证参评条件、限制条款和材料要求。证据有缺口时指出缺少的依据。
```

- 必填 `name`、`description` 和非空正文。名称与目录相同，仅含小写英文字母、数字及分隔用的单个连字符，最多 64 字符，保留 `auto` 和 `off`。描述最多 1024 字符。主文件最多 8192 字节。清单可有 `license`、`compatibility`、`allowed-tools` 字符串。声明工具不授予执行权限。
- `metadata` 的键和值都用字符串。版本默认 `1.0.0`，最多 32 字符，修改规则或正文时建议递增。兼容第一版顶层三段式 `version` 和 `keywords` 数组，不能与 `metadata` 混用。
- 没有 `keywords` 时只支持手选。自动模式需要命中一个关键词，配置 `requires` 时还须命中其中一项，命中任一 `excludes` 则排除。各列表用英文逗号分隔，各最多 32 项，每项最多 40 字符。忽略大小写与空白后按子串匹配。
- 长指引可以拆分。在 `metadata` 下加 `references: "references/checks.md"`，同时在包中创建对应文件。最多三个英文逗号分隔的本地引用，每个最多 2048 字节，仅支持 `references/` 下的小写字母或数字开头、由小写字母、数字、下划线、连字符组成的文件名及 `.md` 后缀。不可指定远程资源和脚本。
- 只写查证步骤。技能共用既有混合检索、澄清、引文回填和核验流程，指引只参与模型生成与重写。选中后加载正文和引用，将版本和 SHA-256 摘要写入任务。后续恢复和重写会核对内容。加载失败、版本或摘要变化、指引挤占证据或追问主题时，按基础提示继续查证。旧任务只校验原先保存的版本。
- 在包内 `evals/routing.json` 加入形如 `[{"question":"申请奖学金需要什么条件？","expected":"scholarship"}]` 的样例，期望回退时用空串。用下方命令跑所有包的路由回归，提交前再检查手选、关闭和预算降级。详见[对照与验收记录](engineering-ledger/evidence/student-context-v2/report.md)。

```sh
mvn -pl knowledge -am -Dtest=StudentSkillsRoutingTest,StudentSkillsTest -Dsurefire.failIfNoSpecifiedTests=false test
```

## 接口与升级

在线混合查证沿用前缀 `/api/zhku/controlled-preview/v2`，仅允许当前学生访问，写操作沿用登录会话的 CSRF 令牌。先部署后端再部署前端。

| 请求 | 内容 |
| --- | --- |
| GET /memory | 返回 cohort、educationLevel、detail。无记录时前两项为空，detail 为 BRIEF |
| PUT /memory | 整体替换。cohort 为 2010 到 2039 的四位字符串，educationLevel 可选 UNDERGRADUATE、UPGRADE、GRADUATE。两项可为空，detail 必填 BRIEF 或 DETAILED |
| DELETE /memory | 删除本人记录并返回默认值 |
| GET /skills | skills 数组仅返回 name、description、version |
| POST /tasks | 可额外提交本次勾选的 cohort、educationLevel、skill 和可选 parentTaskId。skill 可用 auto、off 或技能名，省略时关闭。parentTaskId 必须是同会话内有效的 RESOLVED 任务 UUID |
| GET /tasks/{taskId}/context | 返回匹配的 skill、version、parentTaskId 和本题可确认的 suggestions。前三项可为空。无建议时 suggestions 为空对象 |

创建任务时，选项纳入幂等摘要。已受理的同一请求重试时复用原结果。新请求引用他人或另一登录会话的任务返回 404，过期或未完成返回 409。V3 快照和原文重验不变。上下文接口不可用时仍可独立查证。

在任务审计中用 `skill_id`、`skill_version` 和 `skill_digest` 定位匹配的包。`skill_applied` 表示至少一次模型提交尝试使用指引，提前澄清或预算降级时可能为假。`follow_up` 标明显式追问。账号记忆的同库迁移为 V35，独立身份库迁移为 V3。追问复用任务的 `conditions_json` 保留键，无需额外迁移。
