package in.gov.slate.chain;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.core.namedparam.SqlParameterSource;

import com.fasterxml.jackson.databind.ObjectMapper;

import in.gov.slate.security.AuthEmailService;

class ChainReconciliationServiceTest {

    @Test
    void sendsNoEmailWhenNoMismatchesExist() {
        NamedParameterJdbcTemplate jdbc = mock(NamedParameterJdbcTemplate.class);
        ChainService chain = mock(ChainService.class);
        PropertyIntegrityService integrity = mock(PropertyIntegrityService.class);
        AuthEmailService email = mock(AuthEmailService.class);

        ChainReconciliationService svc = new ChainReconciliationService(jdbc, chain, new ObjectMapper());
        svc.setIntegrityService(integrity);
        svc.setEmailService(email);

        when(jdbc.queryForList(anyString(), anyMap()))
                .thenReturn(List.of(), List.of(Map.of("property_id", 1L)));
        when(integrity.verifyProperty(1L)).thenReturn(Map.of(
                "status", "VERIFIED", "mismatch", false, "propertyRef", "PROP-TN-1",
                "stateCode", "TN", "changedFields", List.of()));

        Map<String, Object> result = svc.run("NIGHTLY");
        assertEquals("VERIFIED", result.get("outcome"));
        assertEquals(0, result.get("mismatches"));
        assertEquals(0, result.get("emailsSent"));
        verify(email, never()).sendSystemAlert(anyString(), anyString(), anyString());
    }

    @Test
    @SuppressWarnings("unchecked")
    void emailsStateAdminAndCentralAdminWhenMismatchDetected() {
        NamedParameterJdbcTemplate jdbc = mock(NamedParameterJdbcTemplate.class);
        ChainService chain = mock(ChainService.class);
        PropertyIntegrityService integrity = mock(PropertyIntegrityService.class);
        AuthEmailService email = mock(AuthEmailService.class);

        ChainReconciliationService svc = new ChainReconciliationService(jdbc, chain, new ObjectMapper());
        svc.setIntegrityService(integrity);
        svc.setEmailService(email);

        when(jdbc.queryForList(anyString(), anyMap()))
                .thenReturn(List.of(), List.of(Map.of("property_id", 42L)));
        when(integrity.verifyProperty(42L)).thenReturn(Map.of(
                "status", "MISMATCH",
                "mismatch", true,
                "propertyRef", "PROP-TN-0042",
                "ulpin", "ULPIN-42",
                "tokenRef", "SLATE-TN-00000042",
                "stateCode", "TN",
                "changedFields", List.of("Owner Name / Ownership Share", "Boundary (North)")));
        when(jdbc.query(anyString(), any(SqlParameterSource.class), any(RowMapper.class)))
                .thenReturn(List.of("tn-admin@slate.gov.in"), List.of("central-admin@slate.gov.in"));
        when(email.sendSystemAlert(anyString(), anyString(), anyString())).thenReturn(true);

        Map<String, Object> result = svc.run("NIGHTLY");
        assertEquals("MISMATCH", result.get("outcome"));
        assertEquals(1, result.get("mismatches"));
        assertEquals(2, result.get("emailsSent"));
        verify(email).sendSystemAlert(eq("tn-admin@slate.gov.in"), contains("TN"), contains("PROP-TN-0042"));
        verify(email).sendSystemAlert(eq("central-admin@slate.gov.in"), contains("1 properties"), contains("Boundary (North)"));
    }
}
