package in.gov.slate.transaction;

import java.math.BigDecimal;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import in.gov.slate.common.ApiException;
import in.gov.slate.common.AuditEvent;
import in.gov.slate.common.AuditService;
import in.gov.slate.common.CurrentUser;
import in.gov.slate.common.Hashes;
import in.gov.slate.common.NumberingService;
import in.gov.slate.config.ConfigService;
import in.gov.slate.config.RuleOutcomePolicy;
import in.gov.slate.property.OwnerType;
import in.gov.slate.property.PropertyService;
import jakarta.validation.constraints.NotBlank;

@Service
public class TransactionService {

    private static final java.util.regex.Pattern AADHAAR = java.util.regex.Pattern.compile("\\d{12}");
    private static final java.util.regex.Pattern PAN = java.util.regex.Pattern.compile("[A-Z]{5}[0-9]{4}[A-Z]");

    private final NamedParameterJdbcTemplate jdbc;
    private final ConfigService config;
    private final TransactionRepository repository;
    private final WorkflowEngine workflow;
    private final ValidationEngine validation;
    private final NumberingService numbering;
    private final AuditService audit;
    private final String aadhaarSalt;
    private final String aadhaarSaltRef;

    private final PropertyService properties;

    public TransactionService(NamedParameterJdbcTemplate jdbc, ConfigService config,
                              TransactionRepository repository, WorkflowEngine workflow,
                              ValidationEngine validation, NumberingService numbering, AuditService audit,
                              PropertyService properties,
                              @Value("${slate.aadhaar.salt}") String aadhaarSalt,
                              @Value("${slate.aadhaar.salt-ref}") String aadhaarSaltRef) {
        this.jdbc = jdbc;
        this.config = config;
        this.repository = repository;
        this.workflow = workflow;
        this.validation = validation;
        this.numbering = numbering;
        this.audit = audit;
        this.properties = properties;
        this.aadhaarSalt = aadhaarSalt;
        this.aadhaarSaltRef = aadhaarSaltRef;
    }

    private in.gov.slate.common.PiiCrypto pii = new in.gov.slate.common.PiiCrypto("", "v1", "");
    private in.gov.slate.chain.PropertyIntegrityService integrity;

