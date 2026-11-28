package kz.kunde.platform.support;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Contract through which a product works with the support cases that complain about its own
 * subjects. Support owns its case and case-event tables; products never touch them.
 * Today the only adapter is in-process (JDBC in the Support module); it can be replaced by a remote adapter when
 * Support is extracted. Authorization (who may read or resolve) stays in the calling product.
 */
public interface SupportCaseDirectory {
    enum Subject { RIDE, DELIVERY }

    record Case(UUID id, UUID subjectId, String category, String message, String status, OffsetDateTime createdAt) {}

    record CaseEvent(String eventType, UUID actorUserId, OffsetDateTime occurredAt) {}

    enum OrderCaseKind { COMPLAINT, WARRANTY }
    /** Reasons are chosen by the product (Home Services decides which are allowed at which order stage); Support only stores them. */
    enum OrderCaseReason { SERVICE_NOT_DELIVERED, QUALITY, DAMAGE, CONDUCT, NO_SHOW, INCOMPLETE_WORK, UNAGREED_EXTRA_COST, OTHER, DEFECT_RETURNED }
    enum OrderCaseRole { CUSTOMER, PARTNER, EXECUTOR, ADMIN }
    /** UPHELD = in favour of the customer, DISMISSED = in favour of the partner. A decision is a record: it never moves money or order status. */
    enum OrderCaseDecision { UPHELD, DISMISSED, PARTIAL, NO_ACTION }

    record HomeOrder(UUID id, UUID partner) {}

    /** {@code version} grows with every reply and decision, so a decision made on a stale screen can be refused. */
    record OrderCase(UUID id, UUID orderId, OrderCaseKind kind, OrderCaseReason reason, String description, String status,
                     OrderCaseDecision decision, String decisionNote, OffsetDateTime createdAt, OffsetDateTime resolvedAt, long version) {}

    record OrderCaseOpened(OrderCase item, boolean created) {}

    record OrderCaseMessage(UUID id, OrderCaseRole role, String message, OffsetDateTime createdAt) {}

    /** {@code created} is false for an idempotent replay, so callers notify only once. */
    record OrderCaseReplied(OrderCaseMessage message, boolean created) {}

    /** {@code changed} is false when the same decision is repeated. */
    record OrderCaseDecided(OrderCase item, boolean changed) {}

    record OrderCaseSummary(OrderCase item, boolean unread) {}

    /** Audit entry without user ids: participants see roles and times only. */
    record OrderCaseEvent(String eventType, OrderCaseRole actorRole, OffsetDateTime occurredAt) {}

    record OrderCaseDetail(OrderCase item, List<OrderCaseMessage> messages, List<OrderCaseEvent> history) {}

    record HomeCaseQuery(String status, OrderCaseKind kind, OrderCaseReason reason, UUID city, OffsetDateTime from, OffsetDateTime to, String text) {}
    record HomeCaseStats(long open, long inPeriod) {}
    record HomeCaseProblem(UUID orderId, OffsetDateTime since) {}

    OrderCaseOpened openHomeCase(HomeOrder order, UUID city, UUID owner, String key, OrderCaseKind kind, OrderCaseReason reason, String description);

    /** True when the owner already used this Idempotency-Key for any case, so a replay is judged by Support, not by the order stage. */
    boolean homeCaseKeyUsed(UUID owner, String key);

    Set<HomeOrder> homeOrdersWithCases(List<HomeOrder> orders);

    List<OrderCaseSummary> homeCases(HomeOrder order, UUID viewer);

    OrderCaseDetail homeCase(HomeOrder order, UUID caseId, UUID viewer);

    OrderCase homeCaseSummary(HomeOrder order, UUID caseId);

    OrderCaseReplied replyHomeCase(HomeOrder order, UUID caseId, UUID actor, OrderCaseRole role, String key, String message);

    OrderCaseDecided decideHomeCase(HomeOrder order, UUID caseId, UUID actor, OrderCaseDecision decision, String note, long expectedVersion);

    /** Platform-wide queue of Home Services cases: open first, oldest first. The caller authorizes (platform grant). */
    List<OrderCase> homeCaseQueue(HomeCaseQuery query, int limit, int offset);

    HomeCaseStats homeCaseStats(UUID city, OffsetDateTime from, OffsetDateTime to);

    /** Orders with an open case, oldest first. */
    List<HomeCaseProblem> openHomeCaseOrders(UUID city, int limit);

    /** Open cases first, then newest first; at most {@code limit} rows. */
    List<Case> list(Subject subject, int limit);

    Optional<Case> find(Subject subject, UUID caseId);

    /**
     * Idempotently resolves the case and records a RESOLVED event for {@code reviewer}. The case row is locked for the
     * duration of the caller's transaction; an already resolved case is returned unchanged without a new event.
     * Must be called inside a transaction.
     */
    Optional<Case> resolve(Subject subject, UUID caseId, UUID reviewer);

    /** Audit trail of a case of the subject, oldest first; empty if the case does not exist for that subject. */
    List<CaseEvent> events(Subject subject, UUID caseId, int limit);
}
