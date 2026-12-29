package com.zhku.knowledge.ruleagent;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 内存态学生持久化会话仓储：与 {@link JdbcStudentRuleSessionRepository} 语义一致，
 * 供无数据库单元测试与轻量 HTTP 夹具复用。
 */
public final class InMemoryStudentRuleSessionRepository implements StudentRuleSessionRepository {

    private record MutableSession(
            UUID sessionId,
            UUID ownerActorId,
            String title,
            boolean userRenamed,
            long version,
            Instant lastActivityAt,
            Instant createdAt,
            Instant updatedAt) {
    }

    private record ItemLink(UUID taskId, UUID sessionId, UUID ownerActorId, long seq, Instant createdAt) {
    }

    private final Object monitor = new Object();
    private final Map<UUID, MutableSession> sessions = new LinkedHashMap<>();
    private final Map<UUID, ItemLink> itemsByTask = new LinkedHashMap<>();
    private final AtomicLong seqGen = new AtomicLong(1L);
    private final RuleAgentTaskStateRepository taskRepository;

    public InMemoryStudentRuleSessionRepository(RuleAgentTaskStateRepository taskRepository) {
        this.taskRepository = Objects.requireNonNull(taskRepository, "taskRepository 不能为空");
        if (taskRepository instanceof InMemoryRuleAgentTaskStateRepository mem) {
            mem.setSessionBinder((ownerActorId, taskId, question, targetSessionId, now) -> {
                if (targetSessionId != null) {
                    if (!attachTaskIfExists(ownerActorId, targetSessionId, taskId, question, now)) {
                        throw new RuleAgentTaskStore.Failure(RuleAgentTaskStore.Code.NOT_AVAILABLE);
                    }
                } else {
                    createAndAttachTask(ownerActorId, taskId, question, now);
                }
            });
        }
    }

    @Override
    public SessionSummary createSession(UUID ownerActorId, String title, Instant now) {
        Objects.requireNonNull(ownerActorId);
        Objects.requireNonNull(now);
        String normalized = StudentRuleSessionRepository.normalizeTitle(title, true);
        boolean userRenamed = title != null && !title.isBlank() && !DEFAULT_TITLE.equals(normalized);
        UUID sessionId = UUID.randomUUID();
        synchronized (monitor) {
            MutableSession saved = new MutableSession(sessionId, ownerActorId, normalized, userRenamed, 0L, now, now, now);
            sessions.put(sessionId, saved);
            return toSummary(saved);
        }
    }

    @Override
    public SessionPage listSessions(UUID ownerActorId, int limit, String cursor) {
        Objects.requireNonNull(ownerActorId);
        int bounded = Math.max(1, Math.min(MAX_PAGE_SIZE, limit));
        Instant cursorTime = null;
        UUID cursorId = null;
        if (cursor != null && !cursor.isBlank()) {
            try {
                String decoded = new String(java.util.Base64.getUrlDecoder().decode(cursor),
                        java.nio.charset.StandardCharsets.UTF_8);
                String[] parts = decoded.split(":", 3);
                if (parts.length != 3) {
                    throw new Failure(FailureCode.INVALID_INPUT);
                }
                long epochMilli = Long.parseLong(parts[0]);
                int nano = Integer.parseInt(parts[1]);
                cursorTime = Instant.ofEpochSecond(Math.floorDiv(epochMilli, 1000L), nano);
                cursorId = UUID.fromString(parts[2]);
            } catch (IllegalArgumentException invalid) {
                throw new Failure(FailureCode.INVALID_INPUT);
            }
        }
        final Instant ct = cursorTime;
        final UUID cid = cursorId;
        Comparator<MutableSession> order = Comparator
                .comparing(MutableSession::lastActivityAt).reversed()
                .thenComparing(Comparator.comparing(MutableSession::sessionId).reversed());
        synchronized (monitor) {
            List<MutableSession> matched = sessions.values().stream()
                    .filter(s -> s.ownerActorId().equals(ownerActorId))
                    .filter(s -> ct == null
                            || s.lastActivityAt().isBefore(ct)
                            || (s.lastActivityAt().equals(ct) && s.sessionId().compareTo(cid) < 0))
                    .sorted(order)
                    .limit(bounded + 1L)
                    .toList();
            if (matched.size() <= bounded) {
                return new SessionPage(matched.stream().map(this::toSummary).toList(), null);
            }
            List<SessionSummary> page = matched.subList(0, bounded).stream().map(this::toSummary).toList();
            SessionSummary last = page.getLast();
            return new SessionPage(page, JdbcStudentRuleSessionRepository.encodeCursor(last.lastActivityAt(), last.sessionId()));
        }
    }

