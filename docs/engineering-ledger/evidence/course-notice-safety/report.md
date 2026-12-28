# B 组选课通知安全性离线核验

基线 9cd05e395aa2430c0733d24a075940eb250b44a4。所有通知、学院和窗口均为合成数据。没有使用账号、模型、真实学生或手册语料。

- B2-SCOPE。NoticeScopeSafetyTest 在内存 H2 执行实际 JDBC 写入和读取。旧代码跨学院替换没有抛错。修改后拒绝替换，旧记录完整保留。同范围更正成功，重复 ID 写入失败会回滚旧版状态。CurrentNoticeFinder 对生效前、起点、截止前、截止点符合左闭右开。
- B2-TIME。NoticeVisibilitySqlTest 固定同一事务时间，先提取原来源发布、可见和权利三项条件运行，再在同一夹具运行新增条件。前者可见 9 项，后者仅返回 1 和 2。该结果仅针对 SQL 片段，未运行向量算子和整条检索 SQL。
- Java 21 独立编译，JUnit Platform 1.11.4、H2 2.3.232、AssertJ 3.26.3。运行上述两类及 CurrentNoticeFinderTest、PublishedNoticeTest、NoticeEvidenceOriginTest、CourseSelectionNoticeServiceTest、RuleHybridFusionAndConflictTest，共 22 项通过。旧问答服务的测试不代表正式学生入口。
- Maven 无法解析 Spring Boot 父 POM，未跑全量回归。未验证 PostgreSQL 行锁并发和 pgvector、管理端上传审核、正式 /rules、物理原页、真实问题或模型。真实通知候选含多对象和窗口，未导入。上述结果不能换算为线上准确率。

尚未解决跨学期通用归档、同范围提前发布未来版本、学生身份与学院匹配、撤回及 ADR-024 全链路切换。旧通知表的唯一键未变，范围差异将拒绝发布。来源发布时间不等同于学校落款时间。
