package in.gov.slate.registration;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.fasterxml.jackson.databind.ObjectMapper;

import in.gov.slate.chain.TokenService;
import in.gov.slate.property.PropertyService;
import in.gov.slate.common.ApiException;
import in.gov.slate.common.AuditService;
import in.gov.slate.common.CurrentUser;
import in.gov.slate.common.Hashes;
import in.gov.slate.common.NumberingService;
import in.gov.slate.transaction.TransactionContext;
import in.gov.slate.transaction.TransactionRepository;
import in.gov.slate.transaction.ValidationEngine;
import in.gov.slate.transaction.WorkflowEngine;

/**
 * Registration is the final registration-side state. It writes the registered
 * document, recomputes registered ownership, mints or updates the property token
 * and hands the transaction to the Revenue side, which then proceeds independently.
 */
@Service
public class RegistrationService {


    private final NamedParameterJdbcTemplate jdbc;
    private final TransactionRepository repository;
    private final ValidationEngine validation;
    private final WorkflowEngine workflow;
    private final TokenService tokens;
    private final NumberingService numbering;
    private final AuditService audit;
    private final ObjectMapper mapper;

    public RegistrationService(NamedParameterJdbcTemplate jdbc, TransactionRepository repository,
                               ValidationEngine validation, WorkflowEngine workflow, TokenService tokens,
                               NumberingService numbering, AuditService audit, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.repository = repository;
        this.validation = validation;
        this.workflow = workflow;
        this.tokens = tokens;
        this.numbering = numbering;
        this.audit = audit;
        this.mapper = mapper;
    }

    private in.gov.slate.common.PiiCrypto pii = new in.gov.slate.common.PiiCrypto("", "v1", "");

    @org.springframework.beans.factory.annotation.Autowired
    void setPiiCrypto(in.gov.slate.common.PiiCrypto pii) {
        this.pii = pii;
    }

    @Transactional
    public Map<String, Object> register(String txnRef) {
        CurrentUser user = CurrentUser.require();
        user.requirePermission("REGISTER");
        TransactionContext ctx = repository.load(txnRef, user.stateCode());
        if ("REGISTERED".equals(ctx.status())) {
            throw ApiException.conflict("Transaction " + txnRef + " is already registered");
        }
        workflow.requireAvailable(ctx, "REGISTER", user);
        validation.evaluate(ctx, "REGISTRATION", true);

        List<TokenService.Owner> resultingOwners = resultingOwners(ctx);
        byte[] deedHash = deedHash(ctx, resultingOwners);
        String documentNo = numbering.next((String) ctx.transaction().get("state_code"), "REG_DOC_NO", null);
        LocalDate today = LocalDate.now();

        var keyHolder = new GeneratedKeyHolder();
        jdbc.update("""
                INSERT INTO core.registration_result (transaction_id, registered_document_no, registration_year,
                    registration_date, registering_sro, deed_sha256, registration_reference)
                VALUES (:txnId, :documentNo, :year, :date, :sro, :deedHash, :reference)
                """, new MapSqlParameterSource()
                .addValue("txnId", ctx.id())
                .addValue("documentNo", documentNo)
                .addValue("year", today.getYear())
                .addValue("date", today)
                .addValue("sro", ctx.transaction().get("sro_code"))
                .addValue("deedHash", deedHash)
                .addValue("reference", txnRef), keyHolder, new String[]{"id"});
        long registrationId = keyHolder.getKey().longValue();

        // registered_at is frozen by core.guard_registered_transaction once the row
        // reaches REGISTERED, so it is stamped before the transition is applied.
        jdbc.update("UPDATE core.transaction SET registered_at = now() WHERE id = :id",
                new MapSqlParameterSource("id", ctx.id()));
        String newStatus = workflow.apply(ctx, "REGISTER", null, user);

        long propertyId = ((Number) ctx.property().get("id")).longValue();
        Map<String, Object> token;
        List<Map<String, Object>> newProperties = List.of();
        if (ctx.subdivisionAtRegistration()) {
            List<Map<String, Object>> minted = createSubdivisionProperties(ctx, today);
            token = minted.get(0);
            newProperties = childProperties(ctx.id());
        } else if ("PARTITION".equals(ctx.deedTypeCode())) {
            List<Map<String, Object>> minted = createPartitionProperties(ctx, today);
            token = minted.get(0);
            newProperties = childProperties(ctx.id());
        } else {
            if (tokenLedger != null) {
                tokenLedger.requireTransferAllowed(propertyId);
            }
            applyRegisteredOwnership(ctx, propertyId, resultingOwners, today);
            byte[] evidenceRoot = Hashes.merkleRoot(List.of(deedHash, TokenService.ownerSetHash(resultingOwners),
                    Hashes.sha256(txnRef)));
            token = tokens.mintOrUpdate((String) ctx.transaction().get("state_code"), propertyId,
                    ctx.propertyRef(), ctx.id(), resultingOwners, evidenceRoot);
        }

        audit.record("REGISTERED", "TRANSACTION", String.valueOf(ctx.id()), txnRef, ctx.propertyRef(),
                Map.of("documentNo", documentNo, "token", String.valueOf(token.get("token_ref"))), null);

        TransactionContext registered = repository.load(txnRef, user.stateCode());
        String handoff = handOff(registered, registrationId, resultingOwners, user);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("txnRef", txnRef);
        out.put("status", handoff == null ? newStatus : handoff);
        out.put("registeredDocumentNo", documentNo);
        out.put("registrationDate", today);
        out.put("registeringSro", ctx.transaction().get("sro_code"));
        out.put("deedSha256", Hashes.hex(deedHash));
        if (chain != null) {
            chain.anchorDeed((String) ctx.transaction().get("state_code"), ctx.id(), documentNo, deedHash);
        }
        out.put("token", token);
        out.put("registeredOwners", resultingOwners);
        out.put("newProperties", newProperties);
        return out;
    }

