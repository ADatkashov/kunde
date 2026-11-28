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
    enum OrderCaseReason { SERVICE_NOT_DELIVERED, QUALITY, DAMAGE, CONDUCT, OTHER, DEFECT_RETURNED }
    enum OrderCaseRole { CUSTOMER, PARTNER, EXECUTOR, ADMIN }
    enum OrderCaseDecision { UPHELD, DISMISSED }

    record HomeOrder(UUID id, UUID partner) {}

    record OrderCase(UUID id, UUID orderId, OrderCaseKind kind, OrderCaseReason reason, String description, String status,
                     OrderCaseDecision decision, String decisionNote, OffsetDateTime createdAt, OffsetDateTime resolvedAt) {}

    record OrderCaseOpened(OrderCase item, boolean created) {}

    record OrderCaseMessage(UUID id, OrderCaseRole role, String message, OffsetDateTime createdAt) {}

    record OrderCaseSummary(OrderCase item, boolean unread) {}

    record OrderCaseDetail(OrderCase item, List<OrderCaseMessage> messages, List<CaseEvent> history) {}

    OrderCaseOpened openHomeCase(HomeOrder order, UUID owner, String key, OrderCaseKind kind, OrderCaseReason reason, String description);

    Set<HomeOrder> homeOrdersWithCases(List<HomeOrder> orders);

    List<OrderCaseSummary> homeCases(HomeOrder order, UUID viewer);

    OrderCaseDetail homeCase(HomeOrder order, UUID caseId, UUID viewer);

    OrderCase homeCaseSummary(HomeOrder order, UUID caseId);

    OrderCaseMessage replyHomeCase(HomeOrder order, UUID caseId, UUID actor, OrderCaseRole role, String key, String message);

    OrderCase decideHomeCase(HomeOrder order, UUID caseId, UUID actor, OrderCaseDecision decision, String note);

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