    @org.springframework.beans.factory.annotation.Autowired
    void setPiiCrypto(in.gov.slate.common.PiiCrypto pii) {
        this.pii = pii;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setIntegrityService(in.gov.slate.chain.PropertyIntegrityService integrity) {
        this.integrity = integrity;
    }

    public record CreateRequest(@NotBlank String propertyRef, @NotBlank String deedTypeCode,
                                String subtype, String transferScope, String sroCode, String remarks,
                                BigDecimal declaredConsideration, String modeOfConsideration,
                                BigDecimal extentOrShareTransferred, String extentUnit,
                                String relationshipCategory, String basisOfSettlement,
                                BigDecimal shareBeingReleased, Integer resultingSubparcelCount,
                                BigDecimal guidelineValue, String guidelineValueReference,
                                Boolean subdivisionRequired, Boolean surveyRequiredByParty,
                                Long surveyorUserId, String surveyLocationType) {
    }

    public record DetailsRequest(BigDecimal declaredConsideration, String modeOfConsideration,
                                 BigDecimal extentOrShareTransferred, String extentUnit,
                                 String relationshipCategory, String basisOfSettlement,
                                 BigDecimal shareBeingReleased, Integer resultingSubparcelCount,
                                 BigDecimal guidelineValue, String guidelineValueReference, String remarks) {
    }

    /**
     * A SIDE_1 party is always a current property owner, referenced by {@code propertyOwnerId};
     * its details are read from the property record, not from the request.
     */
    public record PartyInput(@NotBlank String side, String role, String partyType, String ownerTypeCode,
                             String name, String aadhaarNumber, String kartaName, String kartaAadhaarNumber,
                             String pan, String mobile, String address, String registrationNo,
                             PropertyService.RepresentativeInput representative, String relationshipCode,
                             BigDecimal extentTransferred, String authorityPoaReference, Long propertyOwnerId) {
    }

    public record ScheduleSurveyInput(String surveyNo, String subdivisionNo, BigDecimal value) {
    }

    public record ScheduleInput(String label, BigDecimal value, List<ScheduleSurveyInput> surveys) {
    }

    public record WitnessInput(@NotBlank String name, String address, String idProofType, String idProofRef) {
    }

    @Transactional
    public Map<String, Object> create(CreateRequest req) {
        CurrentUser user = CurrentUser.require();
        user.requirePermission("TXN_CREATE");

        var propertyRows = jdbc.queryForList(
                "SELECT id, property_ref, sro_code, district_code, owner_type_code, land_type_code FROM core.property WHERE property_ref = :ref AND state_code = :state",
                new MapSqlParameterSource().addValue("ref", req.propertyRef()).addValue("state", user.stateCode()));
        if (propertyRows.isEmpty()) {
            throw ApiException.notFound("Property " + req.propertyRef());
        }
        Map<String, Object> property = propertyRows.get(0);
        if (integrity != null) {
            integrity.requireVerifiedForTransfer(((Number) property.get("id")).longValue());
        }
        if ("RELEASE".equals(req.deedTypeCode())) {
            requireCoOwners(property);
        }

        Map<String, Object> deedType = config.deedType(user.stateCode(), req.deedTypeCode());
        String transferScope;
        boolean surveyRequired;
        boolean subdivisionRequired = false;
        boolean surveyRequiredByParty = false;
        String relationshipCategory = req.relationshipCategory();
        Long surveyorUserId = null;
        String surveyLocationType = null;
        if (config.isConfiguredTransactionType(user.stateCode(), req.deedTypeCode())) {
            Map<String, Object> transactionType = config.transactionType(user.stateCode(), req.deedTypeCode());
            if (transactionType == null) {
                throw ApiException.badRequest("Transaction type " + req.deedTypeCode() + " is not active");
            }
            var decision = TransactionTypeRules.decide(transactionType, req.subdivisionRequired(),
                    req.surveyRequiredByParty(), req.transferScope(), (String) property.get("owner_type_code"));
            transferScope = decision.transferScope();
            // Partition always goes to Survey after Registration.
            surveyRequired = decision.surveyRequired() || "PARTITION".equals(req.deedTypeCode());
            subdivisionRequired = decision.subdivisionRequired();
            surveyRequiredByParty = decision.surveyRequiredByParty();
            Object defaultCategory = transactionType.get("default_relationship_category");
            if (defaultCategory != null) {
                relationshipCategory = (String) defaultCategory;
            }
            if (surveyRequired) {
                surveyorUserId = requireSurveyor(user.stateCode(), req.surveyorUserId());
                surveyLocationType = requireSurveyLocation(user.stateCode(),
                        req.surveyLocationType() == null || req.surveyLocationType().isBlank()
                                ? surveyLocationFor(user.stateCode(), (String) property.get("land_type_code"))
                                : req.surveyLocationType());
            }
        } else {
            transferScope = resolveTransferScope(req.deedTypeCode(), req.subtype(), req.transferScope());
            surveyRequired = SurveyRequirement.derive((String) deedType.get("survey_rule"), transferScope);
        }

        requireRelationshipCategory(user.stateCode(), req.deedTypeCode(), relationshipCategory);
        Map<String, Object> wf = config.workflow(user.stateCode(), req.deedTypeCode());
        String txnRef = numbering.next(user.stateCode(), "TXN_REF", (String) property.get("district_code"));

        var params = new MapSqlParameterSource()
                .addValue("stateCode", user.stateCode())
                .addValue("txnRef", txnRef)
                .addValue("propertyId", property.get("id"))
                .addValue("deedTypeCode", req.deedTypeCode())
                .addValue("subtype", req.subtype())
                .addValue("workflowId", wf.get("workflowId"))
                .addValue("configVersion", wf.get("version"))
                .addValue("transferScope", transferScope)
                .addValue("surveyRequired", surveyRequired)
                .addValue("sroCode", req.sroCode() != null ? req.sroCode() : property.get("sro_code"))
                .addValue("remarks", req.remarks())
                .addValue("declaredConsideration", req.declaredConsideration())
                .addValue("modeOfConsideration", req.modeOfConsideration())
                .addValue("extentOrShareTransferred", req.extentOrShareTransferred())
                .addValue("extentUnit", req.extentUnit())
                .addValue("relationshipCategory", relationshipCategory)
                .addValue("basisOfSettlement", req.basisOfSettlement())
                .addValue("shareBeingReleased", req.shareBeingReleased())
                .addValue("resultingSubparcelCount", req.resultingSubparcelCount())
                .addValue("guidelineValue", req.guidelineValue())
                .addValue("guidelineValueReference", req.guidelineValueReference())
                .addValue("idempotencyKey", UUID.randomUUID())
                .addValue("initiatedBy", user.id())
                .addValue("subdivisionRequired", subdivisionRequired)
                .addValue("surveyRequiredByParty", surveyRequiredByParty)
                .addValue("surveyorUserId", surveyorUserId)
                .addValue("surveyLocationType", surveyLocationType);

        jdbc.update("""
                INSERT INTO core.transaction (state_code, txn_ref, property_id, deed_type_code, subtype,
                    workflow_id, config_version, transfer_scope, survey_required, status, current_stage_code,
                    sro_code, remarks, declared_consideration, mode_of_consideration,
                    extent_or_share_transferred, extent_unit, relationship_category, basis_of_settlement,
                    share_being_released, resulting_subparcel_count, guideline_value,
                    guideline_value_reference, idempotency_key, initiated_by,
                    subdivision_required, survey_required_by_party, assigned_surveyor_id, survey_location_type)
                VALUES (:stateCode, :txnRef, :propertyId, :deedTypeCode, :subtype,
                    :workflowId, :configVersion, :transferScope, :surveyRequired, 'DRAFT', 'PROPERTY_IDENTIFICATION',
                    :sroCode, :remarks, :declaredConsideration, :modeOfConsideration,
                    :extentOrShareTransferred, :extentUnit, :relationshipCategory, :basisOfSettlement,
                    :shareBeingReleased, :resultingSubparcelCount, :guidelineValue,
                    :guidelineValueReference, :idempotencyKey, :initiatedBy,
                    :subdivisionRequired, :surveyRequiredByParty, :surveyorUserId, :surveyLocationType)
                """, params);

        audit.record("TRANSACTION_CREATED", "TRANSACTION", txnRef, txnRef, (String) property.get("property_ref"),
                Map.of("deedType", req.deedTypeCode(), "surveyRequired", surveyRequired,
                        "subdivisionRequired", subdivisionRequired, "surveyRequiredByParty", surveyRequiredByParty),
                null);
        return detail(txnRef);
    }

    public List<Map<String, Object>> surveyors() {
        CurrentUser user = CurrentUser.require();
        return config.surveyors(user.stateCode());
    }

    private long requireSurveyor(String stateCode, Long surveyorUserId) {
        if (surveyorUserId == null) {
            throw ApiException.badRequest("Select a surveyor; this transaction needs a survey");
        }
        boolean known = config.surveyors(stateCode).stream()
                .anyMatch(s -> surveyorUserId.equals(((Number) s.get("id")).longValue()));
        if (!known) {
            throw ApiException.badRequest("User " + surveyorUserId + " is not an active surveyor");
        }
        return surveyorUserId;
    }

    /** The survey fee location follows the property's land type (Rural → Village, Urban → Town). */
    private String surveyLocationFor(String stateCode, String landTypeCode) {
        List<String> rows = jdbc.queryForList("""
                SELECT location_type FROM master.survey_fee
                 WHERE state_code IN (:stateCode, '*') AND land_type_code = :landType AND status = 'ACTIVE'
                 ORDER BY (state_code = '*'), display_order LIMIT 1
                """, new MapSqlParameterSource().addValue("stateCode", stateCode).addValue("landType", landTypeCode),
                String.class);
        if (rows.isEmpty()) {
            throw ApiException.badRequest("No survey fee is configured for land type "
                    + (landTypeCode == null ? "(not set on the property)" : landTypeCode));
        }
        return rows.get(0);
    }

    private void requireCoOwners(Map<String, Object> property) {
        Integer owners = jdbc.queryForObject("""
                SELECT count(*) FROM core.property_owner WHERE property_id = :id AND effective_to IS NULL
                """, new MapSqlParameterSource("id", property.get("id")), Integer.class);
        if (owners == null || owners < 2) {
            throw ApiException.badRequest("Release needs a property with two or more co-owners; "
                    + property.get("property_ref") + " has " + (owners == null ? 0 : owners) + " owner(s)");
        }
    }

    /** A transaction type with a default relationship category (Settlement, Gift, Release) always uses it. */
    private String effectiveRelationshipCategory(String stateCode, String deedTypeCode, String requested) {
        if (!config.isConfiguredTransactionType(stateCode, deedTypeCode)) {
            return requested;
        }
        Map<String, Object> type = config.transactionType(stateCode, deedTypeCode);
        Object defaultCategory = type == null ? null : type.get("default_relationship_category");
        return defaultCategory != null ? (String) defaultCategory : requested;
    }

    private String requireSurveyLocation(String stateCode, String locationType) {
        if (locationType == null || locationType.isBlank()) {
            throw ApiException.badRequest("Select the survey location type so the survey fee can be applied");
        }
        if (config.surveyFee(stateCode, locationType) == null) {
            throw ApiException.badRequest("No active survey fee for location type " + locationType);
        }
        return locationType;
    }

    /**
     * Sale carries its scope in the subtype; gift and settlement carry it explicitly;
     * the remaining types have exactly one possible scope.
     */
    private String resolveTransferScope(String deedTypeCode, String subtype, String explicitScope) {
        return switch (deedTypeCode) {
            case "SALE_FULL" -> "FULL_PROPERTY";
            case "SALE_UNDIVIDED_SHARE" -> "UNDIVIDED_SHARE";
            case "SALE_PARTIAL_SUBDIVISION", "PARTITION" -> SurveyRequirement.PHYSICAL_PARTIAL;
            case "RELEASE_RELINQUISHMENT" -> "UNDIVIDED_SHARE";
            case "GIFT", "SETTLEMENT" -> {
                if (explicitScope == null || explicitScope.isBlank()) {
                    throw ApiException.badRequest("transferScope is required for " + deedTypeCode);
                }
                yield explicitScope;
            }
            default -> explicitScope;
        };
    }

    @Transactional
    public Map<String, Object> updateDetails(String txnRef, DetailsRequest req) {
        CurrentUser user = CurrentUser.require();
        user.requirePermission("TXN_EDIT");
        TransactionContext ctx = repository.load(txnRef, user.stateCode());
        requireEditable(ctx);
        String relationshipCategory = effectiveRelationshipCategory(user.stateCode(), ctx.deedTypeCode(),
                req.relationshipCategory());
        requireRelationshipCategory(user.stateCode(), ctx.deedTypeCode(), relationshipCategory);

        jdbc.update("""
                UPDATE core.transaction SET
                    declared_consideration = :consideration,
                    mode_of_consideration = :mode,
                    extent_or_share_transferred = :extent,
                    extent_unit = :extentUnit,
                    relationship_category = :relationshipCategory,
                    basis_of_settlement = :basis,
                    share_being_released = :shareReleased,
                    resulting_subparcel_count = :subparcels,
                    guideline_value = :guidelineValue,
                    guideline_value_reference = :guidelineValueRef,
                    remarks = coalesce(:remarks, remarks)
                 WHERE id = :id
                """, new MapSqlParameterSource()
                .addValue("id", ctx.id())
                .addValue("consideration", req.declaredConsideration())
                .addValue("mode", req.modeOfConsideration())
                .addValue("extent", req.extentOrShareTransferred())
                .addValue("extentUnit", req.extentUnit())
                .addValue("relationshipCategory", relationshipCategory)
                .addValue("basis", req.basisOfSettlement())
                .addValue("shareReleased", req.shareBeingReleased())
                .addValue("subparcels", req.resultingSubparcelCount())
                .addValue("guidelineValue", req.guidelineValue())
                .addValue("guidelineValueRef", req.guidelineValueReference())
                .addValue("remarks", req.remarks()));

        audit.record("TRANSACTION_DETAILS_UPDATED", "TRANSACTION", String.valueOf(ctx.id()), txnRef,
                ctx.propertyRef(), Map.of("guidelineValue", String.valueOf(req.guidelineValue())), null);
        return detail(txnRef);
    }

    @Transactional
    public Map<String, Object> saveParties(String txnRef, List<PartyInput> parties) {
        CurrentUser user = CurrentUser.require();
        user.requirePermission("TXN_EDIT");
        TransactionContext ctx = repository.load(txnRef, user.stateCode());
        requireEditable(ctx);
        Integer otpConsents = jdbc.queryForObject("""
                SELECT count(*) FROM core.consent_record
                 WHERE transaction_id = :id AND coalesce(device_id, '') <> 'EKYC'
                """, new MapSqlParameterSource("id", ctx.id()), Integer.class);
        if (otpConsents != null && otpConsents > 0) {
            throw ApiException.conflict("Parties cannot be replaced after consent has been requested");
        }
        Map<String, Map<String, Object>> ekycBySideSeq = new LinkedHashMap<>();
        List<PartyInput> resolved = applyEkyc(user.stateCode(),
                restoreMaskedValues(ctx, resolveParties(ctx, parties)), ekycBySideSeq);
        TransactionTypeRules.validateParties(ctx.deedType(), resolved,
                code -> config.isActiveBloodRelation(user.stateCode(), code));
        validateEnteredParties(user.stateCode(), ctx.deedType(), resolved);

        jdbc.update("DELETE FROM core.consent_record WHERE transaction_id = :id AND device_id = 'EKYC'",
                new MapSqlParameterSource("id", ctx.id()));
        jdbc.update("DELETE FROM core.transaction_party WHERE transaction_id = :id",
                new MapSqlParameterSource("id", ctx.id()));

        Map<String, Integer> seqBySide = new LinkedHashMap<>();
        for (PartyInput p : resolved) {
            OwnerType.Form form = OwnerType.fromCode(p.ownerTypeCode()).map(OwnerType::form).orElse(null);
            PropertyService.RepresentativeInput rep = form == null || form.representativeRole() == null
                    ? null : p.representative();
            String ownAadhaar = twelveDigits(p.aadhaarNumber());
            String repAadhaar = rep == null ? null : twelveDigits(rep.aadhaarNumber());
            // Entities give Aadhaar consent through their representative.
            String aadhaar = ownAadhaar != null ? ownAadhaar : repAadhaar;
            boolean huf = form == OwnerType.Form.HUF && rep != null;
            int seq = seqBySide.merge(p.side(), 1, Integer::sum);
            String defaultRole = "SIDE_1".equals(p.side())
                    ? (String) ctx.deedType().get("side1_role")
                    : (String) ctx.deedType().get("side2_role");
            jdbc.update("""
                    INSERT INTO core.transaction_party (transaction_id, side, role, seq, party_type, owner_type_code,
                        name, aadhaar_hash, aadhaar_last4, aadhaar_salt_ref, karta_name, karta_aadhaar_hash, pan,
                        mobile, address, registration_no, representative_role, representative_name,
                        representative_designation, representative_aadhaar_last4, representative_pan,
                        representative_mobile, relationship_code, extent_transferred, authority_poa_reference,
                        property_owner_id, aadhaar_enc)
                    VALUES (:txnId, :side, :role, :seq, :partyType, :ownerType,
                        :name, :aadhaarHash, :last4, :saltRef, :kartaName, :kartaHash, :pan,
                        :mobile, :address, :registrationNo, :repRole, :repName,
                        :repDesignation, :repLast4, :repPan,
                        :repMobile, :relationshipCode, :extentTransferred, :authorityRef,
                        :propertyOwnerId, :aadhaarEnc)
                    """, new MapSqlParameterSource()
                    .addValue("txnId", ctx.id())
                    .addValue("side", p.side())
                    .addValue("role", p.role() != null ? p.role() : defaultRole)
                    .addValue("seq", seq)
                    .addValue("partyType", p.partyType())
                    .addValue("ownerType", p.ownerTypeCode())
                    .addValue("name", p.name())
                    .addValue("aadhaarHash", hashAadhaar(aadhaar))
                    .addValue("last4", last4(aadhaar))
                    .addValue("saltRef", aadhaar == null ? null : aadhaarSaltRef)
                    .addValue("kartaName", huf ? rep.name() : p.kartaName())
                    .addValue("kartaHash", hashAadhaar(huf ? repAadhaar : p.kartaAadhaarNumber()))
                    .addValue("pan", pii.protect(p.pan()))
                    .addValue("mobile", pii.protect(form != null && !form.ownerMobile() ? null : p.mobile()))
                    .addValue("address", pii.protect(p.address()))
                    .addValue("registrationNo", form != null && form.registrationNo() ? p.registrationNo() : null)
                    .addValue("repRole", rep == null ? null : form.representativeRole())
                    .addValue("repName", rep == null ? null : rep.name())
                    .addValue("repDesignation", rep == null || !form.representativeDesignation() ? null : rep.designation())
                    .addValue("repLast4", last4(repAadhaar))
                    .addValue("repPan", pii.protect(rep == null ? null : rep.pan()))
                    .addValue("repMobile", pii.protect(rep == null || !form.representativeMobile() ? null : rep.mobile()))
                    .addValue("relationshipCode", p.relationshipCode())
                    .addValue("extentTransferred", p.extentTransferred())
                    .addValue("authorityRef", p.authorityPoaReference())
                    .addValue("propertyOwnerId", p.propertyOwnerId())
                    .addValue("aadhaarEnc", pii.protect(aadhaar)));
        }

        ekycBySideSeq.forEach((key, profile) -> {
            String[] sideSeq = key.split("#");
            jdbc.update("""
                    INSERT INTO core.consent_record (transaction_id, party_id, aadhaar_hash, otp_request_reference,
                        status, requested_at, verified_at, attempt_count, device_id, officer_user_id,
                        consent_text_version, otp_mode)
                    SELECT :txnId, p.id, p.aadhaar_hash, :reference, 'VERIFIED', now(), now(), 1, 'EKYC', :officer,
                           'EKYC-v1', :mode
                      FROM core.transaction_party p
                     WHERE p.transaction_id = :txnId AND p.side = :side AND p.seq = :seq
                    """, new MapSqlParameterSource()
                    .addValue("txnId", ctx.id())
                    .addValue("side", sideSeq[0])
                    .addValue("seq", Integer.parseInt(sideSeq[1]))
                    .addValue("reference", String.valueOf(profile.get("ekycRef")))
                    .addValue("officer", user.id())
                    .addValue("mode", String.valueOf(profile.getOrDefault("otpMode", "MOCK"))));
        });

        TransactionContext updated = repository.load(txnRef, user.stateCode());
        validation.evaluate(updated, "PARTY", true);
        audit.record("PARTIES_SAVED", "TRANSACTION", String.valueOf(ctx.id()), txnRef, ctx.propertyRef(),
                Map.of("partyCount", resolved.size()), null);
        return detail(txnRef);
    }

    private in.gov.slate.consent.AadhaarEkycService ekyc;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setAadhaarEkycService(in.gov.slate.consent.AadhaarEkycService ekyc) {
        this.ekyc = ekyc;
    }

    /**
     * Second-party individuals whose Aadhaar was verified by OTP e-KYC take name, address and mobile
     * from the Aadhaar profile (PAN stays as entered); their consent is recorded as verified.
     */
    private List<PartyInput> applyEkyc(String stateCode, List<PartyInput> parties,
                                       Map<String, Map<String, Object>> ekycBySideSeq) {
        if (ekyc == null) {
            return parties;
        }
        Map<String, Integer> seqBySide = new LinkedHashMap<>();
        List<PartyInput> out = new java.util.ArrayList<>();
        for (PartyInput p : parties) {
            int seq = seqBySide.merge(p.side(), 1, Integer::sum);
            Map<String, Object> profile = "SIDE_2".equals(p.side()) && p.propertyOwnerId() == null
                    ? ekyc.verifiedProfile(stateCode, p.aadhaarNumber()) : null;
            if (profile == null) {
                out.add(p);
                continue;
            }
            ekycBySideSeq.put(p.side() + "#" + seq, profile);
            out.add(new PartyInput(p.side(), p.role(), p.partyType(), p.ownerTypeCode(),
                    String.valueOf(profile.get("name")), p.aadhaarNumber(), p.kartaName(), p.kartaAadhaarNumber(),
                    p.pan(), String.valueOf(profile.get("mobile")), String.valueOf(profile.get("address")),
                    p.registrationNo(), p.representative(), p.relationshipCode(), p.extentTransferred(),
                    p.authorityPoaReference(), p.propertyOwnerId()));
        }
        return out;
    }

    /**
     * First-party rows come from the property's current owners (all of them, or the ones
     * referenced by propertyOwnerId); second-party rows are taken as entered.
     */
    private List<PartyInput> resolveParties(TransactionContext ctx, List<PartyInput> parties) {
        List<Map<String, Object>> owners = pii.revealRows(jdbc.queryForList("""
                SELECT id, owner_type_code, owner_name, aadhaar_number, pan, mobile, address, registration_no,
                       representative_name, representative_designation, representative_aadhaar,
                       representative_pan, representative_mobile
                  FROM core.property_owner
                 WHERE property_id = :propertyId AND effective_to IS NULL
                 ORDER BY id
                """, new MapSqlParameterSource("propertyId", ctx.transaction().get("property_id"))));
        java.util.Set<Long> selected = parties.stream()
                .filter(p -> "SIDE_1".equals(p.side()) && p.propertyOwnerId() != null)
                .map(PartyInput::propertyOwnerId)
                .collect(java.util.stream.Collectors.toCollection(java.util.LinkedHashSet::new));
        List<Map<String, Object>> chosen = selected.isEmpty() ? owners : owners.stream()
                .filter(o -> selected.contains(((Number) o.get("id")).longValue()))
                .toList();
        if (chosen.size() != selected.size() && !selected.isEmpty()) {
            throw ApiException.badRequest("Selected owner is not a current owner of property " + ctx.propertyRef());
        }
        if (chosen.isEmpty()) {
            throw ApiException.badRequest("Property " + ctx.propertyRef() + " has no recorded owners");
        }
        boolean release = "RELEASE".equals(ctx.deedTypeCode());
        List<Map<String, Object>> releasees = release ? releasees(ctx, parties, owners, selected) : List.of();
        List<PartyInput> out = new java.util.ArrayList<>();
        for (Map<String, Object> o : chosen) {
            out.add(ownerParty("SIDE_1", o, side1Extent(parties, ((Number) o.get("id")).longValue())));
        }
        for (Map<String, Object> o : releasees) {
            out.add(ownerParty("SIDE_2", o, null));
        }
        parties.stream().filter(p -> !"SIDE_1".equals(p.side()) && !release)
                .map(p -> p.ownerTypeCode() == null ? p : new PartyInput(p.side(), p.role(),
                        ownerPartyType(p.ownerTypeCode()), p.ownerTypeCode(), p.name(), p.aadhaarNumber(),
                        p.kartaName(), p.kartaAadhaarNumber(), p.pan(), p.mobile(), p.address(),
                        p.registrationNo(), p.representative(), p.relationshipCode(), p.extentTransferred(),
                        p.authorityPoaReference(), null))
                .forEach(out::add);
        return out;
    }

    /**
     * Release is between current co-owners only: releasors (SIDE_1) leave the title and the releasees
     * (SIDE_2) are the co-owners who stay. Both are picked by propertyOwnerId.
     */
    private static List<Map<String, Object>> releasees(TransactionContext ctx, List<PartyInput> parties,
                                                       List<Map<String, Object>> owners, java.util.Set<Long> releasors) {
        if (releasors.isEmpty()) {
            throw ApiException.badRequest("Select the releasor(s) from the current co-owners");
        }
        java.util.Set<Long> ids = new java.util.LinkedHashSet<>();
        for (PartyInput p : parties) {
            if ("SIDE_1".equals(p.side())) {
                continue;
            }
            if (p.propertyOwnerId() == null) {
                throw ApiException.badRequest("A releasee must be one of the current co-owners of " + ctx.propertyRef());
            }
            ids.add(p.propertyOwnerId());
        }
        if (ids.isEmpty()) {
            throw ApiException.badRequest("Select at least one releasee from the remaining co-owners");
        }
        if (ids.stream().anyMatch(releasors::contains)) {
            throw ApiException.badRequest("A co-owner cannot be both releasor and releasee");
        }
        List<Map<String, Object>> out = owners.stream()
                .filter(o -> ids.contains(((Number) o.get("id")).longValue())).toList();
        if (out.size() != ids.size()) {
            throw ApiException.badRequest("Selected releasee is not a current owner of property " + ctx.propertyRef());
        }
        return out;
    }

    private static PartyInput ownerParty(String side, Map<String, Object> o, BigDecimal extent) {
        String ownerType = (String) o.get("owner_type_code");
        String repName = (String) o.get("representative_name");
        PropertyService.RepresentativeInput rep = repName == null ? null
                : new PropertyService.RepresentativeInput(repName, (String) o.get("representative_designation"),
                        (String) o.get("representative_aadhaar"), (String) o.get("representative_pan"),
                        (String) o.get("representative_mobile"));
        return new PartyInput(side, null, ownerPartyType(ownerType), ownerType,
                (String) o.get("owner_name"), (String) o.get("aadhaar_number"), null, null,
                (String) o.get("pan"), (String) o.get("mobile"), (String) o.get("address"),
                (String) o.get("registration_no"), rep, null, extent, null, ((Number) o.get("id")).longValue());
    }

    private static BigDecimal side1Extent(List<PartyInput> parties, long ownerId) {
        return parties.stream()
                .filter(p -> "SIDE_1".equals(p.side()) && p.propertyOwnerId() != null && p.propertyOwnerId() == ownerId)
                .map(PartyInput::extentTransferred).filter(java.util.Objects::nonNull).findFirst().orElse(null);
    }

    /**
     * Saved parties come back to the screen with PAN and mobile masked. When a party is saved
     * again unchanged, the masked value is swapped back for the stored one of the same party.
     */
    private List<PartyInput> restoreMaskedValues(TransactionContext ctx, List<PartyInput> parties) {
        List<PartyInput> out = new java.util.ArrayList<>();
        for (PartyInput p : parties) {
            Map<String, Object> existing = "SIDE_1".equals(p.side()) || p.name() == null ? null
                    : ctx.side(p.side()).stream()
                            .filter(e -> p.name().trim().equalsIgnoreCase(String.valueOf(e.get("name")).trim()))
                            .findFirst().orElse(null);
            if (existing == null) {
                out.add(p);
                continue;
            }
            PropertyService.RepresentativeInput rep = p.representative() == null ? null
                    : new PropertyService.RepresentativeInput(p.representative().name(),
                            p.representative().designation(), p.representative().aadhaarNumber(),
                            unmask("representative_pan", p.representative().pan(), existing),
                            unmask("representative_mobile", p.representative().mobile(), existing));
            out.add(new PartyInput(p.side(), p.role(), p.partyType(), p.ownerTypeCode(), p.name(), p.aadhaarNumber(),
                    p.kartaName(), p.kartaAadhaarNumber(), unmask("pan", p.pan(), existing),
                    unmask("mobile", p.mobile(), existing), p.address(), p.registrationNo(), rep,
                    p.relationshipCode(), p.extentTransferred(), p.authorityPoaReference(), p.propertyOwnerId()));
        }
        return out;
    }

    private static String unmask(String field, String input, Map<String, Object> existing) {
        String stored = (String) existing.get(field);
        return in.gov.slate.common.PiiCrypto.isMaskOf(field, input, stored) ? stored : input;
    }

    private static String ownerPartyType(String ownerTypeCode) {
        if (ownerTypeCode == null || "INDIVIDUAL".equals(ownerTypeCode) || "SOLE_PROPRIETORSHIP".equals(ownerTypeCode)) {
            return "INDIVIDUAL";
        }
        return "HUF".equals(ownerTypeCode) ? "HUF" : "INSTITUTION";
    }

    /**
     * Incoming parties share one owner type (the buyer type) and carry the same type-specific fields as
     * Mint Property owners. Rows copied from existing property owners are not re-validated.
     */
    private void validateEnteredParties(String stateCode, Map<String, Object> deedType, List<PartyInput> parties) {
        List<PartyInput> entered = parties.stream().filter(p -> p.propertyOwnerId() == null).toList();
        if (entered.isEmpty()) {
            return;
        }
        String label = java.util.Objects.requireNonNullElse((String) deedType.get("second_party_label"), "Buyer");
        java.util.Set<String> types = new java.util.HashSet<>();
        entered.forEach(p -> types.add(p.ownerTypeCode()));
        if (types.contains(null)) {
            throw ApiException.badRequest("Select the " + label.toLowerCase() + " type");
        }
        if (types.size() > 1) {
            throw ApiException.badRequest("All " + label.toLowerCase() + "s must have the same "
                    + label.toLowerCase() + " type");
        }
        String code = types.iterator().next();
        OwnerType type = OwnerType.fromCode(code)
                .orElseThrow(() -> ApiException.badRequest("Unknown " + label.toLowerCase() + " type " + code));
        Boolean multiple = properties.allowsMultipleOwners(stateCode, code);
        if (multiple == null) {
            throw ApiException.badRequest(label + " type " + code + " is not configured");
        }
        if (entered.size() > 1 && !multiple) {
            throw ApiException.badRequest("Only one " + label.toLowerCase() + " can be recorded for type " + code);
        }
        for (int i = 0; i < entered.size(); i++) {
            PartyInput p = entered.get(i);
            PropertyService.validateOwnerFields(type.form(), label + " " + (i + 1) + ": ",
                    new PropertyService.OwnerInput(p.name(), p.aadhaarNumber(), p.pan(), p.mobile(), p.address(),
                            p.registrationNo(), p.representative()));
        }
    }

    private static String twelveDigits(String value) {
        if (value == null) {
            return null;
        }
        String compact = value.replaceAll("[\\s-]", "");
        return AADHAAR.matcher(compact).matches() ? compact : null;
    }

    public record PartyAadhaarInput(String aadhaarNumber) {
    }

    /** Records Aadhaar for a party that has none on record so consent OTP can be requested. */
    @Transactional
    public Map<String, Object> savePartyAadhaar(String txnRef, long partyId, String aadhaarNumber) {
        CurrentUser user = CurrentUser.require();
        user.requirePermission("TXN_EDIT");
        TransactionContext ctx = repository.load(txnRef, user.stateCode());
        if (!List.of("DRAFT", "CONSENT_PENDING").contains(ctx.status())) {
            throw ApiException.conflict("Transaction " + ctx.txnRef() + " is " + ctx.status()
                    + "; Aadhaar can only be added before consent is complete");
        }
        Map<String, Object> party = ctx.parties().stream()
                .filter(p -> ((Number) p.get("id")).longValue() == partyId)
                .findFirst()
                .orElseThrow(() -> ApiException.notFound("Party " + partyId + " on " + txnRef));
        String aadhaar = twelveDigits(aadhaarNumber);
        if (aadhaar == null) {
            throw ApiException.badRequest("Aadhaar must contain exactly 12 digits");
        }
        if (Boolean.TRUE.equals(party.get("aadhaar_captured")) && !sameAadhaar(partyId, aadhaar)) {
            throw ApiException.conflict("Party " + party.get("name") + " already has Aadhaar on record");
        }
        storePartyAadhaar(ctx.id(), partyId, aadhaar);
        audit.record("PARTY_AADHAAR_CAPTURED", "TRANSACTION", String.valueOf(ctx.id()), txnRef, ctx.propertyRef(),
                Map.of("partyId", partyId), null);
        return detail(txnRef);
    }

    /**
     * Owner-derived parties saved while the owner's Aadhaar was missing or badly formatted pick it
     * up again from the current owner record. Returns true when any party was updated.
     */
    @Transactional
    public boolean fillMissingOwnerAadhaar(TransactionContext ctx) {
        boolean updated = false;
        for (Map<String, Object> party : ctx.parties()) {
            if (Boolean.TRUE.equals(party.get("aadhaar_captured")) || party.get("property_owner_id") == null) {
                continue;
            }
            List<Map<String, Object>> owners = jdbc.queryForList(
                    "SELECT aadhaar_number, representative_aadhaar FROM core.property_owner WHERE id = :id",
                    new MapSqlParameterSource("id", ((Number) party.get("property_owner_id")).longValue()));
            if (owners.isEmpty()) {
                continue;
            }
            String aadhaar = twelveDigits(pii.reveal((String) owners.get(0).get("aadhaar_number")));
            if (aadhaar == null) {
                aadhaar = twelveDigits(pii.reveal((String) owners.get(0).get("representative_aadhaar")));
            }
            if (aadhaar != null) {
                storePartyAadhaar(ctx.id(), ((Number) party.get("id")).longValue(), aadhaar);
                updated = true;
            }
        }
        return updated;
    }

    /** Re-entering the same Aadhaar for a captured party is allowed (the live OTP needs the full number). */
    private boolean sameAadhaar(long partyId, String aadhaar) {
        byte[] stored = jdbc.query("SELECT aadhaar_hash FROM core.transaction_party WHERE id = :id",
                new MapSqlParameterSource("id", partyId), rs -> rs.next() ? rs.getBytes(1) : null);
        return stored != null && java.util.Arrays.equals(stored, hashAadhaar(aadhaar));
    }

    /**
     * The full Aadhaar of a party for the live Aadhaar OTP API: the encrypted copy kept until consent,
     * else the linked property owner's. Null when neither is on record.
     */
    public String partyAadhaarForOtp(long partyId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT aadhaar_enc, property_owner_id FROM core.transaction_party WHERE id = :id",
                new MapSqlParameterSource("id", partyId));
        if (rows.isEmpty()) {
            return null;
        }
        String aadhaar = twelveDigits(pii.reveal((String) rows.get(0).get("aadhaar_enc")));
        Object ownerId = rows.get(0).get("property_owner_id");
        if (aadhaar == null && ownerId != null) {
            List<Map<String, Object>> owners = jdbc.queryForList(
                    "SELECT aadhaar_number, representative_aadhaar FROM core.property_owner WHERE id = :id",
                    new MapSqlParameterSource("id", ((Number) ownerId).longValue()));
            if (!owners.isEmpty()) {
                aadhaar = twelveDigits(pii.reveal((String) owners.get(0).get("aadhaar_number")));
                if (aadhaar == null) {
                    aadhaar = twelveDigits(pii.reveal((String) owners.get(0).get("representative_aadhaar")));
                }
            }
        }
        return aadhaar;
    }