    /**
     * Subdivision at Register: the property is split into two new properties linked to this one transaction.
     * Property 1 goes to the buyers (second party) with the transferred extent, property 2 keeps the parent's
     * existing owner set with the rest. Both copy the parent's survey number, subdivision, details and boundary
     * measurements; the Surveyor corrects them later.
     * The parent becomes INACTIVE and its owners are closed by {@link TokenService#split}.
     */
    private List<Map<String, Object>> createSubdivisionProperties(TransactionContext ctx, LocalDate today) {
        if (!"ACTIVE".equals(ctx.property().get("status"))) {
            throw ApiException.conflict("Property " + ctx.propertyRef() + " is inactive; it cannot be subdivided");
        }
        String stateCode = (String) ctx.transaction().get("state_code");
        long parentId = ((Number) ctx.property().get("id")).longValue();
        BigDecimal parentExtent = decimal(ctx.property().get("extent_value"));
        BigDecimal buyerExtent = ctx.side("SIDE_2").stream()
                .map(party -> decimal(party.get("extent_transferred")))
                .filter(java.util.Objects::nonNull)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        BigDecimal sellerExtent;
        if (parentExtent != null && buyerExtent.signum() > 0 && buyerExtent.compareTo(parentExtent) < 0) {
            sellerExtent = parentExtent.subtract(buyerExtent);
        } else {
            buyerExtent = parentExtent;
            sellerExtent = parentExtent;
        }

        List<TokenService.ChildParcel> children = new ArrayList<>();
        int seq = 1;
        for (String side : List.of("SIDE_2", "SIDE_1")) {
            List<TokenService.Owner> owners = "SIDE_1".equals(side) && !ctx.propertyOwners().isEmpty()
                    ? ctx.propertyOwners().stream()
                            .map(owner -> new TokenService.Owner((String) owner.get("owner_name"),
                                    decimal(owner.get("share_pct"))))
                            .toList()
                    : ctx.side(side).stream()
                            .map(party -> new TokenService.Owner((String) party.get("name"), null))
                            .toList();
            if (owners.isEmpty()) {
                throw ApiException.conflict("Subdivision needs at least one " + ("SIDE_2".equals(side) ? "buyer" : "seller"));
            }
            String childRef = numbering.next(stateCode, "PROPERTY_REF", (String) ctx.property().get("district_code"));
            var keyHolder = new GeneratedKeyHolder();
            jdbc.update("""
                    INSERT INTO core.property (state_code, property_ref, property_type_code, nature_of_title_code,
                        land_type_code, classification_code, extent_value, extent_unit, survey_no, subdivision_no,
                        old_survey_reference, district_code, taluk_code, village_code, sro_code, street, door_no,
                        guideline_value, guideline_value_reference, parent_property_id, created_by,
                        boundary_north, boundary_south, boundary_east, boundary_west)
                    SELECT p.state_code, :childRef, p.property_type_code, p.nature_of_title_code, p.land_type_code,
                           p.classification_code, :extent, p.extent_unit, p.survey_no, p.subdivision_no,
                           concat_ws('/', p.survey_no, NULLIF(p.subdivision_no, '')), p.district_code,
                           p.taluk_code, p.village_code, p.sro_code, p.street, p.door_no, p.guideline_value,
                           p.guideline_value_reference, p.id, :userId,
                           p.boundary_north, p.boundary_south, p.boundary_east, p.boundary_west
                      FROM core.property p WHERE p.id = :parentId
                    """, new MapSqlParameterSource()
                    .addValue("childRef", childRef)
                    .addValue("extent", "SIDE_2".equals(side) ? buyerExtent : sellerExtent)
                    .addValue("parentId", parentId)
                    .addValue("userId", CurrentUser.require().id()), keyHolder, new String[]{"id"});
            long childId = keyHolder.getKey().longValue();
            jdbc.update("""
                    INSERT INTO core.property_survey (property_id, seq, survey_no, subdivision_no, extent_value,
                        extent_unit)
                    SELECT id, 1, survey_no, subdivision_no, extent_value, extent_unit FROM core.property WHERE id = :id
                    """, new MapSqlParameterSource("id", childId));
            PropertyService.copyBoundaryMeasurements(jdbc, parentId, childId);
            jdbc.update("""
                    INSERT INTO core.transaction_property (transaction_id, property_id, seq, allotted_side)
                    VALUES (:txnId, :propertyId, :seq, :side)
                    """, new MapSqlParameterSource().addValue("txnId", ctx.id()).addValue("propertyId", childId)
                    .addValue("seq", seq++).addValue("side", side));
            applyRegisteredOwnership(ctx, childId, owners, today);
            children.add(new TokenService.ChildParcel(childRef, childId, owners));
        }
        CurrentUser user = CurrentUser.require();
        return tokens.subdivide(stateCode, parentId, ctx.propertyRef(), ctx.id(), children,
                new TokenService.ChainEvent("REGISTER", "REGISTRATION_OFFICER", user.id(), "APPROVED", "REGISTERED",
                        null));
    }

