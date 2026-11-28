package kz.kunde.support;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.UUID;
import kz.kunde.platform.ApiException;
import kz.kunde.platform.support.SupportCaseDirectory;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.stereotype.Service;

/** In-process adapter of {@link SupportCaseDirectory}: the only code outside consumer flows that touches support tables. */
@Service
public class JdbcSupportCaseDirectory implements SupportCaseDirectory {
    private static final RowMapper<Case> CASE = (rs, row) -> new Case(rs.getObject("id", UUID.class),
            rs.getObject("subject_id", UUID.class), rs.getString("category"), rs.getString("message"),
            rs.getString("status"), rs.getObject("created_at", OffsetDateTime.class));

    private static final int MAX_OPEN_PER_ORDER = 3;
    private static final String HOME_COLUMNS = """
            id, home_booking_id, category, home_reason, message, status, home_decision, home_decision_note, created_at,
            home_resolved_at, home_version
            """;
    private static final String HOME_CASE = "select " + HOME_COLUMNS
            + " from support.cases where home_booking_id = ? and home_partner_id is not distinct from ?::uuid";
    private static final RowMapper<OrderCase> ORDER_CASE = (rs, row) -> {
        String decision = rs.getString("home_decision");
        return new OrderCase(rs.getObject("id", UUID.class), rs.getObject("home_booking_id", UUID.class),
                OrderCaseKind.valueOf(rs.getString("category").substring("HOME_".length())),
                OrderCaseReason.valueOf(rs.getString("home_reason")), rs.getString("message"), rs.getString("status"),
                decision == null ? null : OrderCaseDecision.valueOf(decision), rs.getString("home_decision_note"),
                rs.getObject("created_at", OffsetDateTime.class), rs.getObject("home_resolved_at", OffsetDateTime.class),
                rs.getLong("home_version"));
    };
    private static final RowMapper<OrderCaseMessage> ORDER_MESSAGE = (rs, row) -> new OrderCaseMessage(
            rs.getObject("id", UUID.class), OrderCaseRole.valueOf(rs.getString("actor_role")), rs.getString("message"),
            rs.getObject("created_at", OffsetDateTime.class));

    private final JdbcTemplate db;

    public JdbcSupportCaseDirectory(JdbcTemplate db) {
        this.db = db;
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public OrderCaseOpened openHomeCase(HomeOrder order, UUID city, UUID owner, String key, OrderCaseKind kind, OrderCaseReason reason,
            String description) {
        if (key == null || !key.matches("[A-Za-z0-9_-]{16,64}")) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_IDEMPOTENCY_KEY", "Invalid Idempotency-Key");
        }
        String text = note(description);
        String category = "HOME_" + kind.name();
        String hash = SupportCaseService.sha256(category + "\n" + order.id() + "\n" + order.partner() + "\n" + reason + "\n" + text);
        db.query("select pg_advisory_xact_lock(hashtext(?), hashtext(?))", (RowCallbackHandler) rs -> {},
                "support.cases.open", owner.toString());
        var previous = db.query("select id, request_sha256 from support.cases where owner_user_id = ? and idempotency_key = ?",
                (rs, row) -> new Object[] {rs.getObject(1, UUID.class), rs.getString(2)}, owner, key).stream().findFirst();
        if (previous.isPresent()) {
            var entry = previous.get();
            if (!hash.equals(entry[1])) {
                throw new ApiException(HttpStatus.CONFLICT, "IDEMPOTENCY_KEY_REUSED", "Idempotency-Key was used for another request");
            }
            return new OrderCaseOpened(orderCase(order, (UUID) entry[0], false), false);
        }
        // The order's booking row is locked by the caller, so the two counters below cannot race with another opener of this order.
        if (Boolean.TRUE.equals(db.queryForObject("""
                select exists (select 1 from support.cases where home_booking_id = ? and home_reason = ? and status <> 'RESOLVED')
                """, Boolean.class, order.id(), reason.name()))) {
            throw new ApiException(HttpStatus.CONFLICT, "ORDER_CASE_ALREADY_OPEN", "This order has an open case of the same kind");
        }
        int openForOrder = db.queryForObject("select count(*) from support.cases where home_booking_id = ? and status <> 'RESOLVED'",
                Integer.class, order.id());
        if (openForOrder >= MAX_OPEN_PER_ORDER) {
            throw new ApiException(HttpStatus.CONFLICT, "ORDER_CASE_LIMIT_REACHED", "Too many open cases for this order");
        }
        int activeCount = db.queryForObject("select count(*) from support.cases where owner_user_id = ? and status <> 'RESOLVED'",
                Integer.class, owner);
        if (activeCount >= SupportCaseService.MAX_ACTIVE_CASES) {
            throw new ApiException(HttpStatus.CONFLICT, "CASE_LIMIT_REACHED", "Too many open support cases");
        }
        UUID id = db.queryForObject("""
                insert into support.cases (owner_user_id, category, message, idempotency_key, request_sha256, home_booking_id, home_partner_id,
                                           home_reason, home_city_id)
                values (?, ?, ?, ?, ?, ?, ?, ?, ?) returning id
                """, UUID.class, owner, category, text, key, hash, order.id(), order.partner(), reason.name(), city);
        homeEvent(id, owner, "CREATED", OrderCaseRole.CUSTOMER);
        return new OrderCaseOpened(orderCase(order, id, false), true);
    }

