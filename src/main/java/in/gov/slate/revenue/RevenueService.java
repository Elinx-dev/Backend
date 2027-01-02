package in.gov.slate.revenue;

import java.sql.Types;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import in.gov.slate.chain.TokenService;
import in.gov.slate.common.ApiException;
import in.gov.slate.tahsildar.ApprovalChecklist;
import in.gov.slate.common.AuditEvent;
import in.gov.slate.common.AuditService;
import in.gov.slate.common.CurrentUser;
import in.gov.slate.common.RevenueLandContext;
import in.gov.slate.connectors.RevenueConnector;
import in.gov.slate.connectors.model.RevenueModels.MutationPushRequest;
import in.gov.slate.connectors.model.RevenueModels.MutationPushResponse;
import in.gov.slate.transaction.TransactionContext;
import in.gov.slate.transaction.TransactionRepository;
import in.gov.slate.transaction.WorkflowEngine;

/**
 * Revenue verification and mutation. The VAO verifies and forwards; only the
 * Tahsildar issues the authoritative decision. Revenue ownership is recorded
 * separately from registered ownership and never overwrites it.
 */
@Service
public class RevenueService {

    private final NamedParameterJdbcTemplate jdbc;
    private final TransactionRepository repository;
    private final WorkflowEngine workflow;
    private final RevenueConnector connector;
    private final AuditService audit;
    private final ObjectMapper mapper;
    private final TokenService tokens;
    private in.gov.slate.common.PiiCrypto pii = new in.gov.slate.common.PiiCrypto("", "v1", "");

    @org.springframework.beans.factory.annotation.Autowired
    void setPiiCrypto(in.gov.slate.common.PiiCrypto pii) {
        this.pii = pii;
    }

    public RevenueService(NamedParameterJdbcTemplate jdbc, TransactionRepository repository, WorkflowEngine workflow,
                          RevenueConnector connector, AuditService audit, ObjectMapper mapper, TokenService tokens) {
        this.tokens = tokens;
        this.jdbc = jdbc;
        this.repository = repository;
        this.workflow = workflow;
        this.connector = connector;
        this.audit = audit;
        this.mapper = mapper;
    }

    public record VerifyRequest(String remarks) {
    }

    public record ObjectionRequest(String objectorName, LocalDate objectionDate, String objectionReason,
                                   LocalDate hearingDate) {
    }

    public record DisposalRequest(String disposalDecision, String remarks) {
    }

    public record ApprovalRequest(String mutationRegisterNumber, String remarks) {
    }

    public List<Map<String, Object>> queue(String status, int limit) {
        CurrentUser user = CurrentUser.require();
        user.requirePermission("TXN_READ");
        return jdbc.queryForList("""
                SELECT m.id, m.status, m.mutation_type, m.created_at, t.txn_ref, t.deed_type_code,
                       p.property_ref, p.survey_no, p.subdivision_no, p.village_code,
                       m.proposed_owner_set, m.vao_remarks
                  FROM revenue.proposed_mutation m
                  JOIN core.transaction t ON t.id = m.transaction_id
                  JOIN core.property p ON p.id = m.property_id
                 WHERE m.state_code = :stateCode
                   AND (CAST(:status AS text) IS NULL OR m.status = :status)
                 ORDER BY m.created_at
                 LIMIT :limit
                """, new MapSqlParameterSource()
                .addValue("stateCode", user.stateCode())
                .addValue("status", status)
                .addValue("limit", limit));
    }

