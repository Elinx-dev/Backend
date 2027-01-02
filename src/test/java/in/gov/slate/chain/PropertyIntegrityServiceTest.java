package in.gov.slate.chain;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.ResultSetExtractor;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.core.namedparam.SqlParameterSource;

import com.fasterxml.jackson.databind.ObjectMapper;

import in.gov.slate.chain.FabricLedger.Org;
import in.gov.slate.common.ApiException;
import in.gov.slate.common.Hashes;
import in.gov.slate.common.PiiCrypto;

class PropertyIntegrityServiceTest {

    private final ObjectMapper mapper = new ObjectMapper();
    private final PiiCrypto pii = new PiiCrypto("", "v1", "");

    @Test
    void verifiedWhenEncryptedDbValuesMatchHyperledgerFabric() throws Exception {
        NamedParameterJdbcTemplate jdbc = mock(NamedParameterJdbcTemplate.class);
        ChainService chain = mock(ChainService.class);
        PropertyIntegrityService svc = new PropertyIntegrityService(jdbc, chain, mapper);
        svc.setPiiCrypto(pii);

        String propRef = "PROP-TN-0001";
        String tokenRef = "SLATE-TN-00000001";
        List<TokenService.Owner> owners = List.of(new TokenService.Owner("Ramesh Kumar", new BigDecimal("100")));
        String ownerSetHash = Hashes.hex(TokenService.ownerSetHash(owners));
        List<String> holders = TokenService.holders(tokenRef, owners);
        String propRefHash = Hashes.hex(Hashes.sha256(propRef));

        Map<String, Object> geo = new LinkedHashMap<>();
        geo.put("survey_no", "901");
        geo.put("subdivision_no", "1");
        geo.put("extent_value", "2400");
        geo.put("extent_unit", "SQ_FT");
        geo.put("boundary_north", "Main Road");
        geo.put("boundary_south", "Plot 2");
        geo.put("boundary_east", "Park");
        geo.put("boundary_west", "Canal");
        geo.put("geometry", null);
        String geoHash = Hashes.hex(Hashes.sha256(mapper.writeValueAsString(geo)));
        String stateHash = "0x" + "aa".repeat(32);

        Map<String, Object> propRow = new LinkedHashMap<>();
        propRow.put("id", 10L);
        propRow.put("state_code", "TN");
        propRow.put("property_ref", propRef);
        propRow.put("ulpin", "ULPIN-1");
        propRow.put("survey_no", "901");
        propRow.put("subdivision_no", "1");
        propRow.put("extent_value", new BigDecimal("2400"));
        propRow.put("extent_unit", "SQ_FT");
        // Stored encrypted at rest in PostgreSQL
        propRow.put("boundary_north", pii.protect("Main Road"));
        propRow.put("boundary_south", pii.protect("Plot 2"));
        propRow.put("boundary_east", pii.protect("Park"));
        propRow.put("boundary_west", pii.protect("Canal"));
        propRow.put("status", "ACTIVE");
        propRow.put("token_id", 100L);

        Map<String, Object> tokenRow = Map.of(
                "id", 100L, "token_ref", tokenRef, "state_version", 1, "status", "ACTIVE",
                "property_ref_hash", propRefHash, "owner_set_hash", ownerSetHash);
        Map<String, Object> ownerRow = Map.of(
                "owner_name", pii.protect("Ramesh Kumar"), "share_pct", new BigDecimal("100"));
        Map<String, Object> histRow = Map.of(
                "state_version", 1, "owner_set_json", "[]", "owner_set_hash", ownerSetHash, "state_hash", stateHash);
        Map<String, Object> metaRow = Map.of(
                "metadata_json", mapper.writeValueAsString(Map.of("geo", geo)),
                "metadata_hash", "0x11", "geo_hash", geoHash);

        when(jdbc.queryForList(anyString(), any(SqlParameterSource.class)))
                .thenReturn(List.of(propRow), List.of(tokenRow), List.of(histRow), List.of(ownerRow), List.of(metaRow));
        when(jdbc.query(anyString(), any(SqlParameterSource.class), any(ResultSetExtractor.class))).thenReturn(null);
        when(chain.connected("TN")).thenReturn(true);
        when(chain.read(eq(Org.REGISTRATION), eq("ReadParcel"), eq(tokenRef))).thenReturn(mapper.writeValueAsString(Map.of(
                "propertyRefHash", propRefHash,
                "holders", holders,
                "geoHash", geoHash,
                "status", "ACTIVE",
                "version", 1,
                "stateHash", stateHash)));

        Map<String, Object> res = svc.verifyProperty(10L);
        assertEquals("VERIFIED", res.get("status"));
        assertFalse((Boolean) res.get("mismatch"));
        assertTrue(((List<?>) res.get("changedFields")).isEmpty());
    }

