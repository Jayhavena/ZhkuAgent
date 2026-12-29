package com.zhku.knowledge.ruleagent;

import com.zhku.knowledge.ruleagent.RuleAgentContract.Owner;
import com.zhku.knowledge.ruleagent.RuleAgentContract.TaskSnapshot;
import com.zhku.knowledge.ruleagent.RuleAgentTaskStateRepository.DbTaskStatus;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * 学生端持久化查证会话仓储。
 *
 * <p>与短期运行态 {@link RuleAgentTaskStateRepository} 分工边界：
 * <ul>
 *   <li>运行态任务仍按 {@code (actorId, sessionNonce)} 隔离并受 15 分钟 TTL、配额与并发取消栅栏约束；</li>
 *   <li>持久化会话按已认证账号 {@code actorId} 归属，支持跨登录、跨浏览器长期保存、重命名、删除与历史回看；</li>
 *   <li>历史会话只保存会话元数据与 {@code task_id} 关联，阅读时联读任务主表并动态重验引用证据，不把历史记录当作完整多轮记忆。</li>
 * </ul>
 */
public interface StudentRuleSessionRepository {

    int DEFAULT_PAGE_SIZE = 30;
    int MAX_PAGE_SIZE = 100;
    int MAX_TITLE_LENGTH = 120;
    int AUTO_TITLE_MAX_LENGTH = 48;
    String DEFAULT_TITLE = "新查证";

    enum FailureCode {
        NOT_AVAILABLE,
        CONFLICT,
        INVALID_INPUT
    }

    final class Failure extends RuntimeException {
        public final FailureCode code;

        public Failure(FailureCode code) {
            super(code.name(), null, false, false);
            this.code = code;
        }
    }

    record SessionSummary(
            UUID sessionId,
            String title,
            boolean userRenamed,
            long version,
            long itemCount,
            Instant lastActivityAt,
            Instant createdAt,
            Instant updatedAt) {
    }

    record SessionPage(List<SessionSummary> sessions, String nextCursor) {
        public SessionPage {
            sessions = List.copyOf(sessions);
        }
    }

    record SessionTaskRow(
            UUID taskId,
            Owner owner,
            String question,
            DbTaskStatus status,
            UUID turnId,
            UUID runId,
            long snapshotVersion,
            TaskSnapshot snapshot,
            Instant expiresAt,
            Instant createdAt,
            Instant updatedAt,
            long seq) {
    }

    record SessionDetail(SessionSummary summary, List<SessionTaskRow> items) {
        public SessionDetail {
            items = List.copyOf(items);
        }
    }

    SessionSummary createSession(UUID ownerActorId, String title, Instant now);

    SessionPage listSessions(UUID ownerActorId, int limit, String cursor);

    Optional<SessionSummary> findSummary(UUID ownerActorId, UUID sessionId);

    Optional<SessionDetail> findDetail(UUID ownerActorId, UUID sessionId);

    /**
     * 校验归属后重命名会话；若传入 {@code expectedVersion}，仅在版本匹配时更新，否则抛出 {@link FailureCode#CONFLICT}。
     */
    SessionSummary renameSession(UUID ownerActorId, UUID sessionId, String title, Long expectedVersion, Instant now);

    /**
     * 硬删除指定账号拥有的会话及其全部条目关联；返回 false 表示会话不存在或不属于该账号。
     */
    boolean deleteSession(UUID ownerActorId, UUID sessionId);

    /**
     * 在创建任务成功后将任务绑定到既有会话，并原子刷新会话活动时间；
     * 若会话未由用户手动重命名且仍为默认标题，则以首问摘要自动命名。
     * 若会话已被并发删除或不属于该账号，不抛异常、不复活已删会话，返回 false。
     */
    boolean attachTaskIfExists(UUID ownerActorId, UUID sessionId, UUID taskId, String question, Instant now);

    /**
     * 若客户端未指定 {@code sessionId} 直接发起任务，自动创建会话并绑定该任务。
     */
    SessionSummary createAndAttachTask(UUID ownerActorId, UUID taskId, String question, Instant now);

    /**
     * 读取指定会话下且归属该账号的单条任务行（用于历史原文引用校验与回读）。
     */
    Optional<SessionTaskRow> findOwnedItem(UUID ownerActorId, UUID sessionId, UUID taskId);

    Optional<UUID> findSessionIdByTaskId(UUID ownerActorId, UUID taskId);

    static String normalizeTitle(String rawTitle, boolean allowDefault) {
        if (rawTitle == null || rawTitle.isBlank()) {
            if (allowDefault) {
                return DEFAULT_TITLE;
            }
            throw new Failure(FailureCode.INVALID_INPUT);
        }
        String collapsed = rawTitle.strip().replaceAll("\\s+", " ");
        if (collapsed.isEmpty() || collapsed.length() > MAX_TITLE_LENGTH || hasControlChars(collapsed)) {
            throw new Failure(FailureCode.INVALID_INPUT);
        }
        return collapsed;
    }

    static String deriveAutoTitle(String question) {
        if (question == null || question.isBlank()) {
            return DEFAULT_TITLE;
        }
        String collapsed = question.strip().replaceAll("\\s+", " ");
        if (collapsed.isEmpty()) {
            return DEFAULT_TITLE;
        }
        int cpCount = collapsed.codePointCount(0, collapsed.length());
        if (cpCount <= AUTO_TITLE_MAX_LENGTH) {
            return collapsed;
        }
        int end = collapsed.offsetByCodePoints(0, AUTO_TITLE_MAX_LENGTH);
        return collapsed.substring(0, end);
    }

    private static boolean hasControlChars(String value) {
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            if (ch < 32 || ch == 127) {
                return true;
            }
        }
        return false;
    }
}