    /**
     * Partition at Register: one new property per partition schedule, owned by the schedule's allottees, with the
     * schedule's survey numbers, extent and boundaries. The Surveyor later records the measured extent, official
     * subdivision number and boundaries of each. The parent becomes INACTIVE and its owners are closed by
     * {@link TokenService#subdivide}.
     */
    private List<Map<String, Object>> createPartitionProperties(TransactionContext ctx, LocalDate today) {
        if (!"ACTIVE".equals(ctx.property().get("status"))) {
            throw ApiException.conflict("Property " + ctx.propertyRef() + " is inactive; it cannot be partitioned");
        }
        var txnParam = new MapSqlParameterSource("txnId", ctx.id());
        List<Map<String, Object>> schedules = jdbc.queryForList("""
                SELECT id, label, array_to_string(allotted_member_refs, ',') AS member_refs, total_extent,
                       extent_unit, north_boundary, south_boundary, east_boundary, west_boundary
                  FROM core.transaction_schedule WHERE transaction_id = :txnId ORDER BY seq
                """, txnParam);
        if (schedules.size() < 2) {
            throw ApiException.conflict("A partition needs at least two schedules; save the partition schedules first");
        }
        Map<String, String> names = new HashMap<>();
        pii.revealRows(jdbc.queryForList("SELECT member_ref, name FROM core.partition_member WHERE transaction_id = :txnId",
                txnParam)).forEach(m -> names.put((String) m.get("member_ref"), (String) m.get("name")));
        List<Map<String, Object>> lines = jdbc.queryForList("""
                SELECT ss.schedule_id, ss.survey_no, ss.subdivision_no, ss.extent_allotted, ss.extent_unit
                  FROM core.transaction_schedule_survey ss
                  JOIN core.transaction_schedule s ON s.id = ss.schedule_id
                 WHERE s.transaction_id = :txnId ORDER BY s.seq, ss.seq
                """, txnParam);

        String stateCode = (String) ctx.transaction().get("state_code");
        long parentId = ((Number) ctx.property().get("id")).longValue();
        long userId = CurrentUser.require().id();
        List<TokenService.ChildParcel> children = new ArrayList<>();
        int seq = 1;
        for (Map<String, Object> schedule : schedules) {
            long scheduleId = ((Number) schedule.get("id")).longValue();
            List<Map<String, Object>> surveys = lines.stream()
                    .filter(l -> ((Number) l.get("schedule_id")).longValue() == scheduleId).toList();
            String refs = (String) schedule.get("member_refs");
            List<TokenService.Owner> owners = (refs == null ? List.<String>of() : List.of(refs.split(","))).stream()
                    .map(names::get).filter(java.util.Objects::nonNull)
                    .map(name -> new TokenService.Owner(name, null)).toList();
            if (owners.isEmpty() || surveys.isEmpty()) {
                throw ApiException.conflict(schedule.get("label") + " needs its allotted person(s) and survey numbers");
            }
            String childRef = numbering.next(stateCode, "PROPERTY_REF", (String) ctx.property().get("district_code"));
            var keyHolder = new GeneratedKeyHolder();
            jdbc.update("""
                    INSERT INTO core.property (state_code, property_ref, property_type_code, nature_of_title_code,
                        land_type_code, classification_code, extent_value, extent_unit, survey_no, subdivision_no,
                        old_survey_reference, district_code, taluk_code, village_code, sro_code, street, door_no,
                        guideline_value, guideline_value_reference, parent_property_id, created_by,
                        boundary_north, boundary_south, boundary_east, boundary_west)
                    SELECT p.state_code, :childRef, p.property_type_code, 'PARTITION', p.land_type_code,
                           p.classification_code, :extent, COALESCE(:unit, p.extent_unit), :surveyNo, :subdivisionNo,
                           concat_ws('/', p.survey_no, NULLIF(p.subdivision_no, '')), p.district_code,
                           p.taluk_code, p.village_code, p.sro_code, p.street, p.door_no, p.guideline_value,
                           p.guideline_value_reference, p.id, :userId,
                           COALESCE(:north, p.boundary_north), COALESCE(:south, p.boundary_south),
                           COALESCE(:east, p.boundary_east), COALESCE(:west, p.boundary_west)
                      FROM core.property p WHERE p.id = :parentId
                    """, new MapSqlParameterSource()
                    .addValue("childRef", childRef)
                    .addValue("extent", schedule.get("total_extent"))
                    .addValue("unit", schedule.get("extent_unit"))
                    .addValue("surveyNo", surveys.get(0).get("survey_no"))
                    .addValue("subdivisionNo", surveys.get(0).get("subdivision_no"))
                    .addValue("north", pii.protect(schedule.get("north_boundary")))
                    .addValue("south", pii.protect(schedule.get("south_boundary")))
                    .addValue("east", pii.protect(schedule.get("east_boundary")))
                    .addValue("west", pii.protect(schedule.get("west_boundary")))
                    .addValue("parentId", parentId)
                    .addValue("userId", userId), keyHolder, new String[]{"id"});
            long childId = keyHolder.getKey().longValue();
            int surveySeq = 1;
            for (Map<String, Object> line : surveys) {
                jdbc.update("""
                        INSERT INTO core.property_survey (property_id, seq, survey_no, subdivision_no, extent_value,
                            extent_unit)
                        VALUES (:propertyId, :seq, :surveyNo, :subdivisionNo, :extent, :unit)
                        """, new MapSqlParameterSource().addValue("propertyId", childId).addValue("seq", surveySeq++)
                        .addValue("surveyNo", line.get("survey_no")).addValue("subdivisionNo", line.get("subdivision_no"))
                        .addValue("extent", line.get("extent_allotted")).addValue("unit", line.get("extent_unit")));
            }
            PropertyService.copyBoundaryMeasurements(jdbc, parentId, childId);
            jdbc.update("""
                    INSERT INTO core.transaction_property (transaction_id, property_id, seq, allotted_side)
                    VALUES (:txnId, :propertyId, :seq, 'SIDE_2')
                    """, new MapSqlParameterSource().addValue("txnId", ctx.id()).addValue("propertyId", childId)
                    .addValue("seq", seq++));
            applyRegisteredOwnership(ctx, childId, owners, today);
            children.add(new TokenService.ChildParcel(childRef, childId, owners));
        }
        CurrentUser user = CurrentUser.require();
        return tokens.subdivide(stateCode, parentId, ctx.propertyRef(), ctx.id(), children,
                new TokenService.ChainEvent("REGISTER", "REGISTRATION_OFFICER", user.id(), "APPROVED", "REGISTERED",
                        null));
    }