    @Override
    public boolean homeCaseKeyUsed(UUID owner, String key) {
        return key != null && Boolean.TRUE.equals(db.queryForObject(
                "select exists (select 1 from support.cases where owner_user_id = ? and idempotency_key = ? and home_booking_id is not null)",
                Boolean.class, owner, key));
    }

    @Override
    public Set<HomeOrder> homeOrdersWithCases(List<HomeOrder> orders) {
        if (orders.isEmpty()) {
            return Set.of();
        }
        String ids = orders.stream().map(order -> order.id().toString()).collect(Collectors.joining(",", "{", "}"));
        Set<HomeOrder> allowed = Set.copyOf(orders);
        return db.query("""
                select distinct home_booking_id, home_partner_id from support.cases where home_booking_id = any(?::uuid[])
                """, (rs, n) -> new HomeOrder(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class)), ids)
                .stream().filter(allowed::contains).collect(Collectors.toUnmodifiableSet());
    }

    @Override
    public List<OrderCaseSummary> homeCases(HomeOrder order, UUID viewer) {
        var items = db.query(HOME_CASE + " order by created_at desc, id limit 100", ORDER_CASE, order.id(), order.partner());
        var unread = new java.util.HashSet<>(db.queryForList("""
                select distinct e.case_id from support.case_events e
                join support.cases c on c.id = e.case_id
                left join support.case_reads seen on seen.case_id = c.id and seen.viewer_id = ?
                where c.home_booking_id = ? and c.home_partner_id is not distinct from ?::uuid
                  and e.id > coalesce(seen.last_event_id, 0) and e.actor_user_id is distinct from ?::uuid
                """, UUID.class, viewer, order.id(), order.partner(), viewer));
        return items.stream().map(item -> new OrderCaseSummary(item, unread.contains(item.id()))).toList();
    }

    private record StoredEvent(long id, OrderCaseEvent event) {}

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public OrderCaseDetail homeCase(HomeOrder order, UUID id, UUID viewer) {
        OrderCase item = orderCase(order, id, true);
        List<OrderCaseMessage> replies = db.query("""
                select id, actor_role, message, created_at from support.case_messages where case_id = ? order by created_at, id
                """, ORDER_MESSAGE, id);
        var events = db.query("""
                select id, event_type, actor_role, occurred_at from support.case_events where case_id = ? order by id
                """, (rs, row) -> new StoredEvent(rs.getLong(1), new OrderCaseEvent(rs.getString(2),
                rs.getString(3) == null ? null : OrderCaseRole.valueOf(rs.getString(3)), rs.getObject(4, OffsetDateTime.class))), id);
        if (!events.isEmpty()) {
            db.update("""
                    insert into support.case_reads (case_id, viewer_id, last_event_id) values (?, ?, ?)
                    on conflict (case_id, viewer_id) do update
                    set last_event_id = greatest(support.case_reads.last_event_id, excluded.last_event_id)
                    """, id, viewer, events.getLast().id());
        }
        return new OrderCaseDetail(item, replies, events.stream().map(StoredEvent::event).toList());
    }

    @Override
    public OrderCase homeCaseSummary(HomeOrder order, UUID id) {
        return orderCase(order, id, false);
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public OrderCaseReplied replyHomeCase(HomeOrder order, UUID id, UUID actor, OrderCaseRole role, String key, String message) {
        OrderCase item = orderCase(order, id, true);
        if (key == null || !key.matches("[A-Za-z0-9_-]{16,64}")) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_IDEMPOTENCY_KEY", "Invalid Idempotency-Key");
        }
        String text = note(message);
        var replay = db.query("""
                select id, actor_role, message, created_at from support.case_messages where case_id = ? and actor_user_id = ? and request_key = ?
                """, ORDER_MESSAGE, id, actor, key).stream().findFirst();
        if (replay.isPresent()) {
            OrderCaseMessage previous = replay.get();
            if (previous.role() != role || !previous.message().equals(text)) {
                throw new ApiException(HttpStatus.CONFLICT, "IDEMPOTENCY_KEY_REUSED", "Idempotency-Key was used for another reply");
            }
            return new OrderCaseReplied(previous, false);
        }
        if ("RESOLVED".equals(item.status())) {
            throw new ApiException(HttpStatus.CONFLICT, "ORDER_CASE_CLOSED", "The case is closed");
        }
        int count = db.queryForObject("select count(*) from support.case_messages where case_id = ?", Integer.class, id);
        if (count >= 100) {
            throw new ApiException(HttpStatus.CONFLICT, "ORDER_CASE_REPLY_LIMIT", "The case has reached its reply limit");
        }
        OrderCaseMessage reply = db.query("""
                insert into support.case_messages (case_id, actor_user_id, actor_role, message, request_key, created_at)
                values (?, ?, ?, ?, ?, clock_timestamp())
                returning id, actor_role, message, created_at
                """, ORDER_MESSAGE, id, actor, role.name(), text, key).getFirst();
        db.update("update support.cases set updated_at = now(), home_version = home_version + 1 where id = ?", id);
        homeEvent(id, actor, "REPLIED", role);
        return new OrderCaseReplied(reply, true);
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public OrderCaseDecided decideHomeCase(HomeOrder order, UUID id, UUID actor, OrderCaseDecision decision, String note, long expectedVersion) {
        OrderCase current = orderCase(order, id, true);
        String text = note(note);
        if ("RESOLVED".equals(current.status())) {
            if (current.decision() == decision && text.equals(current.decisionNote())) {
                return new OrderCaseDecided(current, false);
            }
            throw new ApiException(HttpStatus.CONFLICT, "ORDER_CASE_CLOSED", "The case already has a decision");
        }
        if (current.version() != expectedVersion) {
            throw new ApiException(HttpStatus.CONFLICT, "ORDER_CASE_VERSION_CONFLICT", "Reload the case before deciding");
        }
        db.update("""
                update support.cases set status = 'RESOLVED', home_decision = ?, home_decision_note = ?,
                    home_resolved_at = now(), updated_at = now(), home_version = home_version + 1 where id = ?
                """, decision.name(), text, id);
        homeEvent(id, actor, "RESOLVED", OrderCaseRole.ADMIN);
        return new OrderCaseDecided(orderCase(order, id, false), true);
    }

    @Override
    @Transactional(readOnly = true)
    public List<OrderCase> homeCaseQueue(HomeCaseQuery query, int limit, int offset) {
        var args = new java.util.ArrayList<Object>();
        var where = new StringBuilder("where home_booking_id is not null");
        if (query.status() != null) {
            where.append(" and status = ?");
            args.add(query.status());
        }
        if (query.kind() != null) {
            where.append(" and category = ?");
            args.add("HOME_" + query.kind().name());
        }
        if (query.reason() != null) {
            where.append(" and home_reason = ?");
            args.add(query.reason().name());
        }
        if (query.city() != null) {
            where.append(" and home_city_id = ?");
            args.add(query.city());
        }
        if (query.from() != null) {
            where.append(" and created_at >= ?");
            args.add(query.from());
        }
        if (query.to() != null) {
            where.append(" and created_at < ?");
            args.add(query.to());
        }
        if (query.text() != null && !query.text().isBlank()) {
            String needle = query.text().strip();
            where.append(" and (home_booking_id::text = ? or id::text = ? or message ilike ? escape '\\')");
            args.add(needle);
            args.add(needle);
            args.add("%" + needle.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%");
        }
        args.add(limit);
        args.add(offset);
        return db.query("select " + HOME_COLUMNS + " from support.cases " + where
                + " order by (status <> 'RESOLVED') desc, created_at, id limit ? offset ?", ORDER_CASE, args.toArray());
    }

    @Override
    @Transactional(readOnly = true)
    public HomeCaseStats homeCaseStats(UUID city, OffsetDateTime from, OffsetDateTime to) {
        return db.queryForObject("""
                select count(*) filter (where status <> 'RESOLVED'), count(*) filter (where created_at >= ? and created_at < ?)
                from support.cases where home_booking_id is not null and (?::uuid is null or home_city_id = ?::uuid)
                """, (rs, n) -> new HomeCaseStats(rs.getLong(1), rs.getLong(2)), from, to, city, city);
    }

    @Override
    @Transactional(readOnly = true)
    public List<HomeCaseProblem> openHomeCaseOrders(UUID city, int limit) {
        return db.query("""
                select home_booking_id, min(created_at) as since from support.cases
                where home_booking_id is not null and status <> 'RESOLVED' and (?::uuid is null or home_city_id = ?::uuid)
                group by home_booking_id order by 2, 1 limit ?
                """, (rs, n) -> new HomeCaseProblem(rs.getObject(1, UUID.class), rs.getObject(2, OffsetDateTime.class)), city, city, limit);
    }

    private OrderCase orderCase(HomeOrder order, UUID id, boolean lock) {
        return db.query(HOME_CASE + " and id = ?" + (lock ? " for update" : ""), ORDER_CASE, order.id(), order.partner(), id).stream().findFirst()
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "ORDER_CASE_NOT_FOUND", "Case not found"));
    }

    private void homeEvent(UUID id, UUID actor, String type, OrderCaseRole role) {
        db.update("insert into support.case_events (case_id, event_type, actor_user_id, actor_role) values (?, ?, ?, ?)", id, type, actor, role.name());
    }

    private static String note(String message) {
        String text = message == null ? "" : message.strip();
        if (text.isEmpty() || text.length() > 2000) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_CASE_MESSAGE", "Message must be 1-2000 characters");
        }
        return text;
    }

    /** Column is chosen from a closed enum, never from input. */
    private static String column(Subject subject) {
        return switch (subject) {
            case RIDE -> "ride_id";
            case DELIVERY -> "delivery_id";
        };
    }

    private static String select(Subject subject) {
        return "select id, " + column(subject) + " as subject_id, category, message, status, created_at from support.cases where "
                + column(subject) + " is not null";
    }

    @Override
    public List<Case> list(Subject subject, int limit) {
        return db.query(select(subject) + " order by (status <> 'RESOLVED') desc, created_at desc, id limit ?", CASE, limit);
    }

    @Override
    public Optional<Case> find(Subject subject, UUID caseId) {
        return db.query(select(subject) + " and id = ?", CASE, caseId).stream().findFirst();
    }

    @Override
    public Optional<Case> resolve(Subject subject, UUID caseId, UUID reviewer) {
        Optional<Case> current = db.query(select(subject) + " and id = ? for update", CASE, caseId).stream().findFirst();
        if (current.isEmpty() || "RESOLVED".equals(current.get().status())) {
            return current;
        }
        db.update("update support.cases set status = 'RESOLVED', updated_at = statement_timestamp() where id = ?", caseId);
        db.update("insert into support.case_events (case_id, event_type, actor_user_id) values (?, 'RESOLVED', ?)", caseId, reviewer);
        Case c = current.get();
        return Optional.of(new Case(c.id(), c.subjectId(), c.category(), c.message(), "RESOLVED", c.createdAt()));
    }

    @Override
    public List<CaseEvent> events(Subject subject, UUID caseId, int limit) {
        if (find(subject, caseId).isEmpty()) {
            return List.of();
        }
        return db.query("""
                select event_type, actor_user_id, occurred_at from support.case_events
                where case_id = ? order by id limit ?
                """, (rs, row) -> new CaseEvent(rs.getString(1), rs.getObject(2, UUID.class),
                        rs.getObject(3, OffsetDateTime.class)), caseId, limit);
    }
}