    /** Once consent is verified the encrypted full Aadhaar is no longer needed. */
    public void forgetPartyAadhaar(long partyId) {
        jdbc.update("UPDATE core.transaction_party SET aadhaar_enc = NULL WHERE id = :id",
                new MapSqlParameterSource("id", partyId));
    }

    private void storePartyAadhaar(long txnId, long partyId, String aadhaar) {
        jdbc.update("""
                UPDATE core.transaction_party
                   SET aadhaar_hash = :hash, aadhaar_last4 = :last4, aadhaar_salt_ref = :saltRef,
                       aadhaar_enc = :enc,
                       representative_aadhaar_last4 = CASE WHEN representative_role IS NOT NULL
                           THEN :last4 ELSE representative_aadhaar_last4 END
                 WHERE id = :partyId AND transaction_id = :txnId
                """, new MapSqlParameterSource()
                .addValue("hash", hashAadhaar(aadhaar))
                .addValue("last4", last4(aadhaar))
                .addValue("saltRef", aadhaarSaltRef)
                .addValue("enc", pii.protect(aadhaar))
                .addValue("partyId", partyId)
                .addValue("txnId", txnId));
    }

    @Transactional
    public Map<String, Object> saveWitnesses(String txnRef, List<WitnessInput> witnesses) {
        CurrentUser user = CurrentUser.require();
        user.requirePermission("TXN_EDIT");
        TransactionContext ctx = repository.load(txnRef, user.stateCode());
        requireEditable(ctx);
        jdbc.update("UPDATE core.witness SET is_active = 'N' WHERE transaction_id = :id AND is_active = 'Y'",
                new MapSqlParameterSource("id", ctx.id()));
        int seq = 0;
        for (WitnessInput input : witnesses) {
            seq++;
            WitnessInput w = input;
            Map<String, Object> profile = ekyc != null && "AADHAAR".equals(input.idProofType())
                    ? ekyc.verifiedProfile(user.stateCode(), input.idProofRef()) : null;
            if (profile != null) {
                w = new WitnessInput(String.valueOf(profile.get("name")), String.valueOf(profile.get("address")),
                        input.idProofType(), "XXXX-XXXX-" + profile.get("aadhaarLast4"));
            }
            jdbc.update("""
                    INSERT INTO core.witness (transaction_id, seq, name, address, id_proof_type, id_proof_ref, is_active)
                    VALUES (:txnId, :seq, :name, :address, :type, :ref, 'Y')
                    """, new MapSqlParameterSource()
                    .addValue("txnId", ctx.id())
                    .addValue("seq", seq)
                    .addValue("name", w.name())
                    .addValue("address", pii.protect(w.address()))
                    .addValue("type", w.idProofType())
                    .addValue("ref", w.idProofRef()));
        }
        audit.record("WITNESSES_SAVED", "TRANSACTION", String.valueOf(ctx.id()), txnRef, ctx.propertyRef(),
                Map.of("witnessCount", witnesses.size()), null);
        return detail(txnRef);
    }