    /** The new properties a subdivision or partition transaction created at Register, with their current owners. */
    public List<Map<String, Object>> childProperties(long transactionId) {
        List<Map<String, Object>> rows = pii.revealRows(
                jdbc.queryForList(CHILD_PROPERTIES_SQL, new MapSqlParameterSource("txnId", transactionId)));
        for (Map<String, Object> r : rows) {
            if (r.get("owners") instanceof String s) {
                r.put("owners", pii.revealCsv(s));
            }
        }
        return rows;
    }

    public static final String CHILD_PROPERTIES_SQL = """
            SELECT tp.seq, tp.allotted_side, p.property_ref, p.status, p.survey_no, p.subdivision_no,
                   p.extent_value, p.extent_unit, p.boundary_north, p.boundary_south, p.boundary_east,
                   p.boundary_west, t.token_ref, t.status AS token_status, t.approval_status,
                   t.state_version AS token_blocks, parent_token.token_ref AS parent_token_ref,
                   parent.property_ref AS parent_property_ref,
                   (SELECT string_agg(o.owner_name, ', ' ORDER BY o.id) FROM core.property_owner o
                     WHERE o.property_id = p.id AND o.effective_to IS NULL) AS owners
              FROM core.transaction_property tp
              JOIN core.property p ON p.id = tp.property_id
              LEFT JOIN chain.token t ON t.id = p.token_id
              LEFT JOIN chain.token parent_token ON parent_token.id = t.parent_token_id
              LEFT JOIN core.property parent ON parent.id = p.parent_property_id
             WHERE tp.transaction_id = :txnId
             ORDER BY tp.seq
            """;

