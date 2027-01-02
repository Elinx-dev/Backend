package in.gov.slate.chain;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import in.gov.slate.chain.FabricLedger.Org;
import in.gov.slate.common.ApiException;
import in.gov.slate.common.CurrentUser;
import in.gov.slate.common.Hashes;
import in.gov.slate.common.PiiCrypto;

/**
 * Live field-level integrity verification comparing PostgreSQL property/owner/token rows
 * against Hyperledger Fabric (ReadParcel / HasState) and the last anchored snapshot.
 */
@Service
public class PropertyIntegrityService {

    private static final Map<String, String> GEO_FIELD_LABELS = new LinkedHashMap<>();
    static {
        GEO_FIELD_LABELS.put("survey_no", "Survey No");
        GEO_FIELD_LABELS.put("subdivision_no", "Subdivision No");
        GEO_FIELD_LABELS.put("extent_value", "Extent Value");
        GEO_FIELD_LABELS.put("extent_unit", "Extent Unit");
        GEO_FIELD_LABELS.put("boundary_north", "Boundary (North)");
        GEO_FIELD_LABELS.put("boundary_south", "Boundary (South)");
        GEO_FIELD_LABELS.put("boundary_east", "Boundary (East)");
        GEO_FIELD_LABELS.put("boundary_west", "Boundary (West)");
        GEO_FIELD_LABELS.put("geometry", "Parcel Geometry");
    }

    private final NamedParameterJdbcTemplate jdbc;
    private final ChainService chain;
    private final ObjectMapper mapper;
    private PiiCrypto pii = new PiiCrypto("", "v1", "");

    public PropertyIntegrityService(NamedParameterJdbcTemplate jdbc, ChainService chain, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.chain = chain;
        this.mapper = mapper;
    }

    @Autowired
    void setPiiCrypto(PiiCrypto pii) {
        this.pii = pii;
    }

    public Map<String, Object> verifyPropertyByRef(String propertyRef) {
        CurrentUser user = CurrentUser.require();
        var rows = jdbc.queryForList(
                "SELECT id FROM core.property WHERE property_ref = :ref AND state_code = :stateCode",
                new MapSqlParameterSource().addValue("ref", propertyRef).addValue("stateCode", user.stateCode()));
        if (rows.isEmpty()) {
            throw ApiException.notFound("Property " + propertyRef);
        }
        return verifyProperty(((Number) rows.get(0).get("id")).longValue());
    }

    /** Throws 409 Conflict if the property's DB values do not match Hyperledger Fabric. */
    public void requireVerifiedForTransfer(long propertyId) {
        Map<String, Object> result = verifyProperty(propertyId);
        if (Boolean.TRUE.equals(result.get("mismatch"))) {
            throw ApiException.conflict(String.valueOf(result.get("message")));
        }
    }

