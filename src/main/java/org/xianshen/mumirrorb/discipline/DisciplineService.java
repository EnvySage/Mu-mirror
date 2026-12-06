package org.xianshen.mumirrorb.discipline;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.xianshen.mumirrorb.common.exception.BusinessException;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;

@Service
public class DisciplineService {
    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private final DisciplineStore store;
    private final Supplier<OffsetDateTime> clock;

    @Autowired
    public DisciplineService(DisciplineStore store) {
        this(store, store::actualTime);
    }

    DisciplineService(DisciplineStore store, Supplier<OffsetDateTime> clock) {
        this.store = store;
        this.clock = clock;
    }

    public Day day(UUID user, String requestedDate) {
        LocalDate today = today(clock.get());
        LocalDate date = "today".equals(requestedDate) ? today : parseDate(requestedDate);
        if (date.isAfter(today)) throw new BusinessException(400, "不能查看未来的自律清单");
        var items = store.items(user, date, null).stream().filter(item -> !item.skipped()).toList();
        return new Day(date, today, date.equals(today), items.stream().filter(Item::completed).count(), items.size(), items);
    }

    public Brief brief(UUID user, String requestedStart, String requestedEnd) {
        LocalDate today = today(clock.get());
        LocalDate end = requestedEnd == null || requestedEnd.isBlank() ? today : parseDate(requestedEnd);
        LocalDate start = requestedStart == null || requestedStart.isBlank() ? end.minusDays(29) : parseDate(requestedStart);
        long length = ChronoUnit.DAYS.between(start, end);
        if (length < 0 || length >= 366) throw new BusinessException(400, "日期范围无效或过长");
        LocalDate cappedEnd = end.isAfter(today) ? today : end;
        List<DaySummary> days = start.isAfter(cappedEnd) ? List.of() : store.summaries(user, start, cappedEnd);
        return new Brief(start, end, today, days);
    }

    @Transactional
    public Item create(UUID user, Create request) {
        if (request == null || request.repeat() == null) throw new BusinessException(400, "请选择重复方式");
        String title = validTitle(request.title());
        lock(user);
        LocalDate date = today(clock.get());
        if (request.date() != null) requireToday(date, request.date());
        Item item = new Item(UUID.randomUUID(), title, request.repeat(), false, null, false, 1);
        if (item.repeat() == Repeat.DAILY) store.startPlan(user, item.id(), date, title);
        store.save(user, date, item);
        return item;
    }

    @Transactional
    public Item change(UUID user, LocalDate date, UUID id, Change request) {
        if (request == null || request.scope() == null || request.operation() == null)
            throw new BusinessException(400, "请选择操作和生效范围");
        lock(user);
        requireToday(today(clock.get()), date);
        Item item = item(user, date, id);
        requireVersion(item, request.expectedVersion());
        String title = request.operation() == Operation.RENAME ? validTitle(request.title()) : item.title();
        if (request.scope() == Scope.FUTURE) {
            if (item.repeat() != Repeat.DAILY) throw new BusinessException(400, "仅今天的任务不能改之后的安排");
            LocalDate tomorrow = date.plusDays(1);
            store.stopPlan(user, id, tomorrow);
            if (request.operation() == Operation.RENAME) store.startPlan(user, id, tomorrow, title);
            return save(user, date, item, item.title(), item.completedAt(), false);
        }
        if (request.operation() == Operation.REMOVE) return save(user, date, item, item.title(), null, true);
        if (item.title().equals(title)) return item;
        if (item.completed() && !Boolean.TRUE.equals(request.confirmReset()))
            throw new BusinessException(409, "修改标题会清除本次勾选，请确认后保存");
        return save(user, date, item, title, null, false);
    }

    @Transactional
    public Item complete(UUID user, LocalDate date, UUID id, Boolean completed, Long expectedVersion) {
        return setCompletion(user, date, id, completed, expectedVersion, true);
    }

    @Transactional
    public Item confirmCompletion(UUID user, LocalDate date, UUID id, boolean completed, long expectedVersion) {
        return setCompletion(user, date, id, completed, expectedVersion, false);
    }

    public Item completionTarget(UUID user, LocalDate date, UUID id) {
        requireToday(today(clock.get()), date);
        return item(user, date, id);
    }