    @Transactional
    public Map<String, Object> transition(String txnRef, String actionCode, String reason) {
        CurrentUser user = CurrentUser.require();
        TransactionContext ctx = repository.load(txnRef, user.stateCode());
        workflow.apply(ctx, actionCode, reason, user);
        return detail(txnRef);
    }

    @Transactional
    public void deleteDraft(String txnRef) {
        CurrentUser user = CurrentUser.require();
        user.requirePermission("TXN_EDIT");
        TransactionContext ctx = repository.load(txnRef, user.stateCode());
        if (!"DRAFT".equals(ctx.status())) {
            throw ApiException.conflict("Only a Draft transaction can be deleted; " + ctx.txnRef() + " is "
                    + ctx.status() + ". Use Withdraw instead.");
        }
        var params = new MapSqlParameterSource("id", ctx.id());
        for (String sql : List.of(
                "UPDATE core.partition_member SET parent_member_id = NULL WHERE transaction_id = :id",
                "DELETE FROM core.partition_member WHERE transaction_id = :id",
                "DELETE FROM core.consent_record WHERE transaction_id = :id",
                "DELETE FROM core.document_content WHERE document_id IN "
                        + "(SELECT id FROM core.document WHERE transaction_id = :id)",
                "DELETE FROM core.document WHERE transaction_id = :id",
                "DELETE FROM core.transaction_schedule_survey WHERE schedule_id IN "
                        + "(SELECT id FROM core.transaction_schedule WHERE transaction_id = :id)",
                "DELETE FROM core.transaction_schedule WHERE transaction_id = :id",
                "DELETE FROM core.fee_calculation_line WHERE fee_calculation_id IN "
                        + "(SELECT id FROM core.fee_calculation WHERE transaction_id = :id)",
                "DELETE FROM core.fee_calculation WHERE transaction_id = :id",
                "DELETE FROM core.witness WHERE transaction_id = :id",
                "DELETE FROM core.transaction_property WHERE transaction_id = :id",
                "UPDATE core.property_owner SET transaction_id = NULL WHERE transaction_id = :id",
                "DELETE FROM core.transaction_party WHERE transaction_id = :id",
                "DELETE FROM core.transaction WHERE id = :id")) {
            jdbc.update(sql, params);
        }
        audit.record(AuditEvent.of("TRANSACTION_DELETED")
                .entity("TRANSACTION", String.valueOf(ctx.id()))
                .transactionRef(ctx.txnRef())
                .propertyRef(ctx.propertyRef())
                .before(Map.of("status", ctx.status()))
                .detail("Draft transaction deleted"));
    }