    @Override
    public Optional<SessionSummary> findSummary(UUID ownerActorId, UUID sessionId) {
        Objects.requireNonNull(ownerActorId);
        Objects.requireNonNull(sessionId);
        synchronized (monitor) {
            MutableSession s = sessions.get(sessionId);
            if (s == null || !s.ownerActorId().equals(ownerActorId)) {
                return Optional.empty();
            }
            return Optional.of(toSummary(s));
        }
    }

    @Override
    public Optional<SessionDetail> findDetail(UUID ownerActorId, UUID sessionId) {
        Objects.requireNonNull(ownerActorId);
        Objects.requireNonNull(sessionId);
        List<ItemLink> links;
        SessionSummary summary;
        synchronized (monitor) {
            MutableSession s = sessions.get(sessionId);
            if (s == null || !s.ownerActorId().equals(ownerActorId)) {
                return Optional.empty();
            }
            summary = toSummary(s);
            links = itemsByTask.values().stream()
                    .filter(i -> i.sessionId().equals(sessionId) && i.ownerActorId().equals(ownerActorId))
                    .sorted(Comparator.comparing(ItemLink::createdAt).thenComparingLong(ItemLink::seq))
                    .toList();
        }
        List<SessionTaskRow> rows = new ArrayList<>(links.size());
        for (ItemLink link : links) {
            toTaskRow(link, ownerActorId).ifPresent(rows::add);
        }
        return Optional.of(new SessionDetail(summary, rows));
    }

    @Override
    public SessionSummary renameSession(UUID ownerActorId, UUID sessionId, String title, Long expectedVersion, Instant now) {
        Objects.requireNonNull(ownerActorId);
        Objects.requireNonNull(sessionId);
        Objects.requireNonNull(now);
        String normalized = StudentRuleSessionRepository.normalizeTitle(title, false);
        synchronized (monitor) {
            MutableSession s = sessions.get(sessionId);
            if (s == null || !s.ownerActorId().equals(ownerActorId)) {
                throw new Failure(FailureCode.NOT_AVAILABLE);
            }
            if (expectedVersion != null) {
                if (expectedVersion < 0) {
                    throw new Failure(FailureCode.INVALID_INPUT);
                }
                if (s.version() != expectedVersion) {
                    throw new Failure(FailureCode.CONFLICT);
                }
            }
            MutableSession next = new MutableSession(
                    s.sessionId(), s.ownerActorId(), normalized, true, s.version() + 1,
                    s.lastActivityAt(), s.createdAt(), now);
            sessions.put(sessionId, next);
            return toSummary(next);
        }
    }

    @Override
    public boolean deleteSession(UUID ownerActorId, UUID sessionId) {
        Objects.requireNonNull(ownerActorId);
        Objects.requireNonNull(sessionId);
        synchronized (monitor) {
            MutableSession s = sessions.get(sessionId);
            if (s == null || !s.ownerActorId().equals(ownerActorId)) {
                return false;
            }
            sessions.remove(sessionId);
            itemsByTask.entrySet().removeIf(entry -> entry.getValue().sessionId().equals(sessionId));
            return true;
        }
    }