    @Test
    void detectsExactTamperedFieldsAndBlocksNewTransfer() throws Exception {
        NamedParameterJdbcTemplate jdbc = mock(NamedParameterJdbcTemplate.class);
        ChainService chain = mock(ChainService.class);
        PropertyIntegrityService svc = new PropertyIntegrityService(jdbc, chain, mapper);
        svc.setPiiCrypto(pii);

        String propRef = "PROP-TN-0002";
        String tokenRef = "SLATE-TN-00000002";
        List<TokenService.Owner> origOwners = List.of(new TokenService.Owner("Siva", new BigDecimal("100")));
        String origOwnerHash = Hashes.hex(TokenService.ownerSetHash(origOwners));
        List<String> origHolders = TokenService.holders(tokenRef, origOwners);
        String propRefHash = Hashes.hex(Hashes.sha256(propRef));

        Map<String, Object> anchoredGeo = new LinkedHashMap<>();
        anchoredGeo.put("survey_no", "902");
        anchoredGeo.put("subdivision_no", "1");
        anchoredGeo.put("extent_value", "1200");
        anchoredGeo.put("extent_unit", "SQ_FT");
        anchoredGeo.put("boundary_north", "North St");
        anchoredGeo.put("boundary_south", "South St");
        anchoredGeo.put("boundary_east", "East St");
        anchoredGeo.put("boundary_west", "West St");
        anchoredGeo.put("geometry", null);
        String anchoredGeoHash = Hashes.hex(Hashes.sha256(mapper.writeValueAsString(anchoredGeo)));
        String stateHash = "0x" + "bb".repeat(32);

        // Tampered DB values: extent_value 1200 -> 9999, boundary_north -> "Tampered Road", owner -> "Fake Owner"
        Map<String, Object> propRow = new LinkedHashMap<>();
        propRow.put("id", 20L);
        propRow.put("state_code", "TN");
        propRow.put("property_ref", propRef);
        propRow.put("ulpin", "ULPIN-2");
        propRow.put("survey_no", "902");
        propRow.put("subdivision_no", "1");
        propRow.put("extent_value", new BigDecimal("9999"));
        propRow.put("extent_unit", "SQ_FT");
        propRow.put("boundary_north", "Tampered Road");
        propRow.put("boundary_south", "South St");
        propRow.put("boundary_east", "East St");
        propRow.put("boundary_west", "West St");
        propRow.put("status", "ACTIVE");
        propRow.put("token_id", 200L);

        Map<String, Object> tokenRow = Map.of(
                "id", 200L, "token_ref", tokenRef, "state_version", 1, "status", "ACTIVE",
                "property_ref_hash", propRefHash, "owner_set_hash", origOwnerHash);
        Map<String, Object> tamperedOwnerRow = Map.of(
                "owner_name", "Fake Owner", "share_pct", new BigDecimal("100"));
        Map<String, Object> histRow = Map.of(
                "state_version", 1, "owner_set_json", "[]", "owner_set_hash", origOwnerHash, "state_hash", stateHash);
        Map<String, Object> metaRow = Map.of(
                "metadata_json", mapper.writeValueAsString(Map.of("geo", anchoredGeo)),
                "metadata_hash", "0x22", "geo_hash", anchoredGeoHash);

        when(jdbc.queryForList(anyString(), any(SqlParameterSource.class)))
                .thenReturn(List.of(propRow), List.of(tokenRow), List.of(histRow), List.of(tamperedOwnerRow), List.of(metaRow), List.of(), List.of());
        when(jdbc.query(anyString(), any(SqlParameterSource.class), any(ResultSetExtractor.class))).thenReturn(null);
        when(chain.connected("TN")).thenReturn(true);
        when(chain.read(eq(Org.REGISTRATION), eq("ReadParcel"), eq(tokenRef))).thenReturn(mapper.writeValueAsString(Map.of(
                "propertyRefHash", propRefHash,
                "holders", origHolders,
                "geoHash", anchoredGeoHash,
                "status", "ACTIVE",
                "version", 1,
                "stateHash", stateHash)));

        ApiException ex = assertThrows(ApiException.class, () -> svc.requireVerifiedForTransfer(20L));
        assertTrue(ex.getMessage().contains("Owner Name / Ownership Share"));
        assertTrue(ex.getMessage().contains("Extent Value"));
        assertTrue(ex.getMessage().contains("Boundary (North)"));
        assertTrue(ex.getMessage().contains("Admin"));
    }
}