    private void requireRelationshipCategory(String stateCode, String transactionType, String category) {
        if (category != null && !category.isBlank()
                && !config.isFeeRelationshipCategory(stateCode, transactionType, category)) {
            throw ApiException.badRequest("Relationship category " + category + " is not configured for "
                    + transactionType);
        }
    }

    /** A schedule's value is the total of its survey-level values when any are entered, else its own value. */
    static BigDecimal scheduleValue(ScheduleInput schedule) {
        List<ScheduleSurveyInput> surveys = schedule.surveys() == null ? List.of() : schedule.surveys();
        boolean surveyValues = surveys.stream().anyMatch(s -> s.value() != null);
        BigDecimal value = surveyValues
                ? surveys.stream().map(s -> s.value() == null ? BigDecimal.ZERO : s.value())
                        .reduce(BigDecimal.ZERO, BigDecimal::add)
                : schedule.value();
        if (value == null || value.signum() <= 0) {
            throw ApiException.badRequest("Enter a value above zero for " + schedule.label());
        }
        return value;
    }

    @Transactional
    public Map<String, Object> saveSchedules(String txnRef, List<ScheduleInput> schedules) {
        CurrentUser user = CurrentUser.require();
        user.requirePermission("TXN_EDIT");
        TransactionContext ctx = repository.load(txnRef, user.stateCode());
        requireEditable(ctx);
        if (ctx.paidTotal().signum() > 0) {
            throw ApiException.conflict("Schedules cannot be changed after payment has been recorded");
        }
        List<ScheduleInput> input = schedules == null ? List.of() : schedules;
        Set<String> labels = new HashSet<>();
        for (ScheduleInput schedule : input) {
            if (schedule.label() == null || schedule.label().isBlank()) {
                throw ApiException.badRequest("Every schedule needs a name, e.g. Schedule A");
            }
            if (!labels.add(schedule.label().trim().toUpperCase())) {
                throw ApiException.badRequest("Schedule " + schedule.label() + " is entered twice");
            }
            for (ScheduleSurveyInput survey : schedule.surveys() == null ? List.<ScheduleSurveyInput>of()
                    : schedule.surveys()) {
                if (survey.surveyNo() == null || survey.surveyNo().isBlank()) {
                    throw ApiException.badRequest("Enter the survey number for each line in " + schedule.label());
                }
                if (survey.value() != null && survey.value().signum() < 0) {
                    throw ApiException.badRequest("Survey values in " + schedule.label() + " cannot be negative");
                }
            }
            scheduleValue(schedule);
        }

        jdbc.update("DELETE FROM core.transaction_schedule WHERE transaction_id = :txnId",
                new MapSqlParameterSource("txnId", ctx.id()));
        int seq = 0;
        for (ScheduleInput schedule : input) {
            Long scheduleId = jdbc.queryForObject("""
                    INSERT INTO core.transaction_schedule (transaction_id, seq, label, manual_value, schedule_value)
                    VALUES (:txnId, :seq, :label, :manualValue, :scheduleValue)
                    RETURNING id
                    """, new MapSqlParameterSource()
                    .addValue("txnId", ctx.id())
                    .addValue("seq", ++seq)
                    .addValue("label", schedule.label().trim())
                    .addValue("manualValue", schedule.value())
                    .addValue("scheduleValue", scheduleValue(schedule)), Long.class);
            int surveySeq = 0;
            for (ScheduleSurveyInput survey : schedule.surveys() == null ? List.<ScheduleSurveyInput>of()
                    : schedule.surveys()) {
                jdbc.update("""
                        INSERT INTO core.transaction_schedule_survey (schedule_id, seq, survey_no, subdivision_no, value)
                        VALUES (:scheduleId, :seq, :surveyNo, :subdivisionNo, :value)
                        """, new MapSqlParameterSource()
                        .addValue("scheduleId", scheduleId)
                        .addValue("seq", ++surveySeq)
                        .addValue("surveyNo", survey.surveyNo().trim())
                        .addValue("subdivisionNo", survey.subdivisionNo() == null || survey.subdivisionNo().isBlank()
                                ? null : survey.subdivisionNo().trim())
                        .addValue("value", survey.value()));
            }
        }
        audit.record("TRANSACTION_SCHEDULES_SAVED", "TRANSACTION", String.valueOf(ctx.id()), txnRef,
                ctx.propertyRef(), Map.of("schedules", input.size()), null);
        return detail(txnRef);
    }