    public Map<String, Object> detail(long mutationId) {
        CurrentUser user = CurrentUser.require();
        user.requirePermission("TXN_READ");
        var rows = jdbc.queryForList("""
                SELECT m.*, t.txn_ref, p.property_ref FROM revenue.proposed_mutation m
                  JOIN core.transaction t ON t.id = m.transaction_id
                  JOIN core.property p ON p.id = m.property_id
                 WHERE m.id = :id AND m.state_code = :stateCode
                """, new MapSqlParameterSource().addValue("id", mutationId).addValue("stateCode", user.stateCode()));
        if (rows.isEmpty()) {
            throw ApiException.notFound("Mutation " + mutationId);
        }
        Map<String, Object> out = new LinkedHashMap<>(rows.get(0));
        out.put("objections", jdbc.queryForList(
                "SELECT * FROM revenue.objection WHERE mutation_id = :id ORDER BY id",
                new MapSqlParameterSource("id", mutationId)));
        out.put("currentRevenueState", pii.revealRows(jdbc.queryForList("""
                SELECT * FROM revenue.current_state WHERE property_id = :propertyId
                 ORDER BY fetched_at DESC LIMIT 1
                """, new MapSqlParameterSource("propertyId", out.get("property_id")))));
        out.put("approvedRecord", pii.revealRows(jdbc.queryForList(
                "SELECT * FROM revenue.approved_record WHERE mutation_id = :id",
                new MapSqlParameterSource("id", mutationId))));
        return out;
    }

    @Transactional
    public Map<String, Object> verifyAndForward(long mutationId, VerifyRequest req) {
        CurrentUser user = CurrentUser.require();
        user.requirePermission("REVENUE_VERIFY");
        Map<String, Object> mutation = detail(mutationId);
        requireStatus(mutation, "VAO_PENDING");
        requireVisitSlotBooked(((Number) mutation.get("transaction_id")).longValue(), user);

        jdbc.update("""
                UPDATE revenue.proposed_mutation SET vao_verified_by = :userId, vao_verified_at = now(),
                       vao_remarks = :remarks, status = 'TAHSILDAR_PENDING'
                 WHERE id = :id
                """, new MapSqlParameterSource().addValue("id", mutationId).addValue("userId", user.id())
                .addValue("remarks", req.remarks()));

        TransactionContext ctx = repository.load((String) mutation.get("txn_ref"), user.stateCode());
        String status = workflow.apply(ctx, ctx.subdivisionAtRegistration() ? "VAO_FORWARD_TO_SURVEY" : "VAO_FORWARD",
                req.remarks(), user);
        recordChildBlocks(ctx, user, "VAO_FORWARD_TO_SURVEY", "VAO", AuditEvent.DECISION_APPROVED, "VAO_APPROVED",
                req.remarks());
        audit.record("MUTATION_FORWARDED", "MUTATION", String.valueOf(mutationId), ctx.txnRef(), ctx.propertyRef(),
                Map.of("status", status), null);
        return detail(mutationId);
    }