    /** Applies one batch of completion changes atomically; all-or-nothing. */
    @Transactional
    public Day applyCompletions(UUID user, LocalDate date, List<BatchTarget> targets) {
        if (targets == null || targets.isEmpty() || targets.size() > 50)
            throw new BusinessException(400, "批量勾选参数无效");
        lock(user);
        OffsetDateTime now = clock.get();
        requireToday(today(now), date);
        for (BatchTarget target : targets) {
            Item item = item(user, date, target.id());
            requireVersion(item, target.expectedVersion());
            if (item.completed() != target.completed()) {
                save(user, date, item, item.title(), target.completed() ? now : null, false);
            }
        }
        return day(user, date.toString());
    }

    private Item setCompletion(UUID user, LocalDate date, UUID id, Boolean completed, Long expectedVersion,
                               boolean allowMatchingReplay) {
        if (completed == null || expectedVersion == null || expectedVersion < 1)
            throw new BusinessException(400, "缺少目标完成状态或任务版本");
        lock(user);
        OffsetDateTime now = clock.get();
        requireToday(today(now), date);
        Item item = item(user, date, id);
        if (allowMatchingReplay && expectedVersion <= item.version() && item.completed() == completed) return item;
        requireVersion(item, expectedVersion);
        if (item.completed() == completed) return item;
        return save(user, date, item, item.title(), completed ? now : null, false);
    }

    public Item item(UUID user, LocalDate date, UUID id) {
        Objects.requireNonNull(id);
        return store.items(user, date, id).stream().filter(item -> !item.skipped()).findFirst()
                .orElseThrow(() -> new BusinessException(404, "当天没有这项自律任务"));
    }

    List<UUID> pendingOwners(UUID after) {
        return store.pendingOwners(today(clock.get()), after);
    }

    @Transactional
    public boolean archive(UUID user) {
        return store.lockOwner(user) && store.archive(user, today(clock.get()));
    }

    public static LocalDate parseDate(String value) {
        try {
            if (value != null && value.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}")) {
                LocalDate date = LocalDate.parse(value);
                if (date.getYear() > 0) return date;
            }
        } catch (DateTimeParseException ignored) { }
        throw new BusinessException(400, "日期必须为有效的 YYYY-MM-DD");
    }

    private Item save(UUID user, LocalDate date, Item original, String title, OffsetDateTime completedAt, boolean skipped) {
        var changed = new Item(original.id(), title, original.repeat(), completedAt != null, completedAt,
                skipped, original.version() + 1);
        store.save(user, date, changed);
        return changed;
    }

    private void lock(UUID user) {
        if (!store.lockOwner(user)) throw new BusinessException(401, "当前账号已不可用");
    }

    private static LocalDate today(OffsetDateTime now) {
        return now.atZoneSameInstant(ZONE).toLocalDate();
    }

    private static void requireToday(LocalDate today, LocalDate requested) {
        if (!today.equals(requested)) throw new BusinessException(409, "只有北京时间的今天可以修改，请刷新清单");
    }

    private static void requireVersion(Item item, Long expected) {
        if (expected == null || expected < 1) throw new BusinessException(400, "缺少有效的任务版本");
        if (expected != item.version()) throw new BusinessException(409, "任务已更新，请刷新后再试");
    }

    private static String validTitle(String title) {
        if (title == null || title.isBlank()) throw new BusinessException(400, "请输入任务标题");
        String trimmed = title.strip();
        if (trimmed.codePointCount(0, trimmed.length()) > 120 || trimmed.codePoints().anyMatch(Character::isISOControl))
            throw new BusinessException(400, "任务标题须为一行，最多 120 字");
        return trimmed;
    }

    public enum Repeat { DAILY, ONCE }
    public enum Scope { TODAY, FUTURE }
    public enum Operation { RENAME, REMOVE }
    public record Create(String title, Repeat repeat, LocalDate date) {}
    public record Change(Scope scope, Operation operation, String title, Long expectedVersion, Boolean confirmReset) {}
    public record Completion(Boolean completed, Long expectedVersion) {}
    public record BatchTarget(UUID id, boolean completed, long expectedVersion) {}
    public record Day(LocalDate date, LocalDate today, boolean editable, long completed, int total, List<Item> items) {}
    public record DaySummary(LocalDate date, long completed, int total) {}
    public record Brief(LocalDate start, LocalDate end, LocalDate today, List<DaySummary> days) {}
    public record Item(UUID id, String title, Repeat repeat, boolean completed, OffsetDateTime completedAt,
                       boolean skipped, long version) {}
}
