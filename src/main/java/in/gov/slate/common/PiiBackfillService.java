package in.gov.slate.common;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * Idempotent AES-256-GCM backfill for existing plaintext rows in {@code core.property}
 * ({@code boundary_*}), {@code core.property_owner} ({@code owner_name} and PII columns),
 * and {@code revenue.current_state} ({@code revenue_record_ref}). Already-encrypted
 * ({@code enc:...}) values are untouched.
 */
@Service
public class PiiBackfillService implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(PiiBackfillService.class);

    private final NamedParameterJdbcTemplate jdbc;
    private final PiiCrypto pii;
    private final boolean runOnStartup;

    public PiiBackfillService(NamedParameterJdbcTemplate jdbc, PiiCrypto pii,
                              @Value("${slate.pii.backfill-on-startup:true}") boolean runOnStartup) {
        this.jdbc = jdbc;
        this.pii = pii;
        this.runOnStartup = runOnStartup;
    }

    @Override
    public void run(ApplicationArguments args) {
        if (!runOnStartup) {
            return;
        }
        try {
            Map<String, Integer> counts = backfillAll();
            int total = counts.values().stream().mapToInt(Integer::intValue).sum();
            if (total > 0) {
                log.info("PII/Property AES-256-GCM backfill encrypted {} rows: {}", total, counts);
            }
        } catch (Exception ex) {
            log.warn("PII/Property startup backfill skipped: {}", ex.getMessage());
        }
    }

    public Map<String, Integer> backfillAll() {
        Map<String, Integer> counts = new LinkedHashMap<>();
        counts.put("core.property", backfillPropertyBoundaries());
        counts.put("core.property_owner", backfillPropertyOwners());
        counts.put("revenue.current_state", backfillRevenueRecordRefs());
        return counts;
    }

    int backfillPropertyBoundaries() {
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT id, boundary_north, boundary_south, boundary_east, boundary_west
                  FROM core.property
                 WHERE (boundary_north IS NOT NULL AND boundary_north <> '' AND boundary_north NOT LIKE 'enc:%')
                    OR (boundary_south IS NOT NULL AND boundary_south <> '' AND boundary_south NOT LIKE 'enc:%')
                    OR (boundary_east  IS NOT NULL AND boundary_east  <> '' AND boundary_east  NOT LIKE 'enc:%')
                    OR (boundary_west  IS NOT NULL AND boundary_west  <> '' AND boundary_west  NOT LIKE 'enc:%')
                """, Map.of());
        int updated = 0;
        for (Map<String, Object> r : rows) {
            jdbc.update("""
                    UPDATE core.property
                       SET boundary_north = :north,
                           boundary_south = :south,
                           boundary_east  = :east,
                           boundary_west  = :west
                     WHERE id = :id
                    """, new MapSqlParameterSource()
                    .addValue("id", r.get("id"))
                    .addValue("north", pii.protect(r.get("boundary_north")))
                    .addValue("south", pii.protect(r.get("boundary_south")))
                    .addValue("east", pii.protect(r.get("boundary_east")))
                    .addValue("west", pii.protect(r.get("boundary_west"))));
            updated++;
        }
        return updated;
    }

    int backfillPropertyOwners() {
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT id, owner_name, aadhaar_number, pan, mobile, address,
                       representative_aadhaar, representative_pan, representative_mobile
                  FROM core.property_owner
                 WHERE (owner_name IS NOT NULL AND owner_name <> '' AND owner_name NOT LIKE 'enc:%')
                    OR (aadhaar_number IS NOT NULL AND aadhaar_number <> '' AND aadhaar_number NOT LIKE 'enc:%')
                    OR (pan IS NOT NULL AND pan <> '' AND pan NOT LIKE 'enc:%')
                    OR (mobile IS NOT NULL AND mobile <> '' AND mobile NOT LIKE 'enc:%')
                    OR (address IS NOT NULL AND address <> '' AND address NOT LIKE 'enc:%')
                    OR (representative_aadhaar IS NOT NULL AND representative_aadhaar <> '' AND representative_aadhaar NOT LIKE 'enc:%')
                    OR (representative_pan IS NOT NULL AND representative_pan <> '' AND representative_pan NOT LIKE 'enc:%')
                    OR (representative_mobile IS NOT NULL AND representative_mobile <> '' AND representative_mobile NOT LIKE 'enc:%')
                """, Map.of());
        int updated = 0;
        for (Map<String, Object> r : rows) {
            jdbc.update("""
                    UPDATE core.property_owner
                       SET owner_name = :ownerName,
                           aadhaar_number = :aadhaar,
                           pan = :pan,
                           mobile = :mobile,
                           address = :address,
                           representative_aadhaar = :repAadhaar,
                           representative_pan = :repPan,
                           representative_mobile = :repMobile
                     WHERE id = :id
                    """, new MapSqlParameterSource()
                    .addValue("id", r.get("id"))
                    .addValue("ownerName", pii.protect(r.get("owner_name")))
                    .addValue("aadhaar", pii.protect(r.get("aadhaar_number")))
                    .addValue("pan", pii.protect(r.get("pan")))
                    .addValue("mobile", pii.protect(r.get("mobile")))
                    .addValue("address", pii.protect(r.get("address")))
                    .addValue("repAadhaar", pii.protect(r.get("representative_aadhaar")))
                    .addValue("repPan", pii.protect(r.get("representative_pan")))
                    .addValue("repMobile", pii.protect(r.get("representative_mobile"))));
            updated++;
        }
        return updated;
    }

    int backfillRevenueRecordRefs() {
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT id, revenue_record_ref
                  FROM revenue.current_state
                 WHERE revenue_record_ref IS NOT NULL AND revenue_record_ref <> ''
                   AND revenue_record_ref NOT LIKE 'enc:%'
                """, Map.of());
        int updated = 0;
        for (Map<String, Object> r : rows) {
            jdbc.update("""
                    UPDATE revenue.current_state
                       SET revenue_record_ref = :ref
                     WHERE id = :id
                    """, new MapSqlParameterSource()
                    .addValue("id", r.get("id"))
                    .addValue("ref", pii.protect(r.get("revenue_record_ref"))));
            updated++;
        }
        return updated;
    }
}