    public Map<String, Object> verifyProperty(long propertyId) {
        var propRows = jdbc.queryForList("""
                SELECT id, state_code, property_ref, ulpin, survey_no, subdivision_no,
                       extent_value, extent_unit, boundary_north, boundary_south,
                       boundary_east, boundary_west, status, token_id
                  FROM core.property WHERE id = :id
                """, new MapSqlParameterSource("id", propertyId));
        if (propRows.isEmpty()) {
            throw ApiException.notFound("Property " + propertyId);
        }
        Map<String, Object> prop = propRows.get(0);
        String stateCode = String.valueOf(prop.get("state_code")).trim();
        String propertyRef = String.valueOf(prop.get("property_ref"));

        var tokenRows = jdbc.queryForList("""
                SELECT id, token_ref, state_version, status,
                       '0x' || encode(property_ref_hash, 'hex') AS property_ref_hash,
                       '0x' || encode(owner_set_hash, 'hex') AS owner_set_hash
                  FROM chain.token
                 WHERE property_id = :id
                 ORDER BY (status = 'ACTIVE') DESC, id DESC
                 LIMIT 1
                """, new MapSqlParameterSource("id", propertyId));
        if (tokenRows.isEmpty()) {
            return baseResult(stateCode, propertyRef, prop.get("ulpin"), null, "NOT_TOKENIZED", false, List.of(), null);
        }

        Map<String, Object> token = tokenRows.get(0);
        long tokenId = ((Number) token.get("id")).longValue();
        String tokenRef = String.valueOf(token.get("token_ref"));
        int dbVersion = ((Number) token.get("state_version")).intValue();
        String dbTokenStatus = String.valueOf(token.get("status"));

        if (!chain.connected(stateCode)) {
            return baseResult(stateCode, propertyRef, prop.get("ulpin"), tokenRef, "LEDGER_UNAVAILABLE", false,
                    List.of(), "Hyperledger Fabric ledger is currently unreachable");
        }

        String parcelJson = chain.read(Org.REGISTRATION, "ReadParcel", tokenRef);
        Map<String, Object> ledger = parcelJson == null ? null : parseMap(parcelJson);
        if (ledger == null) {
            return baseResult(stateCode, propertyRef, prop.get("ulpin"), tokenRef, "LEDGER_UNAVAILABLE", false,
                    List.of(), "Unable to read parcel state from Hyperledger Fabric");
        }

        Set<String> changedFields = new LinkedHashSet<>();

        // 1. Property reference hash vs Hyperledger Fabric
        String livePropRefHash = Hashes.hex(Hashes.sha256(propertyRef));
        String ledgerPropRefHash = str(ledger.get("propertyRefHash"));
        if (ledgerPropRefHash != null && !ledgerPropRefHash.isBlank()
                && !livePropRefHash.equalsIgnoreCase(ledgerPropRefHash)) {
            changedFields.add("Property Reference");
        }

        // 2. Live owners vs Hyperledger Fabric holders & last anchored owner set (active tokens only;
        // retired/superseded parent tokens close core.property_owner while Fabric retains former holders)
        var histRows = jdbc.queryForList("""
                SELECT state_version, owner_set_json::text AS owner_set_json,
                       '0x' || encode(owner_set_hash, 'hex') AS owner_set_hash,
                       '0x' || encode(state_hash, 'hex') AS state_hash
                  FROM chain.token_state_history
                 WHERE token_id = :id
                 ORDER BY state_version DESC
                 LIMIT 1
                """, new MapSqlParameterSource("id", tokenId));
        Map<String, Object> latestHist = histRows.isEmpty() ? null : histRows.get(0);

        if ("ACTIVE".equalsIgnoreCase(dbTokenStatus)) {
            List<TokenService.Owner> liveOwners = liveOwners(propertyId);
            String liveOwnerSetHash = Hashes.hex(TokenService.ownerSetHash(liveOwners));
            List<String> liveHolders = TokenService.holders(tokenRef, liveOwners);
            List<String> ledgerHolders = stringList(ledger.get("holders"));

            boolean holdersDiffer = !ledgerHolders.isEmpty() && !Set.copyOf(liveHolders).equals(Set.copyOf(ledgerHolders));
            boolean ownerHashDiffers = latestHist != null
                    && !liveOwnerSetHash.equalsIgnoreCase(str(latestHist.get("owner_set_hash")));
            if (holdersDiffer || ownerHashDiffers) {
                changedFields.add("Owner Name / Ownership Share");
            }
        }

        // 3. Live geo/survey/extent/boundaries vs Hyperledger Fabric geoHash & anchored metadata snapshot
        Map<String, Object> liveGeo = liveGeo(propertyId, prop);
        String liveGeoHash = Hashes.hex(Hashes.sha256(json(liveGeo)));
        String ledgerGeoHash = str(ledger.get("geoHash"));

        var metaRows = jdbc.queryForList("""
                SELECT metadata_json::text AS metadata_json,
                       '0x' || encode(metadata_hash, 'hex') AS metadata_hash,
                       '0x' || encode(geo_hash, 'hex') AS geo_hash
                  FROM chain.token_metadata
                 WHERE token_id = :id
                 ORDER BY state_version DESC
                 LIMIT 1
                """, new MapSqlParameterSource("id", tokenId));
        Map<String, Object> anchoredGeo = null;
        if (!metaRows.isEmpty()) {
            Map<String, Object> metaDoc = parseMap(str(metaRows.get(0).get("metadata_json")));
            Object geoObj = metaDoc == null ? null : metaDoc.get("geo");
            if (geoObj instanceof Map<?, ?> m) {
                anchoredGeo = new LinkedHashMap<>();
                for (var e : m.entrySet()) {
                    anchoredGeo.put(String.valueOf(e.getKey()), e.getValue() == null ? null : String.valueOf(e.getValue()));
                }
            }
        }

        boolean geoHashMismatch = ledgerGeoHash != null && !ledgerGeoHash.isBlank()
                && !liveGeoHash.equalsIgnoreCase(ledgerGeoHash);
        Map<String, Object> latestSurveyGeo = geoHashMismatch ? latestRecordedSurveyGeo(propertyId) : null;
        boolean anySpecificGeoField = false;
        if (anchoredGeo != null) {
            for (var entry : GEO_FIELD_LABELS.entrySet()) {
                String key = entry.getKey();
                if (!normalizedEquals(liveGeo.get(key), anchoredGeo.get(key))) {
                    // Approved survey submissions update core.property without re-minting Fabric geoHash
                    if (latestSurveyGeo != null && latestSurveyGeo.containsKey(key)
                            && normalizedEquals(liveGeo.get(key), latestSurveyGeo.get(key))) {
                        continue;
                    }
                    changedFields.add(entry.getValue());
                    anySpecificGeoField = true;
                }
            }
        }
        if (geoHashMismatch && !anySpecificGeoField && latestSurveyGeo == null) {
            changedFields.add("Property Survey / Extent / Boundaries");
        }

        // 4. Token status, version, and state hash vs Hyperledger Fabric
        String ledgerStatus = str(ledger.get("status"));
        if (ledgerStatus != null && !ledgerStatus.isBlank() && !ledgerStatus.equalsIgnoreCase(dbTokenStatus)) {
            changedFields.add("Token Status");
        }
        Object ledgerVerObj = ledger.get("version");
        if (ledgerVerObj instanceof Number n && n.intValue() != dbVersion) {
            changedFields.add("Token Version");
        }
        String ledgerStateHash = str(ledger.get("stateHash"));
        String dbStateHash = latestHist == null ? null : str(latestHist.get("state_hash"));
        if (ledgerStateHash != null && !ledgerStateHash.isBlank()
                && dbStateHash != null && !ledgerStateHash.equalsIgnoreCase(dbStateHash)) {
            Boolean known = chain.hasState(stateCode, tokenRef, dbStateHash);
            if (!Boolean.TRUE.equals(known)) {
                changedFields.add("Token State Hash");
            }
        }

        List<String> fields = new ArrayList<>(changedFields);
        boolean mismatch = !fields.isEmpty();
        Map<String, Object> out = baseResult(stateCode, propertyRef, prop.get("ulpin"), tokenRef,
                mismatch ? "MISMATCH" : "VERIFIED", mismatch, fields, mismatch ? mismatchMessage(fields) : null);
        out.put("dbVersion", dbVersion);
        out.put("ledgerVersion", ledgerVerObj);
        return out;
    }

