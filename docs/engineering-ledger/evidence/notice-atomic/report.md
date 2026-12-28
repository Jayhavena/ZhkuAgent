# 选课通知索引发布

PG 16.4、pgvector 0.8.7、pg_trgm 1.6。独立临时数据库执行仓库 V1–V35 全部现存 SQL（按编号直接执行，无 Flyway 历史表）。基线 b3f570c 的 NoticeGovernancePublisher.publish 已公开但索引条数为 0。配置 CourseNoticeIndex 后，合成来源在向量计算时保持 INDEXING 和 INTERNAL_ONLY。注入异常，旧来源仍被实际 PgHybridRuleRetriever 命中。重试后只召回新来源，旧通知被替代，失败草稿保持内部状态。使用固定 1024 维替身，无模型质量结论。
本机管理员需要显式提供与实际数据源、ACTIVE profile、切分版本和嵌入客户端对应的 CourseNoticeIndex Bean。未提供时拒绝通知发布，不自动连外部模型。首次核验在治理服务入口，HTTP 层另测。见独立恢复包内的脚本和日志。