    /**
     * After registration the transaction either goes to survey (physical partial
     * extent or partition) or straight to the Revenue queue.
     */
    private String handOff(TransactionContext ctx, long registrationId, List<TokenService.Owner> owners,
                           CurrentUser user) {
        if (ctx.subdivisionAtRegistration()) {
            createProposedMutation(ctx, registrationId, owners, null);
            return workflow.apply(ctx, "PROPOSE_SUBDIVISION", null, user);
        }
        if (ctx.surveyRequired()) {
            return workflow.apply(ctx, "START_SURVEY", null, user);
        }
        createProposedMutation(ctx, registrationId, owners, null);
        return workflow.apply(ctx, "PROPOSE_MUTATION", null, user);
    }

    public void createProposedMutation(TransactionContext ctx, long registrationId, List<TokenService.Owner> owners,
                                       Long surveySubmissionId) {
        Long currentStateId = jdbc.query("""
                SELECT id FROM revenue.current_state WHERE property_id = :propertyId
                 ORDER BY fetched_at DESC LIMIT 1
                """, new MapSqlParameterSource("propertyId", ctx.property().get("id")),
                rs -> rs.next() ? rs.getLong(1) : null);

        jdbc.update("""
                INSERT INTO revenue.proposed_mutation (state_code, transaction_id, property_id,
                    registration_result_id, current_state_id, proposed_owner_set, resulting_ownership,
                    mutation_type, survey_submission_id, status)
                VALUES (:stateCode, :txnId, :propertyId, :registrationId, :currentStateId,
                    cast(:owners AS jsonb), cast(:owners AS jsonb), :mutationType, :submissionId, 'VAO_PENDING')
                ON CONFLICT (transaction_id) DO NOTHING
                """, new MapSqlParameterSource()
                .addValue("stateCode", ctx.transaction().get("state_code"))
                .addValue("txnId", ctx.id())
                .addValue("propertyId", ctx.property().get("id"))
                .addValue("registrationId", registrationId)
                .addValue("currentStateId", currentStateId)
                .addValue("owners", json(owners))
                .addValue("mutationType", mutationType(ctx))
                .addValue("submissionId", surveySubmissionId));
    }