    private List<TokenService.Owner> liveOwners(long propertyId) {
        var rows = jdbc.queryForList("""
                SELECT owner_name, share_pct FROM core.property_owner
                 WHERE property_id = :id AND effective_to IS NULL
                 ORDER BY id
                """, new MapSqlParameterSource("id", propertyId));
        List<TokenService.Owner> out = new ArrayList<>(rows.size());
        for (Map<String, Object> r : rows) {
            String name = pii.reveal(str(r.get("owner_name")));
            BigDecimal share = r.get("share_pct") == null ? null
                    : new BigDecimal(r.get("share_pct").toString());
            out.add(new TokenService.Owner(name, share));
        }
        return out;
    }

    private Map<String, Object> latestRecordedSurveyGeo(long propertyId) {
        var parcelRows = jdbc.queryForList("""
                SELECT rp.survey_no, rp.official_subdivision_no AS subdivision_no,
                       rp.extent_value, rp.extent_unit,
                       rp.boundary_north, rp.boundary_south, rp.boundary_east, rp.boundary_west,
                       rp.geometry_geojson::text AS geometry
                  FROM survey.resulting_parcel rp
                 WHERE rp.child_property_id = :id
                 ORDER BY rp.id DESC LIMIT 1
                """, new MapSqlParameterSource("id", propertyId));
        if (!parcelRows.isEmpty()) {
            Map<String, Object> r = parcelRows.get(0);
            Map<String, Object> out = new LinkedHashMap<>();
            r.forEach((k, v) -> out.put(k, v == null ? null : pii.reveal(v.toString())));
            return out;
        }
        var subRows = jdbc.queryForList("""
                SELECT s.survey_no, s.subdivision_no, s.measured_extent AS extent_value, s.extent_unit,
                       s.boundary_north, s.boundary_south, s.boundary_east, s.boundary_west
                  FROM survey.submission s
                  JOIN core.transaction tx ON tx.id = s.transaction_id
                 WHERE tx.property_id = :id AND s.within_tolerance = TRUE
                 ORDER BY s.id DESC LIMIT 1
                """, new MapSqlParameterSource("id", propertyId));
        if (!subRows.isEmpty()) {
            Map<String, Object> r = subRows.get(0);
            Map<String, Object> out = new LinkedHashMap<>();
            r.forEach((k, v) -> out.put(k, v == null ? null : pii.reveal(v.toString())));
            return out;
        }
        return null;
    }