    /**
     * A VAO may only verify a record once his own field-verification slot is booked,
     * and only the VAO the record is assigned to may verify it.
     */
    private void requireVisitSlotBooked(long transactionId, CurrentUser user) {
        var params = new MapSqlParameterSource().addValue("txnId", transactionId).addValue("userId", user.id());
        Boolean booked = jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM survey.site_visit
                                WHERE transaction_id = :txnId AND visit_purpose = 'FIELD_VERIFICATION'
                                  AND status IN ('ACCEPTED','COMPLETED'))
                """, params, Boolean.class);
        if (!Boolean.TRUE.equals(booked)) {
            throw ApiException.conflict("Book a site-visit slot before verifying this record");
        }
        Long assignedVao = jdbc.query("SELECT assigned_vao_id FROM core.transaction WHERE id = :txnId", params,
                rs -> rs.next() ? (Long) rs.getObject(1, Long.class) : null);
        if (assignedVao != null && assignedVao != user.id() && user.hasRole("VAO")) {
            throw ApiException.forbidden("This record is assigned to another VAO");
        }
        jdbc.update("UPDATE core.transaction SET assigned_vao_id = COALESCE(assigned_vao_id, :userId) WHERE id = :txnId",
                params);
    }

    @Transactional
    public Map<String, Object> raiseObjection(long mutationId, ObjectionRequest req) {
        CurrentUser user = CurrentUser.require();
        user.requirePermission("REVENUE_OBJECTION");
        Map<String, Object> mutation = detail(mutationId);
        requireStatus(mutation, "VAO_PENDING");

        jdbc.update("""
                INSERT INTO revenue.objection (mutation_id, notice_date, objection_received, objector_name,
                    objection_date, objection_reason, hearing_date, recorded_by)
                VALUES (:id, current_date, TRUE, :objector, :objectionDate, :reason, :hearingDate, :userId)
                """, new MapSqlParameterSource()
                .addValue("id", mutationId)
                .addValue("objector", req.objectorName())
                .addValue("objectionDate", req.objectionDate() == null ? LocalDate.now() : req.objectionDate())
                .addValue("reason", req.objectionReason())
                .addValue("hearingDate", req.hearingDate())
                .addValue("userId", user.id()));
        jdbc.update("UPDATE revenue.proposed_mutation SET status = 'OBJECTION_PENDING' WHERE id = :id",
                new MapSqlParameterSource("id", mutationId));

        TransactionContext ctx = repository.load((String) mutation.get("txn_ref"), user.stateCode());
        workflow.apply(ctx, "RAISE_OBJECTION", req.objectionReason(), user);
        recordChildBlocks(ctx, user, "RAISE_OBJECTION", "VAO", null, "OBJECTION_PENDING", req.objectionReason());
        audit.record("OBJECTION_RAISED", "MUTATION", String.valueOf(mutationId), ctx.txnRef(), ctx.propertyRef(),
                Map.of("objector", String.valueOf(req.objectorName())), null);
        return detail(mutationId);
    }

    @Transactional
    public Map<String, Object> disposeObjection(long mutationId, DisposalRequest req) {
        CurrentUser user = CurrentUser.require();
        user.requirePermission("REVENUE_OBJECTION");
        Map<String, Object> mutation = detail(mutationId);
        requireStatus(mutation, "OBJECTION_PENDING");

        jdbc.update("""
                UPDATE revenue.objection SET disposal_decision = :decision
                 WHERE mutation_id = :id AND disposal_decision IS NULL
                """, new MapSqlParameterSource().addValue("id", mutationId).addValue("decision",
                req.disposalDecision()));
        jdbc.update("UPDATE revenue.proposed_mutation SET status = 'VAO_PENDING' WHERE id = :id",
                new MapSqlParameterSource("id", mutationId));

        TransactionContext ctx = repository.load((String) mutation.get("txn_ref"), user.stateCode());
        workflow.apply(ctx, "DISPOSE_OBJECTION", req.remarks() != null ? req.remarks() : req.disposalDecision(), user);
        recordChildBlocks(ctx, user, "DISPOSE_OBJECTION", "VAO", disposalDecision(req.disposalDecision()),
                "VAO_PENDING", req.remarks() != null ? req.remarks() : req.disposalDecision());
        audit.record(AuditEvent.of("OBJECTION_DISPOSED")
                .category(AuditEvent.CATEGORY_APPROVAL)
                .entity("MUTATION", String.valueOf(mutationId))
                .transactionRef(ctx.txnRef())
                .propertyRef(ctx.propertyRef())
                .decision(disposalDecision(req.disposalDecision()))
                .after(Map.of("decision", String.valueOf(req.disposalDecision())))
                .detail(req.remarks()));
        return detail(mutationId);
    }

    /** Only the Tahsildar issues the authoritative Revenue decision. */
    @Transactional
    public Map<String, Object> approve(long mutationId, ApprovalRequest req) {
        return approve(mutationId, req, false);
    }

    /**
     * State-admin bulk upload: the deed passed its rule checks, so the mutation is forwarded and approved
     * without the VAO field visit or a Tahsildar review.
     */
    @Transactional
    public Map<String, Object> completeWithoutFieldWork(long mutationId, String remarks) {
        CurrentUser user = CurrentUser.require();
        user.requirePermission("REVENUE_APPROVE");
        Map<String, Object> mutation = detail(mutationId);
        requireStatus(mutation, "VAO_PENDING");
        jdbc.update("""
                UPDATE revenue.proposed_mutation SET vao_verified_by = :userId, vao_verified_at = now(),
                       vao_remarks = :remarks, status = 'TAHSILDAR_PENDING'
                 WHERE id = :id
                """, new MapSqlParameterSource().addValue("id", mutationId).addValue("userId", user.id())
                .addValue("remarks", remarks));
        TransactionContext ctx = repository.load((String) mutation.get("txn_ref"), user.stateCode());
        workflow.apply(ctx, "VAO_FORWARD", remarks, user);
        return approve(mutationId, new ApprovalRequest(null, remarks), true);
    }

    private Map<String, Object> approve(long mutationId, ApprovalRequest req, boolean bulk) {
        CurrentUser user = CurrentUser.require();
        user.requirePermission("REVENUE_APPROVE");
        Map<String, Object> mutation = detail(mutationId);
        if (!bulk) {
            requireApprovalReady(mutationId);
        }

        TransactionContext ctx = repository.load((String) mutation.get("txn_ref"), user.stateCode());
        MutationPushResponse pushed = connector.pushMutation(new MutationPushRequest(
                ctx.propertyRef(), registeredDocumentNo(ctx.id()), String.valueOf(mutation.get("mutation_type")),
                ownerNames(mutation.get("proposed_owner_set"))));

        jdbc.update("""
                INSERT INTO revenue.approved_record (mutation_id, revenue_record_number, mutation_register_number,
                    mutation_date, approved_by, approved_owner_set, source_reference)
                VALUES (:id, :recordNumber, :registerNumber, current_date, :userId,
                    (SELECT proposed_owner_set FROM revenue.proposed_mutation WHERE id = :id), :sourceRef)
                """, new MapSqlParameterSource()
                .addValue("id", mutationId)
                .addValue("recordNumber", pii.protect(pushed.revenueRecordRef()))
                .addValue("registerNumber", req.mutationRegisterNumber() != null ? req.mutationRegisterNumber()
                        : pushed.mutationNumber())
                .addValue("userId", user.id())
                .addValue("sourceRef", pushed.mutationNumber()));

        jdbc.update("""
                UPDATE revenue.proposed_mutation SET status = 'REVENUE_APPROVED', tahsildar_remarks = :remarks
                 WHERE id = :id
                """, new MapSqlParameterSource().addValue("id", mutationId).addValue("remarks", req.remarks()));

        // A subdivision's or partition's parent is inactive; each child property gets its own Revenue record and owners.
        boolean childProperties = Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM core.transaction_property WHERE transaction_id = :txnId)",
                new MapSqlParameterSource("txnId", ctx.id()), Boolean.class));
        String revenueRows = childProperties ? """
                SELECT p.id, :recordNumber, p.survey_no, p.subdivision_no, :landContext,
                       COALESCE((SELECT jsonb_agg(jsonb_strip_nulls(jsonb_build_object(
                                            'name', o.owner_name, 'sharePct', o.share_pct)) ORDER BY o.id)
                                   FROM core.property_owner o
                                  WHERE o.property_id = p.id AND o.effective_to IS NULL), '[]'::jsonb),
                       p.extent_value, p.extent_unit, p.classification_code, 'ACTIVE', :sourceRef
                  FROM revenue.proposed_mutation m
                  JOIN core.transaction_property tp ON tp.transaction_id = m.transaction_id
                  JOIN core.property p ON p.id = tp.property_id
                 WHERE m.id = :id
                 ORDER BY tp.seq
                """ : """
                SELECT p.id, :recordNumber, p.survey_no, p.subdivision_no, :landContext,
                       m.proposed_owner_set, p.extent_value, p.extent_unit, p.classification_code, 'ACTIVE',
                       :sourceRef
                  FROM revenue.proposed_mutation m JOIN core.property p ON p.id = m.property_id
                 WHERE m.id = :id
                """;
        jdbc.update("""
                INSERT INTO revenue.current_state (property_id, revenue_record_ref, revenue_survey_no,
                    revenue_subdivision_no, land_context, owners, extent_value, extent_unit, classification,
                    record_status, source_reference)
                """ + revenueRows, new MapSqlParameterSource()
                .addValue("id", mutationId)
                .addValue("recordNumber", pii.protect(pushed.revenueRecordRef()))
                .addValue("landContext", RevenueLandContext.forLegacySnapshot(
                        ctx.property().get("land_type_code")), Types.VARCHAR)
                .addValue("sourceRef", pushed.mutationNumber()));

        String status = workflow.apply(ctx, "TAHSILDAR_APPROVE", req.remarks(), user);
        recordChildBlocks(ctx, user, "TAHSILDAR_APPROVE", "TAHSILDAR", AuditEvent.DECISION_APPROVED,
                "TAHSILDAR_APPROVED", req.remarks());
        audit.record(AuditEvent.of("MUTATION_APPROVED")
                .category(AuditEvent.CATEGORY_APPROVAL)
                .entity("MUTATION", String.valueOf(mutationId))
                .transactionRef(ctx.txnRef())
                .propertyRef(ctx.propertyRef())
                .decision(AuditEvent.DECISION_APPROVED)
                .statusChange("TAHSILDAR_PENDING", status)
                .after(Map.of("status", status, "revenueRecordRef", pushed.revenueRecordRef()))
                .detail(req.remarks()));
        return detail(mutationId);
    }

    /** Subdivision or partition at Register: the officer action becomes a new block on each child token. */
    private void recordChildBlocks(TransactionContext ctx, CurrentUser user, String action, String role,
                                   String decision, String approvalStatus, String remarks) {
        if (ctx.subdivisionAtRegistration() || "PARTITION".equals(ctx.deedTypeCode())) {
            tokens.annotateChildren((String) ctx.transaction().get("state_code"), ctx.id(),
                    new TokenService.ChainEvent(action, role, user.id(), decision, approvalStatus, remarks));
        }
    }

    /** Maps the free-text objection disposal onto the audited approval decision. */
    private String disposalDecision(String value) {
        if (value == null) {
            return null;
        }
        String upper = value.toUpperCase();
        if (upper.contains("REJECT") || upper.contains("DISMISS")) {
            return AuditEvent.DECISION_REJECTED;
        }
        if (upper.contains("ACCEPT") || upper.contains("ALLOW") || upper.contains("UPHELD")) {
            return AuditEvent.DECISION_APPROVED;
        }
        return null;
    }

    /** Locks the mutation so a second, concurrent approval sees it already approved. */
    private void requireApprovalReady(long mutationId) {
        var rows = jdbc.queryForList("SELECT " + ApprovalChecklist.READINESS_COLUMNS + """
                  FROM revenue.proposed_mutation m
                  JOIN core.transaction t ON t.id = m.transaction_id
                """ + ApprovalChecklist.READINESS_JOINS + """
                 WHERE m.id = :id
                   FOR UPDATE OF m
                """, new MapSqlParameterSource("id", mutationId));
        if (rows.isEmpty()) {
            throw ApiException.notFound("Mutation " + mutationId);
        }
        Map<String, Object> readiness = rows.get(0);
        if (!"TAHSILDAR_PENDING".equals(readiness.get("mutation_status"))) {
            throw ApiException.conflict("Mutation is " + readiness.get("mutation_status")
                    + "; only TAHSILDAR_PENDING mutations can be approved");
        }
        List<String> failed = ApprovalChecklist.failed(ApprovalChecklist.evaluate(readiness));
        if (!failed.isEmpty()) {
            throw ApiException.conflict("Cannot approve yet: " + String.join(", ", failed));
        }
    }

    private String registeredDocumentNo(long transactionId) {
        return jdbc.query("SELECT registered_document_no FROM core.registration_result WHERE transaction_id = :id",
                new MapSqlParameterSource("id", transactionId), rs -> rs.next() ? rs.getString(1) : null);
    }

    private List<String> ownerNames(Object proposedOwnerSet) {
        if (proposedOwnerSet == null) {
            return List.of();
        }
        try {
            List<Map<String, Object>> owners = mapper.readValue(proposedOwnerSet.toString(),
                    new TypeReference<List<Map<String, Object>>>() {
                    });
            return owners.stream().map(o -> String.valueOf(o.get("name"))).toList();
        } catch (Exception e) {
            return List.of();
        }
    }

    private void requireStatus(Map<String, Object> mutation, String expected) {
        if (!expected.equals(mutation.get("status"))) {
            throw ApiException.conflict("Mutation is " + mutation.get("status") + ", expected " + expected);
        }
    }
}