    private String mutationType(TransactionContext ctx) {
        if (Boolean.TRUE.equals(ctx.transaction().get("subdivision_required"))) {
            return "SUBDIVISION";
        }
        return switch (ctx.deedTypeCode()) {
            case "SALE" -> "UNDIVIDED_SHARE".equals(ctx.transferScope()) ? "UNDIVIDED_SHARE" : "FULL_PROPERTY_TRANSFER";
            case "RELEASE" -> "RELEASE_RELINQUISHMENT";
            case "PARTITION" -> "PHYSICAL_PARTIAL_EXTENT_SUBDIVISION".equals(ctx.transferScope())
                    ? "SUBDIVISION" : "OTHER";
            case "SALE_FULL" -> "FULL_PROPERTY_TRANSFER";
            case "SALE_UNDIVIDED_SHARE" -> "UNDIVIDED_SHARE";
            case "SALE_PARTIAL_SUBDIVISION" -> "SUBDIVISION";
            case "GIFT", "SETTLEMENT" -> "GIFT_SETTLEMENT_TRANSFER";
            case "RELEASE_RELINQUISHMENT" -> "RELEASE_RELINQUISHMENT";
            default -> "OTHER";
        };
    }

    /**
     * Registered ownership after the transfer: the transferring owners (first party) leave the record and the
     * incoming parties (second party) are added. Shares are not recorded on transactions, so new owners carry
     * none; owners who are not party to the transfer keep what they had.
     */
    public List<TokenService.Owner> resultingOwners(TransactionContext ctx) {
        Map<String, BigDecimal> shares = new LinkedHashMap<>();
        for (Map<String, Object> owner : ctx.propertyOwners()) {
            shares.putIfAbsent((String) owner.get("owner_name"), decimal(owner.get("share_pct")));
        }
        // A Partition keeps living co-owners; only deceased owners leave, replaced by their heirs.
        boolean partition = "PARTITION".equals(ctx.deedTypeCode());
        ctx.side("SIDE_1").stream()
                .filter(party -> !partition || Boolean.TRUE.equals(party.get("deceased")))
                .forEach(party -> shares.remove((String) party.get("name")));
        ctx.side("SIDE_2").forEach(party -> shares.put((String) party.get("name"), null));

        List<TokenService.Owner> out = new ArrayList<>();
        shares.forEach((name, share) -> out.add(new TokenService.Owner(name, share)));
        if (out.isEmpty()) {
            throw ApiException.conflict("Registration would leave the property without any owner");
        }
        return out;
    }