    private List<Map<String, Object>> schedulesOf(long txnId) {
        var param = new MapSqlParameterSource("txnId", txnId);
        List<Map<String, Object>> surveys = jdbc.queryForList("""
                SELECT ss.schedule_id, ss.survey_no, ss.subdivision_no, ss.value
                  FROM core.transaction_schedule_survey ss
                  JOIN core.transaction_schedule s ON s.id = ss.schedule_id
                 WHERE s.transaction_id = :txnId ORDER BY ss.seq
                """, param);
        return jdbc.queryForList("""
                SELECT id, seq, label, manual_value, schedule_value FROM core.transaction_schedule
                 WHERE transaction_id = :txnId ORDER BY seq
                """, param).stream().map(schedule -> {
                    Map<String, Object> out = new LinkedHashMap<>(schedule);
                    out.put("surveys", surveys.stream()
                            .filter(s -> ((Number) s.get("schedule_id")).longValue()
                                    == ((Number) schedule.get("id")).longValue())
                            .toList());
                    return out;
                }).toList();
    }

    public Map<String, Object> detail(String txnRef) {
        CurrentUser user = CurrentUser.require();
        TransactionContext ctx = repository.load(txnRef, user.stateCode());
        Map<String, Object> out = new LinkedHashMap<>(ctx.transaction());
        out.put("property", ctx.property());
        out.put("deedType", ctx.deedType());
        out.put("parties", ctx.parties());
        out.put("childProperties", jdbc.queryForList(in.gov.slate.registration.RegistrationService.CHILD_PROPERTIES_SQL,
                new MapSqlParameterSource("txnId", ctx.id())));
        out.put("tokenBlocks", jdbc.queryForList(in.gov.slate.chain.TokenService.TRANSACTION_BLOCKS_SQL,
                new MapSqlParameterSource("txnId", ctx.id())));
        out.put("witnesses", ctx.witnesses());
        out.put("consents", ctx.consents());
        String stateCode = (String) ctx.transaction().get("state_code");
        Map<String, RuleOutcomePolicy> rulePolicies = config.ruleOutcomePolicies(stateCode);
        out.put("ruleCheckResults", ctx.ruleResults().stream().map(result -> {
            Map<String, Object> row = new LinkedHashMap<>(result);
            row.put("blocking", rulePolicies.getOrDefault((String) result.get("engine"), RuleOutcomePolicy.DEFAULT)
                    .blocks((String) result.get("overall_outcome"), (String) result.get("reason_code")));
            return row;
        }).toList());
        out.put("ruleCheckPolicy", config.ruleOutcomePolicyView(stateCode));
        out.put("feeCalculation", ctx.feeCalculation());
        out.put("schedules", schedulesOf(ctx.id()));
        out.put("feeScheduleLines", ctx.feeCalculation() == null ? List.of() : jdbc.queryForList("""
                SELECT schedule_label, schedule_value, stamp_duty, registration_fee
                  FROM core.fee_calculation_line WHERE fee_calculation_id = :id ORDER BY seq
                """, new MapSqlParameterSource("id", ctx.feeCalculation().get("id"))));
        out.put("payments", ctx.payments());
        out.put("registeredOwners", ctx.propertyOwners());
        out.put("surveyParcels", ctx.surveyParcels());
        Object surveyorId = ctx.transaction().get("assigned_surveyor_id");
        out.put("assignedSurveyor", surveyorId == null ? null : config.surveyors(user.stateCode()).stream()
                .filter(s -> ((Number) s.get("id")).longValue() == ((Number) surveyorId).longValue())
                .findFirst().orElse(null));
        Object locationType = ctx.transaction().get("survey_location_type");
        out.put("surveyFeeConfig", locationType == null ? null
                : config.surveyFee(user.stateCode(), (String) locationType));
        out.put("availableActions", workflow.availableActions(ctx, user));
        out.put("validation", validation.evaluate(ctx, "TRANSACTION", false));
        out.put("stages", config.workflow(user.stateCode(), ctx.deedTypeCode()).get("stages"));
        out.put("registrationResult", jdbc.queryForList(
                "SELECT * FROM core.registration_result WHERE transaction_id = :id",
                new MapSqlParameterSource("id", ctx.id())));
        out.put("mutation", jdbc.queryForList(
                "SELECT * FROM revenue.proposed_mutation WHERE transaction_id = :id",
                new MapSqlParameterSource("id", ctx.id())));
        return out;
    }

