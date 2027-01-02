package in.gov.slate.property;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import in.gov.slate.common.ApiException;
import in.gov.slate.common.AuditService;
import in.gov.slate.common.CurrentUser;
import in.gov.slate.common.NumberingService;
import in.gov.slate.location.LocationService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * Property entry creates a property reference and nothing else: no token, no
 * rule check, no consent request. Those only happen inside a transaction.
 */
@Service
public class PropertyService {

  private static final int MAX_BOUNDARY_MEASUREMENTS = 8;
  private static final java.util.regex.Pattern AADHAAR = java.util.regex.Pattern.compile("\\d{12}");
  private static final java.util.regex.Pattern PAN = java.util.regex.Pattern.compile("[A-Z]{5}[0-9]{4}[A-Z]");
  private static final java.util.regex.Pattern MOBILE = java.util.regex.Pattern.compile("[6-9]\\d{9}");
  private static final java.util.regex.Pattern CIN = java.util.regex.Pattern.compile("[LU]\\d{5}[A-Z]{2}\\d{4}[A-Z]{3}\\d{6}");
  private static final java.util.regex.Pattern LLPIN = java.util.regex.Pattern.compile("[A-Z]{3}-\\d{4}");
  private static final Set<String> BOUNDARY_POINTS = Set.of("NORTH", "SOUTH", "EAST", "WEST",
      "NORTH_EAST", "NORTH_WEST", "SOUTH_EAST", "SOUTH_WEST");

    private final NamedParameterJdbcTemplate jdbc;
    private final NumberingService numbering;
    private final AuditService audit;
    private final LocationService locations;