    private void applyRegisteredOwnership(TransactionContext ctx, long propertyId, List<TokenService.Owner> owners,
                                          LocalDate effectiveFrom) {
        jdbc.update("""
                UPDATE core.property_owner SET effective_to = :today
                 WHERE property_id = :propertyId AND effective_to IS NULL
                """, new MapSqlParameterSource().addValue("propertyId", propertyId).addValue("today", effectiveFrom));
        for (TokenService.Owner owner : owners) {
            Map<String, Object> d = ownerDetails(ctx, owner.name());
            jdbc.update("""
                    INSERT INTO core.property_owner (property_id, owner_name, share_pct, source, transaction_id,
                        effective_from, owner_type_code, aadhaar_number, pan, mobile, address, registration_no,
                        representative_role, representative_name, representative_designation,
                        representative_aadhaar, representative_pan, representative_mobile)
                    VALUES (:propertyId, :name, :share, 'REGISTRATION', :txnId,
                        :today, :ownerType, :aadhaar, :pan, :mobile, :address, :registrationNo,
                        :repRole, :repName, :repDesignation,
                        :repAadhaar, :repPan, :repMobile)
                    """, new MapSqlParameterSource()
                    .addValue("propertyId", propertyId)
                    .addValue("name", pii.protect(owner.name()))
                    .addValue("share", owner.sharePct())
                    .addValue("txnId", ctx.id())
                    .addValue("today", effectiveFrom)
                    .addValue("ownerType", d.get("owner_type_code"))
                    .addValue("aadhaar", pii.protect(d.get("aadhaar_number")))
                    .addValue("pan", pii.protect(d.get("pan")))
                    .addValue("mobile", pii.protect(d.get("mobile")))
                    .addValue("address", pii.protect(d.get("address")))
                    .addValue("registrationNo", d.get("registration_no"))
                    .addValue("repRole", d.get("representative_role"))
                    .addValue("repName", d.get("representative_name"))
                    .addValue("repDesignation", d.get("representative_designation"))
                    .addValue("repAadhaar", pii.protect(d.get("representative_aadhaar")))
                    .addValue("repPan", pii.protect(d.get("representative_pan")))
                    .addValue("repMobile", pii.protect(d.get("representative_mobile"))));
        }
        ctx.side("SIDE_2").stream()
                .map(party -> (String) party.get("owner_type_code"))
                .filter(java.util.Objects::nonNull)
                .findFirst()
                .ifPresent(type -> jdbc.update("UPDATE core.property SET owner_type_code = :type WHERE id = :id",
                        new MapSqlParameterSource().addValue("type", type).addValue("id", propertyId)));
    }

    /** Type-specific details for a registered owner: from the incoming party, else from the previous owner row. */
    private static Map<String, Object> ownerDetails(TransactionContext ctx, String name) {
        for (Map<String, Object> party : ctx.side("SIDE_2")) {
            if (name.equals(party.get("name"))) {
                return party;
            }
        }
        for (Map<String, Object> owner : ctx.propertyOwners()) {
            if (name.equals(owner.get("owner_name"))) {
                return owner;
            }
        }
        return Map.of();
    }

    private byte[] deedHash(TransactionContext ctx, List<TokenService.Owner> owners) {
        Map<String, Object> canonical = new LinkedHashMap<>();
        canonical.put("txnRef", ctx.txnRef());
        canonical.put("propertyRef", ctx.propertyRef());
        canonical.put("deedType", ctx.deedTypeCode());
        canonical.put("transferScope", ctx.transferScope());
        canonical.put("consideration", ctx.dec("declared_consideration"));
        canonical.put("guidelineValue", ctx.dec("guideline_value"));
        canonical.put("owners", owners);
        return Hashes.sha256(json(canonical));
    }

    public Map<String, Object> result(String txnRef) {
        CurrentUser user = CurrentUser.require();
        long id = repository.idOf(txnRef, user.stateCode());
        var rows = jdbc.queryForList("""
                SELECT registered_document_no, registration_year, registration_date, registering_sro,
                       registration_status, encode(deed_sha256,'hex') AS deed_sha256, registration_reference,
                       created_at
                  FROM core.registration_result WHERE transaction_id = :id
                """, new MapSqlParameterSource("id", id));
        if (rows.isEmpty()) {
            throw ApiException.notFound("Registration result for " + txnRef);
        }
        return rows.get(0);
    }

    private BigDecimal decimal(Object value) {
        return value == null ? null : new BigDecimal(value.toString());
    }

    private String json(Object value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (Exception e) {
            throw new IllegalStateException("Cannot serialise registration payload", e);
        }
    }

    private in.gov.slate.chain.TokenLedgerService tokenLedger;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setTokenLedger(in.gov.slate.chain.TokenLedgerService tokenLedger) {
        this.tokenLedger = tokenLedger;
    }

    private in.gov.slate.chain.ChainService chain;

    @org.springframework.beans.factory.annotation.Autowired
    void setChainService(in.gov.slate.chain.ChainService chain) {
        this.chain = chain;
    }

}