    private Map<String, Object> liveGeo(long propertyId, Map<String, Object> prop) {
        String geometry = jdbc.query("""
                SELECT rp.geometry_geojson::text FROM survey.resulting_parcel rp
                 WHERE rp.child_property_id = :id ORDER BY rp.id DESC LIMIT 1
                """, new MapSqlParameterSource("id", propertyId), rs -> rs.next() ? rs.getString(1) : null);
        Map<String, Object> geo = new LinkedHashMap<>();
        geo.put("survey_no", str(prop.get("survey_no")));
        geo.put("subdivision_no", str(prop.get("subdivision_no")));
        geo.put("extent_value", prop.get("extent_value") == null ? null : prop.get("extent_value").toString());
        geo.put("extent_unit", str(prop.get("extent_unit")));
        geo.put("boundary_north", pii.reveal(str(prop.get("boundary_north"))));
        geo.put("boundary_south", pii.reveal(str(prop.get("boundary_south"))));
        geo.put("boundary_east", pii.reveal(str(prop.get("boundary_east"))));
        geo.put("boundary_west", pii.reveal(str(prop.get("boundary_west"))));
        geo.put("geometry", geometry);
        return geo;
    }

    private static Map<String, Object> baseResult(String stateCode, String propertyRef, Object ulpin,
                                                  String tokenRef, String status, boolean mismatch,
                                                  List<String> changedFields, String message) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("stateCode", stateCode);
        out.put("propertyRef", propertyRef);
        out.put("ulpin", ulpin);
        out.put("tokenRef", tokenRef);
        out.put("status", status);
        out.put("mismatch", mismatch);
        out.put("changedFields", changedFields);
        out.put("message", message);
        return out;
    }

    private static String mismatchMessage(List<String> changedFields) {
        return "Data mismatch detected between Hyperledger Fabric and PostgreSQL DB in: "
                + String.join(", ", changedFields)
                + ". Please check with Admin to resolve the issue and continue the transaction.";
    }

    private static boolean normalizedEquals(Object a, Object b) {
        String sa = a == null ? "" : a.toString().trim();
        String sb = b == null ? "" : b.toString().trim();
        if (Objects.equals(sa, sb)) {
            return true;
        }
        try {
            if (!sa.isEmpty() && !sb.isEmpty()) {
                return new BigDecimal(sa).compareTo(new BigDecimal(sb)) == 0;
            }
        } catch (NumberFormatException ignored) {
            // Not numeric; fall through to string inequality.
        }
        return false;
    }

    private static String str(Object value) {
        return value == null ? null : value.toString();
    }

    private List<String> stringList(Object raw) {
        if (!(raw instanceof List<?> list)) {
            return List.of();
        }
        List<String> out = new ArrayList<>(list.size());
        for (Object o : list) {
            if (o != null) {
                out.add(o.toString());
            }
        }
        return out;
    }

    private Map<String, Object> parseMap(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return mapper.readValue(raw, new TypeReference<>() {
            });
        } catch (Exception e) {
            return null;
        }
    }

    private String json(Object value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (Exception e) {
            throw new IllegalStateException("Cannot serialise property geo payload", e);
        }
    }
}