    public PropertyService(NamedParameterJdbcTemplate jdbc, NumberingService numbering, AuditService audit,
                           LocationService locations) {
        this.jdbc = jdbc;
        this.numbering = numbering;
        this.audit = audit;
        this.locations = locations;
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

    public record OwnerInput(@NotBlank String ownerName, String aadhaarNumber, String pan,
                             String mobile, String address, String registrationNo,
                             RepresentativeInput representative) {
    }

    public record SurveyRecordInput(String ulpin, String surveyNo, String subdivisionNo, BigDecimal extentValue,
                                    String extentUnit) {
    }

    public record RepresentativeInput(String name, String designation, String aadhaarNumber, String pan,
                                      String mobile) {
    }

        public record BoundaryMeasurementInput(
          @NotBlank @Pattern(regexp = "NORTH|SOUTH|EAST|WEST|NORTH_EAST|NORTH_WEST|SOUTH_EAST|SOUTH_WEST") String fromPoint,
          @NotBlank @Pattern(regexp = "NORTH|SOUTH|EAST|WEST|NORTH_EAST|NORTH_WEST|SOUTH_EAST|SOUTH_WEST") String toPoint,
          @NotNull @DecimalMin(value = "0", inclusive = false) BigDecimal value,
          @NotBlank String unit) {
        }

        public record ChainOfTitleInput(
          @NotBlank String executorName,
          @NotBlank String claimantName,
          @NotNull LocalDate transactionDate,
          @NotBlank String natureOfTransaction,
          String referenceNo,
          @NotBlank String surveyNo) {
        }

    public record CreatePropertyRequest(
            String ulpin,
            @NotBlank String propertyTypeCode,
            String natureOfTitleCode,
            String landTypeCode,
            String classificationCode,
            String ownerTypeCode,
            BigDecimal extentValue,
            String extentUnit,
            String surveyNo,
            String subdivisionNo,
            String oldSurveyReference,
            String fmbReferenceNo,
            @NotBlank String districtCode,
            String talukCode,
            String villageCode,
            @NotBlank String sroCode,
            String panchayat,
            String wardNo,
            String street,
            String doorNo,
            String boundaryNorth,
            String boundarySouth,
            String boundaryEast,
            String boundaryWest,
            BigDecimal guidelineValue,
            String guidelineValueReference,
            Boolean isApartmentUnit,
            ApartmentDetail apartmentDetail,
            List<OwnerInput> owners,
            @NotEmpty @Size(max = MAX_BOUNDARY_MEASUREMENTS) @Valid List<BoundaryMeasurementInput> boundaryMeasurements,
            @Valid List<ChainOfTitleInput> chainOfTitle,
            List<SurveyRecordInput> surveyRecords) {
    }

    public record ApartmentDetail(Long parentLandPropertyId, String flatNo, String blockTower, String floor,
                                  BigDecimal builtupArea, String areaUnit, BigDecimal udsFraction,
                                  String parentSurveyNo, String parentSubdivisionNo) {
    }

    @Transactional
    public Map<String, Object> create(CreatePropertyRequest req) {
        CurrentUser user = CurrentUser.require();
        user.requirePermission("PROPERTY_CREATE");
        validateOwners(req.ownerTypeCode(), allowsMultipleOwners(user.stateCode(), req.ownerTypeCode()), req.owners());
        List<SurveyRecordInput> surveys = surveyRecords(req);
        validateSurveyRecords(surveys);
        requireUnusedUlpins(user.stateCode(), surveys);
        SurveyRecordInput primary = surveys.get(0);
        validateBoundaryMeasurements(req.boundaryMeasurements());
        validateChainOfTitle(req.chainOfTitle());
        requireActiveOption(user.stateCode(), "NATURE_OF_TITLE", "Nature of title", req.natureOfTitleCode());
        requireActiveOption(user.stateCode(), "LAND_TYPE", "Land type", req.landTypeCode());
        requireActiveOption(user.stateCode(), "CLASSIFICATION", "Classification", req.classificationCode());
        locations.requireValidPath(user.stateCode(), req.districtCode(), req.sroCode(),
                req.talukCode(), req.villageCode());
        String propertyRef = numbering.next(user.stateCode(), "PROPERTY_REF", req.districtCode());

        var params = new MapSqlParameterSource()
                .addValue("stateCode", user.stateCode())
                .addValue("propertyRef", propertyRef)
                .addValue("ulpin", blankToNull(primary.ulpin()))
                .addValue("propertyTypeCode", req.propertyTypeCode())
                .addValue("natureOfTitleCode", req.natureOfTitleCode())
                .addValue("landTypeCode", req.landTypeCode())
                .addValue("classificationCode", req.classificationCode())
                .addValue("ownerTypeCode", req.ownerTypeCode())
                .addValue("extentValue", primary.extentValue())
                .addValue("extentUnit", primary.extentUnit())
                .addValue("surveyNo", primary.surveyNo().trim())
                .addValue("subdivisionNo", blankToNull(primary.subdivisionNo()))
                .addValue("oldSurveyReference", req.oldSurveyReference())
                .addValue("fmbReferenceNo", req.fmbReferenceNo())
                .addValue("districtCode", req.districtCode())
                .addValue("talukCode", req.talukCode())
                .addValue("villageCode", req.villageCode())
                .addValue("sroCode", req.sroCode())
                .addValue("panchayat", req.panchayat())
                .addValue("wardNo", req.wardNo())
                .addValue("street", req.street())
                .addValue("doorNo", req.doorNo())
                .addValue("boundaryNorth", pii.protect(req.boundaryNorth()))
                .addValue("boundarySouth", pii.protect(req.boundarySouth()))
                .addValue("boundaryEast", pii.protect(req.boundaryEast()))
                .addValue("boundaryWest", pii.protect(req.boundaryWest()))
                .addValue("guidelineValue", req.guidelineValue())
                .addValue("guidelineValueReference", req.guidelineValueReference())
                .addValue("isApartmentUnit", Boolean.TRUE.equals(req.isApartmentUnit()))
                .addValue("createdBy", user.id());

        Long id = jdbc.queryForObject("""
                INSERT INTO core.property (state_code, property_ref, ulpin, property_type_code, nature_of_title_code,
                    land_type_code, classification_code, owner_type_code, extent_value, extent_unit, survey_no, subdivision_no,
                    old_survey_reference, fmb_reference_no, district_code, taluk_code, village_code, sro_code,
                    panchayat, ward_no, street, door_no, boundary_north, boundary_south, boundary_east, boundary_west,
                    guideline_value, guideline_value_reference, guideline_value_entry_date, is_apartment_unit, created_by)
                VALUES (:stateCode, :propertyRef, :ulpin, :propertyTypeCode, :natureOfTitleCode,
                    :landTypeCode, :classificationCode, :ownerTypeCode, :extentValue, :extentUnit, :surveyNo, :subdivisionNo,
                    :oldSurveyReference, :fmbReferenceNo, :districtCode, :talukCode, :villageCode, :sroCode,
                    :panchayat, :wardNo, :street, :doorNo, :boundaryNorth, :boundarySouth, :boundaryEast, :boundaryWest,
                    :guidelineValue, :guidelineValueReference,
                    CASE WHEN CAST(:guidelineValue AS NUMERIC) IS NULL THEN NULL ELSE current_date END,
                    :isApartmentUnit, :createdBy)
                RETURNING id
                """, params, Long.class);

        if (Boolean.TRUE.equals(req.isApartmentUnit()) && req.apartmentDetail() != null) {
            var d = req.apartmentDetail();
            jdbc.update("""
                    INSERT INTO core.property_apartment_detail (property_id, parent_land_property_id, flat_no,
                        block_tower, floor, builtup_area, area_unit, uds_fraction, parent_survey_no, parent_subdivision_no)
                    VALUES (:propertyId, :parent, :flatNo, :block, :floor, :area, :unit, :uds, :psn, :psdn)
                    """, new MapSqlParameterSource()
                    .addValue("propertyId", id)
                    .addValue("parent", d.parentLandPropertyId())
                    .addValue("flatNo", d.flatNo())
                    .addValue("block", d.blockTower())
                    .addValue("floor", d.floor())
                    .addValue("area", d.builtupArea())
                    .addValue("unit", d.areaUnit())
                    .addValue("uds", d.udsFraction())
                    .addValue("psn", d.parentSurveyNo())
                    .addValue("psdn", d.parentSubdivisionNo()));
        }

        for (int index = 0; index < surveys.size(); index++) {
            SurveyRecordInput survey = surveys.get(index);
            jdbc.update("""
                    INSERT INTO core.property_survey (property_id, seq, ulpin, survey_no, subdivision_no,
                        extent_value, extent_unit)
                    VALUES (:propertyId, :seq, :ulpin, :surveyNo, :subdivisionNo, :extentValue, :extentUnit)
                    """, new MapSqlParameterSource()
                    .addValue("propertyId", id)
                    .addValue("seq", index + 1)
                    .addValue("ulpin", blankToNull(survey.ulpin()))
                    .addValue("surveyNo", survey.surveyNo().trim())
                    .addValue("subdivisionNo", blankToNull(survey.subdivisionNo()))
                    .addValue("extentValue", survey.extentValue())
                    .addValue("extentUnit", survey.extentUnit()));
        }

        OwnerType.Form form = OwnerType.fromCode(req.ownerTypeCode()).orElseThrow().form();
        if (req.owners() != null) {
            for (OwnerInput o : req.owners()) {
                RepresentativeInput rep = form.representativeRole() == null ? null : o.representative();
                jdbc.update("""
                        INSERT INTO core.property_owner (property_id, owner_type_code, owner_name, aadhaar_number, pan,
                            mobile, address, registration_no, representative_role, representative_name,
                            representative_designation, representative_aadhaar, representative_pan,
                            representative_mobile, source, effective_from)
                        VALUES (:propertyId, :ownerType, :name, :aadhaarNumber, :pan,
                            :mobile, :address, :registrationNo, :repRole, :repName,
                            :repDesignation, :repAadhaar, :repPan,
                            :repMobile, 'PROPERTY_ENTRY', current_date)
                        """, new MapSqlParameterSource()
                        .addValue("propertyId", id)
                        .addValue("ownerType", req.ownerTypeCode())
                        .addValue("name", pii.protect(o.ownerName().trim()))
                        .addValue("aadhaarNumber", pii.protect(form.ownerAadhaar() ? o.aadhaarNumber() : null))
                        .addValue("pan", pii.protect(o.pan()))
                        .addValue("mobile", pii.protect(form.ownerMobile() ? o.mobile() : null))
                        .addValue("address", pii.protect(o.address().trim()))
                        .addValue("registrationNo", form.registrationNo() ? o.registrationNo().trim() : null)
                        .addValue("repRole", form.representativeRole())
                        .addValue("repName", rep == null ? null : rep.name().trim())
                        .addValue("repDesignation", rep == null || !form.representativeDesignation()
                                ? null : rep.designation().trim())
                        .addValue("repAadhaar", pii.protect(rep == null ? null : rep.aadhaarNumber()))
                        .addValue("repPan", pii.protect(rep == null ? null : rep.pan()))
                        .addValue("repMobile", pii.protect(rep == null || !form.representativeMobile() ? null : rep.mobile())));
            }
        }

        for (int index = 0; index < req.boundaryMeasurements().size(); index++) {
            BoundaryMeasurementInput measurement = req.boundaryMeasurements().get(index);
            jdbc.update("""
                INSERT INTO core.property_measurement (property_id, seq, from_point, to_point, value, unit)
                VALUES (:propertyId, :seq, :fromPoint, :toPoint, :value, :unit)
                """, new MapSqlParameterSource()
                .addValue("propertyId", id)
                .addValue("seq", index + 1)
                .addValue("fromPoint", measurement.fromPoint())
                .addValue("toPoint", measurement.toPoint())
                .addValue("value", measurement.value())
                .addValue("unit", measurement.unit()));
          }

          if (req.chainOfTitle() != null) {
            for (int historyIndex = 0; historyIndex < req.chainOfTitle().size(); historyIndex++) {
              ChainOfTitleInput history = req.chainOfTitle().get(historyIndex);
              jdbc.queryForObject("""
                  INSERT INTO core.chain_of_title (property_id, seq, executor_name, claimant_name,
                    transaction_date, nature_of_transaction, reference_no, survey_no)
                  VALUES (:propertyId, :seq, :executorName, :claimantName,
                    :transactionDate, :natureOfTransaction, :referenceNo, :surveyNo)
                  RETURNING id
                  """, new MapSqlParameterSource()
                  .addValue("propertyId", id)
                  .addValue("seq", historyIndex + 1)
                  .addValue("executorName", history.executorName().trim())
                  .addValue("claimantName", history.claimantName().trim())
                  .addValue("transactionDate", history.transactionDate())
                  .addValue("natureOfTransaction", history.natureOfTransaction())
                  .addValue("referenceNo", blankToNull(history.referenceNo()))
                  .addValue("surveyNo", history.surveyNo().trim()), Long.class);
            }
          }

        audit.record("PROPERTY_CREATED", "PROPERTY", String.valueOf(id), null, propertyRef,
                Map.of("propertyRef", propertyRef, "surveyNo", primary.surveyNo().trim()), null);
        return get(propertyRef);
    }

    /**
     * Owners shown for a property (alias {@code o}): the current owner set, or, for a property whose owners were
     * all closed (subdivided / superseded parent), the last owner set it had, kept for history.
     */
    public static final String DISPLAY_OWNERS_FILTER = """
            (o.effective_to IS NULL
             OR (NOT EXISTS (SELECT 1 FROM core.property_owner cur
                              WHERE cur.property_id = o.property_id AND cur.effective_to IS NULL)
                 AND EXISTS (SELECT 1 FROM (SELECT l.transaction_id, l.effective_from, l.effective_to
                                              FROM core.property_owner l WHERE l.property_id = o.property_id
                                             ORDER BY l.id DESC LIMIT 1) latest
                              WHERE latest.transaction_id IS NOT DISTINCT FROM o.transaction_id
                                AND latest.effective_from IS NOT DISTINCT FROM o.effective_from
                                AND latest.effective_to IS NOT DISTINCT FROM o.effective_to)))
            """;

    /** A property created from a parent (subdivision or partition) starts with the parent's boundary measurements. */
    public static void copyBoundaryMeasurements(NamedParameterJdbcTemplate jdbc, long parentId, long childId) {
        jdbc.update("""
                INSERT INTO core.property_measurement (property_id, seq, from_point, to_point, value, unit)
                SELECT :childId, seq, from_point, to_point, value, unit
                  FROM core.property_measurement WHERE property_id = :parentId
                 ORDER BY seq
                """, new MapSqlParameterSource().addValue("parentId", parentId).addValue("childId", childId));
    }

    public Map<String, Object> get(String propertyRef) {
        CurrentUser user = CurrentUser.require();
        var rows = jdbc.queryForList("""
                SELECT p.*, t.token_ref, t.state_version AS token_state_version, t.status AS token_status,
                       (SELECT pp.property_ref FROM core.property pp WHERE pp.id = p.parent_property_id)
                           AS parent_property_ref
                  FROM core.property p
                  LEFT JOIN chain.token t ON t.id = p.token_id
                 WHERE p.property_ref = :ref AND p.state_code = :stateCode
                """, new MapSqlParameterSource().addValue("ref", propertyRef).addValue("stateCode", user.stateCode()));
        if (rows.isEmpty()) {
            throw ApiException.notFound("Property " + propertyRef);
        }
        Map<String, Object> property = pii.revealRow(new LinkedHashMap<>(rows.get(0)));
        long id = ((Number) property.get("id")).longValue();
        var idParam = new MapSqlParameterSource("propertyId", id);
        property.put("registeredOwners", pii.revealRows(jdbc.queryForList("""
                SELECT o.id, o.owner_type_code, o.owner_name, o.aadhaar_number, o.pan, o.mobile, o.address,
                       o.registration_no, o.representative_role, o.representative_name,
                       o.representative_designation, o.representative_aadhaar, o.representative_pan,
                       o.representative_mobile, o.share_pct, o.share_note, o.source, o.effective_from,
                       o.effective_to
                  FROM core.property_owner o WHERE o.property_id = :propertyId AND """ + DISPLAY_OWNERS_FILTER + """
                 ORDER BY o.id
                """, idParam)));
        property.put("surveyRecords", jdbc.queryForList("""
                SELECT seq, ulpin, survey_no, subdivision_no, extent_value, extent_unit
                  FROM core.property_survey
                 WHERE property_id = :propertyId
                 ORDER BY seq
                """, idParam));
              property.put("boundaryMeasurements", jdbc.queryForList("""
                SELECT seq, from_point, to_point, value, unit
                  FROM core.property_measurement
                 WHERE property_id = :propertyId
                 ORDER BY seq
                """, idParam));
        property.put("revenueOwners", pii.revealRows(jdbc.queryForList("""
                SELECT revenue_record_ref, owners, extent_value, extent_unit, fetched_at
                  FROM revenue.current_state WHERE property_id = :propertyId
                 ORDER BY fetched_at DESC LIMIT 1
                """, idParam)));
        List<Map<String, Object>> chainRows = jdbc.queryForList("""
          SELECT id, seq, executor_name, claimant_name, transaction_date, nature_of_transaction,
                 reference_no, survey_no
            FROM core.chain_of_title WHERE property_id = :propertyId ORDER BY seq
          """, idParam);
        List<Map<String, Object>> chainOfTitle = new ArrayList<>();
        for (Map<String, Object> chainRow : chainRows) {
          chainOfTitle.add(new LinkedHashMap<>(chainRow));
        }
        property.put("chainOfTitle", chainOfTitle);
        property.put("transactions", transactionHistory(id));
        property.put("propertyRelations", propertyRelations(id));
        if (Boolean.TRUE.equals(property.get("is_apartment_unit"))) {
            property.put("apartmentDetail", jdbc.queryForList(
                    "SELECT * FROM core.property_apartment_detail WHERE property_id = :propertyId", idParam));
        }
        if (integrity != null) {
            property.put("integrity", integrity.verifyProperty(id));
        }
        return property;
    }

    /** Survey records from the request; older clients send a single top-level survey number and extent. */
    static List<SurveyRecordInput> surveyRecords(CreatePropertyRequest req) {
        if (req.surveyRecords() != null && !req.surveyRecords().isEmpty()) {
            return req.surveyRecords();
        }
        if (req.surveyNo() == null && req.extentValue() == null) {
            return List.of();
        }
        return List.of(new SurveyRecordInput(req.ulpin(), req.surveyNo(), req.subdivisionNo(), req.extentValue(),
                req.extentUnit()));
    }

    static void validateSurveyRecords(List<SurveyRecordInput> surveys) {
        if (surveys == null || surveys.isEmpty()) {
            throw ApiException.badRequest("At least one survey record is required");
        }
        Set<String> ulpins = new java.util.HashSet<>();
        for (int index = 0; index < surveys.size(); index++) {
            SurveyRecordInput survey = surveys.get(index);
            String prefix = "Survey record " + (index + 1) + ": ";
            if (survey == null) {
                throw ApiException.badRequest(prefix + "details are required");
            }
            requireText(survey.surveyNo(), prefix + "survey number is required");
            if (survey.extentValue() == null || survey.extentValue().signum() <= 0) {
                throw ApiException.badRequest(prefix + "extent must be greater than zero");
            }
            requireText(survey.extentUnit(), prefix + "extent unit is required");
            if (survey.ulpin() != null && !survey.ulpin().isBlank() && !ulpins.add(survey.ulpin().trim())) {
                throw ApiException.badRequest(prefix + "ULPIN " + survey.ulpin().trim() + " is repeated");
            }
        }
    }

    private void requireUnusedUlpins(String stateCode, List<SurveyRecordInput> surveys) {
        List<String> ulpins = surveys.stream().map(SurveyRecordInput::ulpin)
                .filter(ulpin -> ulpin != null && !ulpin.isBlank()).map(String::trim).toList();
        if (ulpins.isEmpty()) {
            return;
        }
        List<String> taken = jdbc.queryForList("""
                SELECT s.ulpin FROM core.property_survey s JOIN core.property p ON p.id = s.property_id
                 WHERE p.state_code = :stateCode AND s.ulpin IN (:ulpins)
                UNION
                SELECT ulpin FROM core.property WHERE state_code = :stateCode AND ulpin IN (:ulpins)
                """, new MapSqlParameterSource().addValue("stateCode", stateCode).addValue("ulpins", ulpins),
                String.class);
        if (!taken.isEmpty()) {
            throw ApiException.badRequest("ULPIN already recorded for another property: " + String.join(", ", taken));
        }
    }

    /** Active value codes of an option set for the state, in display order. */
    public List<String> activeOptionCodes(String stateCode, String optionSetCode) {
        return jdbc.queryForList("""
                SELECT value_code
                  FROM cfg.option_value
                 WHERE option_set_code = :set AND active AND state_code IN (:stateCode, '*')
                 ORDER BY sort_order, value_code
                """, new MapSqlParameterSource().addValue("set", optionSetCode).addValue("stateCode", stateCode),
                String.class);
    }

    private void requireActiveOption(String stateCode, String optionSetCode, String label, String code) {
        List<String> allowed = activeOptionCodes(stateCode, optionSetCode);
        if (code == null || code.isBlank()) {
            throw ApiException.badRequest(label + " is required");
        }
        if (!allowed.contains(code)) {
            throw ApiException.badRequest(label + " must be one of " + String.join(", ", allowed));
        }
    }

    /** Reads cfg.option_value.attributes.allowMultipleOwners for the owner type; null if not configured. */
    public Boolean allowsMultipleOwners(String stateCode, String ownerTypeCode) {
        if (ownerTypeCode == null) {
            return null;
        }
        List<Boolean> rows = jdbc.queryForList("""
                SELECT COALESCE((attributes ->> 'allowMultipleOwners')::boolean, FALSE)
                  FROM cfg.option_value
                 WHERE option_set_code = 'OWNER_TYPE' AND value_code = :code AND active
                   AND state_code IN (:stateCode, '*')
                 ORDER BY (state_code = '*')
                 LIMIT 1
                """, new MapSqlParameterSource().addValue("code", ownerTypeCode).addValue("stateCode", stateCode),
                Boolean.class);
        return rows.isEmpty() ? null : rows.get(0);
    }

    static void validateOwners(String ownerTypeCode, Boolean allowMultipleOwners, List<OwnerInput> owners) {
        OwnerType ownerType = OwnerType.fromCode(ownerTypeCode)
                .filter(type -> allowMultipleOwners != null)
                .orElseThrow(() -> ApiException.badRequest("A valid owner type is required"));
        OwnerType.Form form = ownerType.form();
        if (owners == null || owners.isEmpty()) {
            throw ApiException.badRequest("At least one property owner is required");
        }
        if (owners.size() > 1 && !allowMultipleOwners) {
            throw ApiException.badRequest("Only one owner can be recorded for owner type " + ownerType.name());
        }
        for (int index = 0; index < owners.size(); index++) {
            OwnerInput owner = owners.get(index);
            String prefix = "Owner " + (index + 1) + ": ";
            if (owner == null) {
                throw ApiException.badRequest(prefix + "details are required");
            }
            validateOwnerFields(form, prefix, owner);
        }
    }

    /** Field checks for one owner (or transaction party) of the given owner-type form. */
    public static void validateOwnerFields(OwnerType.Form form, String prefix, OwnerInput owner) {
        requireText(owner.ownerName(), prefix + "name is required");
        requirePattern(owner.pan(), PAN, prefix + "PAN must match AAAAA9999A");
        requireText(owner.address(), prefix + "address is required");
        if (form.ownerAadhaar()) {
            requirePattern(owner.aadhaarNumber(), AADHAAR, prefix + "Aadhaar must contain exactly 12 digits");
        }
        if (form.ownerMobile()) {
            requirePattern(owner.mobile(), MOBILE, prefix + "mobile must be a 10-digit Indian mobile number");
        }
        if (form == OwnerType.Form.COMPANY) {
            requirePattern(owner.registrationNo(), CIN, prefix + "CIN must be a valid 21-character CIN");
        } else if (form == OwnerType.Form.LLP) {
            requirePattern(owner.registrationNo(), LLPIN, prefix + "LLPIN must match AAA-9999");
        } else if (form.registrationNo()) {
            requireText(owner.registrationNo(), prefix + "registration number is required");
        }
        if (form.representativeRole() != null) {
            RepresentativeInput rep = owner.representative();
            String role = prefix + representativeLabel(form) + " ";
            if (rep == null) {
                throw ApiException.badRequest(role + "details are required");
            }
            requireText(rep.name(), role + "name is required");
            if (form.representativeDesignation()) {
                requireText(rep.designation(), role + "designation is required");
            }
            requirePattern(rep.aadhaarNumber(), AADHAAR, role + "Aadhaar must contain exactly 12 digits");
            requirePattern(rep.pan(), PAN, role + "PAN must match AAAAA9999A");
            if (form.representativeMobile()) {
                requirePattern(rep.mobile(), MOBILE, role + "mobile must be a 10-digit Indian mobile number");
            }
        }
    }

    private static String representativeLabel(OwnerType.Form form) {
        return switch (form) {
            case COMPANY -> "authorised signatory";
            case HUF -> "karta";
            case TRUST -> "trustee";
            default -> "authorised partner";
        };
    }

    private static void requireText(String value, String message) {
        if (value == null || value.isBlank()) {
            throw ApiException.badRequest(message);
        }
    }

    private static void requirePattern(String value, java.util.regex.Pattern pattern, String message) {
        if (value == null || !pattern.matcher(value).matches()) {
            throw ApiException.badRequest(message);
        }
    }

      private void validateBoundaryMeasurements(List<BoundaryMeasurementInput> measurements) {
        if (measurements == null || measurements.isEmpty()) {
          throw ApiException.badRequest("At least one boundary measurement is required");
        }
        if (measurements.size() > MAX_BOUNDARY_MEASUREMENTS) {
          throw ApiException.badRequest("No more than " + MAX_BOUNDARY_MEASUREMENTS
              + " boundary measurements may be provided");
        }
        for (BoundaryMeasurementInput measurement : measurements) {
          if (measurement == null || measurement.fromPoint() == null || measurement.toPoint() == null
              || measurement.value() == null || measurement.unit() == null || measurement.unit().isBlank()) {
            throw ApiException.badRequest("Boundary measurements require From, To, extent, and unit values");
          }
          if (!BOUNDARY_POINTS.contains(measurement.fromPoint()) || !BOUNDARY_POINTS.contains(measurement.toPoint())) {
            throw ApiException.badRequest("Boundary measurement points must be compass directions");
          }
          if (measurement.value().signum() <= 0) {
            throw ApiException.badRequest("Boundary measurement extent must be greater than zero");
          }
          if (measurement.fromPoint().equals(measurement.toPoint())) {
            throw ApiException.badRequest("Boundary measurement From and To points must differ");
          }
        }
      }

        private void validateChainOfTitle(List<ChainOfTitleInput> entries) {
          if (entries == null) {
            return;
          }
          for (ChainOfTitleInput entry : entries) {
            if (entry == null || entry.executorName() == null || entry.executorName().isBlank()
                || entry.claimantName() == null || entry.claimantName().isBlank()
                || entry.transactionDate() == null
                || entry.natureOfTransaction() == null || entry.natureOfTransaction().isBlank()
                || entry.surveyNo() == null || entry.surveyNo().isBlank()) {
              throw ApiException.badRequest("Each chain-of-title record must include executor, claimant, transaction date, nature of transaction, and survey number");
            }
          }
        }

    private List<Map<String, Object>> transactionHistory(long propertyId) {
        return jdbc.queryForList("""
                SELECT tx.id AS transaction_id, tx.txn_ref,
                       transaction_property.property_ref AS transaction_property_ref,
                       tx.deed_type_code, tx.subtype, tx.transfer_scope,
                       tx.status, tx.current_stage_code, tx.sro_code, tx.relationship_category,
                       tx.declared_consideration, tx.mode_of_consideration,
                       tx.extent_or_share_transferred, tx.extent_unit,
                       tx.guideline_value AS guideline_value_at_registration,
                       tx.guideline_value_reference, tx.basis_of_settlement, tx.share_being_released,
                       tx.resulting_subparcel_count, tx.initiated_at, tx.registered_at,
                       rr.registered_document_no, rr.registration_year, rr.registration_date,
                       rr.registering_sro, rr.registration_status, rr.registration_reference,
                       encode(rr.deed_sha256, 'hex') AS deed_sha256_hex,
                       fc.valuation_basis_used, fc.valuation_amount, fc.stamp_duty, fc.registration_fee,
                       fc.tds_amount, fc.other_charges, fc.total_payable, fc.calculated_at AS fee_calculated_at,
                       COALESCE((
                           SELECT sum(payment.amount) FILTER (WHERE payment.status = 'SUCCESS')
                             FROM core.payment payment WHERE payment.transaction_id = tx.id
                       ), 0) AS amount_paid,
                       COALESCE((
                           SELECT jsonb_agg(jsonb_build_object(
                                      'name', party.name,
                                      'role', party.role,
                                      'extentTransferred', party.extent_transferred
                                  ) ORDER BY party.seq)
                             FROM core.transaction_party party
                            WHERE party.transaction_id = tx.id AND party.side = 'SIDE_1'
                       ), '[]'::jsonb) AS old_owners,
                       (
                           SELECT string_agg(party.name, ', ' ORDER BY party.seq)
                             FROM core.transaction_party party
                            WHERE party.transaction_id = tx.id AND party.side = 'SIDE_1'
                       ) AS old_owner_names,
                       COALESCE(history.owner_set_json, (
                           SELECT jsonb_agg(jsonb_build_object(
                                      'name', party.name,
                                      'role', party.role,
                                      'extentTransferred', party.extent_transferred
                                  ) ORDER BY party.seq)
                             FROM core.transaction_party party
                            WHERE party.transaction_id = tx.id AND party.side = 'SIDE_2'
                       ), '[]'::jsonb) AS new_owners,
                       COALESCE((
                           SELECT string_agg(owner.value ->> 'name', ', ' ORDER BY owner.ordinality)
                             FROM jsonb_array_elements(history.owner_set_json)
                                  WITH ORDINALITY AS owner(value, ordinality)
                       ), (
                           SELECT string_agg(party.name, ', ' ORDER BY party.seq)
                             FROM core.transaction_party party
                            WHERE party.transaction_id = tx.id AND party.side = 'SIDE_2'
                       )) AS new_owner_names,
                       COALESCE((
                           SELECT jsonb_agg(jsonb_build_object(
                                      'mode', payment.mode,
                                      'referenceNo', payment.reference_no,
                                      'amount', payment.amount,
                                      'status', payment.status,
                                      'paidAt', payment.paid_at
                                  ) ORDER BY payment.paid_at)
                             FROM core.payment payment WHERE payment.transaction_id = tx.id
                       ), '[]'::jsonb) AS payments,
                       token.token_ref, history.state_version AS token_state_version,
                       history.operation AS token_operation,
                       encode(history.owner_set_hash, 'hex') AS owner_set_hash_hex,
                       encode(history.state_hash, 'hex') AS state_hash_hex,
                       encode(history.prev_state_hash, 'hex') AS previous_state_hash_hex,
                       encode(history.evidence_root, 'hex') AS evidence_root_hex,
                       COALESCE(history.onchain_tx_hash, anchor.tx_hash) AS onchain_tx_hash,
                       anchor.status AS blockchain_anchor_status, anchor.block_number,
                       anchor.error_message AS blockchain_anchor_error,
                       history.recorded_at AS chain_recorded_at,
                       COALESCE((
                           SELECT jsonb_agg(jsonb_build_object(
                                      'stateVersion', state.state_version,
                                      'operation', state.operation,
                                      'ownerSet', state.owner_set_json,
                                      'ownerSetHash', encode(state.owner_set_hash, 'hex'),
                                      'stateHash', encode(state.state_hash, 'hex'),
                                      'previousStateHash', encode(state.prev_state_hash, 'hex'),
                                      'evidenceRoot', encode(state.evidence_root, 'hex'),
                                      'onchainTxHash', COALESCE(state.onchain_tx_hash, state_anchor.tx_hash),
                                      'anchorStatus', state_anchor.status,
                                      'blockNumber', state_anchor.block_number,
                                      'anchorError', state_anchor.error_message,
                                      'recordedAt', state.recorded_at
                                  ) ORDER BY state.state_version)
                             FROM chain.token_state_history state
                             LEFT JOIN LATERAL (
                                 SELECT blockchain.status, blockchain.tx_hash, blockchain.block_number,
                                        blockchain.error_message
                                   FROM chain.blockchain_transaction blockchain
                                  WHERE blockchain.token_id = state.token_id
                                    AND blockchain.transaction_id = state.transaction_id
                                    AND blockchain.args_json ->> 'stateHash' =
                                        '0x' || encode(state.state_hash, 'hex')
                                  ORDER BY blockchain.id DESC
                                  LIMIT 1
                             ) state_anchor ON TRUE
                            WHERE state.token_id = token.id AND state.transaction_id = tx.id
                       ), '[]'::jsonb) AS blockchain_states,
                       CASE WHEN history.id IS NULL THEN 'OFF_CHAIN_TRANSACTION'
                            ELSE 'BLOCKCHAIN_LINKED_REGISTRATION' END AS history_source
                  FROM core.transaction tx
                  JOIN core.property transaction_property ON transaction_property.id = tx.property_id
                  LEFT JOIN core.registration_result rr ON rr.transaction_id = tx.id
                  LEFT JOIN LATERAL (
                      SELECT calculation.*
                        FROM core.fee_calculation calculation
                       WHERE calculation.transaction_id = tx.id
                       ORDER BY calculation.calculated_at DESC, calculation.id DESC
                       LIMIT 1
                  ) fc ON TRUE
                  LEFT JOIN chain.token token ON token.property_id = :propertyId
                  LEFT JOIN LATERAL (
                      SELECT state.*
                        FROM chain.token_state_history state
                       WHERE state.token_id = token.id AND state.transaction_id = tx.id
                       ORDER BY CASE WHEN state.operation IN ('MINT', 'UPDATE', 'SPLIT') THEN 0 ELSE 1 END,
                                state.state_version
                       LIMIT 1
                  ) history ON TRUE
                  LEFT JOIN LATERAL (
                      SELECT blockchain.status, blockchain.tx_hash, blockchain.block_number,
                             blockchain.error_message
                        FROM chain.blockchain_transaction blockchain
                       WHERE blockchain.token_id = token.id AND blockchain.transaction_id = tx.id
                         AND blockchain.args_json ->> 'stateHash' =
                             '0x' || encode(history.state_hash, 'hex')
                       ORDER BY blockchain.id DESC
                       LIMIT 1
                  ) anchor ON TRUE
                 WHERE tx.property_id = :propertyId
                    OR EXISTS (
                        SELECT 1
                          FROM chain.token_state_history related_history
                         WHERE related_history.token_id = token.id
                           AND related_history.transaction_id = tx.id
                    )
                 ORDER BY COALESCE(rr.registration_date, tx.registered_at::date, tx.initiated_at::date) DESC,
                          tx.initiated_at DESC
                """, new MapSqlParameterSource("propertyId", propertyId));
    }

    private List<Map<String, Object>> propertyRelations(long propertyId) {
        return jdbc.queryForList("""
                SELECT relation_type, property_ref, property_status, survey_no, subdivision_no,
                       extent_value, extent_unit, token_ref, token_status, token_approval_status,
                       token_state_version,
                       parent_token_ref, token_lineage_status, lineage_transaction_ref, parcel_sequence,
                       official_subdivision_no
                  FROM (
                        SELECT 'PARENT' AS relation_type, parent.property_ref,
                               parent.status AS property_status, parent.survey_no, parent.subdivision_no,
                               parent.extent_value, parent.extent_unit, parent_token.token_ref,
                               parent_token.status AS token_status,
                               parent_token.approval_status AS token_approval_status,
                               parent_token.state_version AS token_state_version,
                               parent_token.token_ref AS parent_token_ref,
                               CASE WHEN property_token.parent_token_id = parent_token.id
                                    THEN 'TOKEN_LINKED' ELSE 'PROPERTY_LINK_ONLY'
                               END AS token_lineage_status,
                               lineage_tx.txn_ref AS lineage_transaction_ref,
                               parcel.seq AS parcel_sequence,
                               parcel.official_subdivision_no
                          FROM core.property property
                          JOIN core.property parent ON parent.id = property.parent_property_id
                          LEFT JOIN chain.token parent_token ON parent_token.id = parent.token_id
                          LEFT JOIN chain.token property_token ON property_token.id = property.token_id
                          LEFT JOIN core.transaction lineage_tx
                            ON lineage_tx.id = property_token.minted_txn_id
                          LEFT JOIN survey.resulting_parcel parcel
                            ON parcel.child_property_id = property.id
                         WHERE property.id = :propertyId
                        UNION ALL
                        SELECT 'CHILD' AS relation_type, child.property_ref,
                               child.status AS property_status, child.survey_no, child.subdivision_no,
                               child.extent_value, child.extent_unit, child_token.token_ref,
                               child_token.status AS token_status,
                               child_token.approval_status AS token_approval_status,
                               child_token.state_version AS token_state_version,
                               COALESCE(linked_parent_token.token_ref,
                                        property_parent_token.token_ref) AS parent_token_ref,
                               CASE WHEN linked_parent_token.id IS NOT NULL
                                    THEN 'TOKEN_LINKED' ELSE 'PROPERTY_LINK_ONLY'
                               END AS token_lineage_status,
                               lineage_tx.txn_ref AS lineage_transaction_ref,
                               parcel.seq AS parcel_sequence,
                               parcel.official_subdivision_no
                          FROM core.property child
                          JOIN core.property property ON property.id = :propertyId
                          LEFT JOIN chain.token child_token ON child_token.id = child.token_id
                          LEFT JOIN chain.token linked_parent_token
                            ON linked_parent_token.id = child_token.parent_token_id
                          LEFT JOIN chain.token property_parent_token
                            ON property_parent_token.id = property.token_id
                          LEFT JOIN core.transaction lineage_tx
                            ON lineage_tx.id = child_token.minted_txn_id
                          LEFT JOIN survey.resulting_parcel parcel
                            ON parcel.child_property_id = child.id
                         WHERE child.parent_property_id = property.id
                  ) relation
                 ORDER BY CASE relation_type WHEN 'PARENT' THEN 0 ELSE 1 END, parcel_sequence, property_ref
                """, new MapSqlParameterSource("propertyId", propertyId));
    }

    public List<Map<String, Object>> search(String query, String villageCode, String surveyNo, int limit) {
        CurrentUser user = CurrentUser.require();
        return jdbc.queryForList("""
                SELECT p.id, p.property_ref, p.ulpin, p.property_type_code, p.survey_no, p.subdivision_no,
                       p.extent_value, p.extent_unit, p.village_code, p.district_code, p.sro_code, p.status,
                       t.token_ref, latest_registration.registered_at AS latest_registered_at
                  FROM core.property p
                  LEFT JOIN chain.token t ON t.id = p.token_id
                  LEFT JOIN LATERAL (
                      SELECT COALESCE(rr.registration_date::timestamp, tx.registered_at) AS registered_at
                        FROM core.transaction tx
                        LEFT JOIN core.registration_result rr ON rr.transaction_id = tx.id
                       WHERE tx.property_id = p.id
                         AND (rr.registration_date IS NOT NULL OR tx.registered_at IS NOT NULL)
                       ORDER BY COALESCE(rr.registration_date::timestamp, tx.registered_at) DESC,
                                tx.id DESC
                       LIMIT 1
                  ) latest_registration ON TRUE
                 WHERE p.state_code = :stateCode
                   AND (CAST(:query AS text) IS NULL OR p.property_ref ILIKE '%'||:query||'%'
                        OR coalesce(p.ulpin,'') ILIKE '%'||:query||'%'
                        OR p.survey_no ILIKE '%'||:query||'%'
                        OR coalesce(p.door_no,'') ILIKE '%'||:query||'%')
                   AND (CAST(:villageCode AS text) IS NULL OR p.village_code = :villageCode)
                   AND (CAST(:surveyNo AS text) IS NULL OR p.survey_no = :surveyNo)
                 ORDER BY GREATEST(p.created_at, latest_registration.registered_at) DESC, p.id DESC
                 LIMIT :limit
                """, new MapSqlParameterSource()
                .addValue("stateCode", user.stateCode())
                .addValue("query", blankToNull(query))
                .addValue("villageCode", blankToNull(villageCode))
                .addValue("surveyNo", blankToNull(surveyNo))
                .addValue("limit", limit));
    }

    private String blankToNull(String s) {
        return (s == null || s.isBlank()) ? null : s;
    }
}