    public List<Map<String, Object>> queue(String status, String stage, String sroCode, int limit) {
        CurrentUser user = CurrentUser.require();
        return jdbc.queryForList("""
                SELECT * FROM rpt.transaction_queue_view
                 WHERE state_code = :stateCode
                   AND (CAST(:status AS text) IS NULL AND status <> 'WITHDRAWN' OR status = :status)
                   AND (CAST(:stage AS text) IS NULL OR current_stage_code = :stage)
                   AND (CAST(:sroCode AS text) IS NULL OR sro_code = :sroCode)
                 ORDER BY initiated_at DESC
                 LIMIT :limit
                """, new MapSqlParameterSource()
                .addValue("stateCode", user.stateCode())
                .addValue("status", blankToNull(status))
                .addValue("stage", blankToNull(stage))
                .addValue("sroCode", blankToNull(sroCode))
                .addValue("limit", limit));
    }

    private void requireEditable(TransactionContext ctx) {
        List<String> editable = List.of("DRAFT", "CONSENT_PENDING", "RULE_CHECK_PENDING", "EXCEPTION",
                "FEE_PAYMENT_PENDING");
        if (!editable.contains(ctx.status())) {
            throw ApiException.conflict("Transaction " + ctx.txnRef() + " is " + ctx.status() + " and cannot be edited");
        }
    }

    private byte[] hashAadhaar(String aadhaar) {
        return (aadhaar == null || aadhaar.isBlank()) ? null : Hashes.aadhaarHash(aadhaar, aadhaarSalt);
    }

    private String last4(String aadhaar) {
        return (aadhaar == null || aadhaar.length() < 4) ? null : aadhaar.substring(aadhaar.length() - 4);
    }

    private String blankToNull(String s) {
        return (s == null || s.isBlank()) ? null : s;
    }
}
