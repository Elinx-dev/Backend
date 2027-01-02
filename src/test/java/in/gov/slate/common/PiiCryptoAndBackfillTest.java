package in.gov.slate.common;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.core.namedparam.SqlParameterSource;

class PiiCryptoAndBackfillTest {

    @Test
    void encryptsAndRevealsOwnerPattaAndBoundaries() {
        PiiCrypto pii = new PiiCrypto("", "v1", "");
        String encOwner = pii.protect("Karthik Subramanian");
        String encPatta = pii.protect("PATTA-PER-1187");
        String encNorth = pii.protect("OMR Main Road");

        assertTrue(PiiCrypto.isEncrypted(encOwner));
        assertTrue(PiiCrypto.isEncrypted(encPatta));
        assertTrue(PiiCrypto.isEncrypted(encNorth));
        assertNotEquals("Karthik Subramanian", encOwner);

        Map<String, Object> row = new LinkedHashMap<>();
        row.put("owner_name", encOwner);
        row.put("patta_no", encPatta);
        row.put("boundary_north", encNorth);
        pii.revealRow(row);

        assertEquals("Karthik Subramanian", row.get("owner_name"));
        assertEquals("PATTA-PER-1187", row.get("patta_no"));
        assertEquals("OMR Main Road", row.get("boundary_north"));

        String csv = pii.revealCsv(encOwner + ", " + pii.protect("Meena Devi"));
        assertEquals("Karthik Subramanian, Meena Devi", csv);
    }

    @Test
    void backfillEncryptsPlaintextRowsIdempotently() {
        NamedParameterJdbcTemplate jdbc = mock(NamedParameterJdbcTemplate.class);
        PiiCrypto pii = new PiiCrypto("", "v1", "");
        PiiBackfillService backfill = new PiiBackfillService(jdbc, pii, false);

        Map<String, Object> prop = new LinkedHashMap<>();
        prop.put("id", 1L);
        prop.put("boundary_north", "North Road");
        prop.put("boundary_south", null);
        prop.put("boundary_east", "East Lake");
        prop.put("boundary_west", "");

        Map<String, Object> owner = new LinkedHashMap<>();
        owner.put("id", 2L);
        owner.put("owner_name", "Ramesh");
        owner.put("aadhaar_number", null);
        owner.put("pan", null);
        owner.put("mobile", null);
        owner.put("address", "Chennai");
        owner.put("representative_aadhaar", null);
        owner.put("representative_pan", null);
        owner.put("representative_mobile", null);

        Map<String, Object> rev = Map.of("id", 3L, "revenue_record_ref", "PATTA-001");

        when(jdbc.queryForList(anyString(), anyMap()))
                .thenReturn(List.of(prop), List.of(owner), List.of(rev));

        Map<String, Integer> counts = backfill.backfillAll();
        assertEquals(1, counts.get("core.property"));
        assertEquals(1, counts.get("core.property_owner"));
        assertEquals(1, counts.get("revenue.current_state"));
        verify(jdbc, times(3)).update(anyString(), any(SqlParameterSource.class));
    }
}