    @Override
    public boolean attachTaskIfExists(UUID ownerActorId, UUID sessionId, UUID taskId, String question, Instant now) {
        Objects.requireNonNull(ownerActorId);
        Objects.requireNonNull(sessionId);
        Objects.requireNonNull(taskId);
        Objects.requireNonNull(now);
        String autoTitle = StudentRuleSessionRepository.deriveAutoTitle(question);
        synchronized (monitor) {
            MutableSession s = sessions.get(sessionId);
            if (s == null || !s.ownerActorId().equals(ownerActorId)) {
                return false;
            }
            String nextTitle = (!s.userRenamed() && DEFAULT_TITLE.equals(s.title())) ? autoTitle : s.title();
            MutableSession next = new MutableSession(
                    s.sessionId(), s.ownerActorId(), nextTitle, s.userRenamed(), s.version(),
                    now, s.createdAt(), now);
            sessions.put(sessionId, next);
            if (itemsByTask.containsKey(taskId)) {
                return false;
            }
            itemsByTask.put(taskId, new ItemLink(taskId, sessionId, ownerActorId, seqGen.getAndIncrement(), now));
            return true;
        }
    }

    @Override
    public SessionSummary createAndAttachTask(UUID ownerActorId, UUID taskId, String question, Instant now) {
        Objects.requireNonNull(ownerActorId);
        Objects.requireNonNull(taskId);
        Objects.requireNonNull(now);
        String autoTitle = StudentRuleSessionRepository.deriveAutoTitle(question);
        UUID sessionId = UUID.randomUUID();
        synchronized (monitor) {
            MutableSession saved = new MutableSession(sessionId, ownerActorId, autoTitle, false, 0L, now, now, now);
            sessions.put(sessionId, saved);
            itemsByTask.putIfAbsent(taskId, new ItemLink(taskId, sessionId, ownerActorId, seqGen.getAndIncrement(), now));
            return toSummary(saved);
        }
    }

    @Override
    public Optional<SessionTaskRow> findOwnedItem(UUID ownerActorId, UUID sessionId, UUID taskId) {
        Objects.requireNonNull(ownerActorId);
        Objects.requireNonNull(sessionId);
        Objects.requireNonNull(taskId);
        ItemLink link;
        synchronized (monitor) {
            MutableSession s = sessions.get(sessionId);
            link = itemsByTask.get(taskId);
            if (s == null || !s.ownerActorId().equals(ownerActorId)
                    || link == null || !link.sessionId().equals(sessionId)
                    || !link.ownerActorId().equals(ownerActorId)) {
                return Optional.empty();
            }
        }
        return toTaskRow(link, ownerActorId);
    }

    @Override
    public Optional<UUID> findSessionIdByTaskId(UUID ownerActorId, UUID taskId) {
        Objects.requireNonNull(ownerActorId);
        Objects.requireNonNull(taskId);
        synchronized (monitor) {
            ItemLink link = itemsByTask.get(taskId);
            if (link == null || !link.ownerActorId().equals(ownerActorId)) {
                return Optional.empty();
            }
            MutableSession s = sessions.get(link.sessionId());
            if (s == null || !s.ownerActorId().equals(ownerActorId)) {
                return Optional.empty();
            }
            return Optional.of(link.sessionId());
        }
    }

    private Optional<SessionTaskRow> toTaskRow(ItemLink link, UUID ownerActorId) {
        return taskRepository.findTaskForExecution(link.taskId())
                .filter(task -> task.owner().actorId().equals(ownerActorId))
                .map(task -> new SessionTaskRow(
                        task.taskId(),
                        task.owner(),
                        task.question(),
                        task.status(),
                        task.turnId(),
                        task.runId(),
                        task.snapshotVersion(),
                        task.snapshot(),
                        task.expiresAt(),
                        link.createdAt(),
                        link.createdAt(),
                        link.seq()));
    }

    private SessionSummary toSummary(MutableSession s) {
        long count = itemsByTask.values().stream()
                .filter(i -> i.sessionId().equals(s.sessionId()))
                .count();
        return new SessionSummary(
                s.sessionId(), s.title(), s.userRenamed(), s.version(), count,
                s.lastActivityAt(), s.createdAt(), s.updatedAt());
    }
}
