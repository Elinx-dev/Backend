package in.gov.slate.chain;

import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import com.fasterxml.jackson.databind.ObjectMapper;

import in.gov.slate.security.AuthEmailService;

/**
 * Compares every token state hash and live property/owner values in PostgreSQL against
 * Hyperledger Fabric. Runs once daily at night (default 01:30) and emails State Admin
 * and Central Admin only when one or more mismatches are detected.
 */
@Service
public class ChainReconciliationService {

    private static final Logger log = LoggerFactory.getLogger(ChainReconciliationService.class);

    private final NamedParameterJdbcTemplate jdbc;
    private final ChainService chain;
    private final ObjectMapper mapper;
    private PropertyIntegrityService integrity;
    private AuthEmailService emailService;

    public ChainReconciliationService(NamedParameterJdbcTemplate jdbc, ChainService chain, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.chain = chain;
        this.mapper = mapper;
    }

    @Autowired(required = false)
    void setIntegrityService(PropertyIntegrityService integrity) {
        this.integrity = integrity;
    }

    @Autowired(required = false)
    void setEmailService(AuthEmailService emailService) {
        this.emailService = emailService;
    }

    @Scheduled(cron = "${slate.chain.reconcile-cron:0 30 1 * * *}")
    public void nightly() {
        run("NIGHTLY");
    }

    public Map<String, Object> run(String trigger) {
        var states = jdbc.queryForList("""
                SELECT t.token_ref, t.state_code, h.state_version, '0x' || encode(h.state_hash, 'hex') AS state_hash,
                       EXISTS (SELECT 1 FROM chain.blockchain_transaction b
                                WHERE b.token_id = t.id AND b.status = 'MINED'
                                  AND b.args_json->>'stateHash' = '0x' || encode(h.state_hash, 'hex')) AS mined
                  FROM chain.token_state_history h JOIN chain.token t ON t.id = h.token_id
                 ORDER BY t.id, h.state_version
                """, Map.of());
        int notAnchored = 0;
        int mismatches = 0;
        boolean anyConnected = false;
        List<Map<String, Object>> problems = new ArrayList<>();
        Set<String> tokens = new LinkedHashSet<>();
        for (Map<String, Object> s : states) {
            tokens.add((String) s.get("token_ref"));
            Boolean onChain = chain.hasState(((String) s.get("state_code")).trim(), (String) s.get("token_ref"),
                    (String) s.get("state_hash"));
            if (onChain == null) {
                continue;
            }
            anyConnected = true;
            String status = onChain ? null : Boolean.TRUE.equals(s.get("mined")) ? "MISMATCH" : "NOT_ANCHORED";
            if (status != null) {
                if ("MISMATCH".equals(status)) {
                    mismatches++;
                } else {
                    notAnchored++;
                }
                Map<String, Object> p = new LinkedHashMap<>();
                p.put("tokenRef", s.get("token_ref"));
                p.put("stateCode", String.valueOf(s.get("state_code")).trim());
                p.put("stateVersion", s.get("state_version"));
                p.put("status", status);
                problems.add(p);
            }
        }

        // Field-level verification of live core.property + core.property_owner against Hyperledger Fabric
        List<Map<String, Object>> propertyMismatches = new ArrayList<>();
        int propertiesChecked = 0;
        if (integrity != null) {
            var tokenizedProperties = jdbc.queryForList("""
                    SELECT DISTINCT t.property_id
                      FROM chain.token t
                     ORDER BY t.property_id
                    """, Map.of());
            for (Map<String, Object> row : tokenizedProperties) {
                long propertyId = ((Number) row.get("property_id")).longValue();
                Map<String, Object> res = integrity.verifyProperty(propertyId);
                propertiesChecked++;
                String status = String.valueOf(res.get("status"));
                if (!"LEDGER_UNAVAILABLE".equals(status) && !"NOT_TOKENIZED".equals(status)) {
                    anyConnected = true;
                }
                if (Boolean.TRUE.equals(res.get("mismatch"))) {
                    mismatches++;
                    propertyMismatches.add(res);
                    Map<String, Object> p = new LinkedHashMap<>();
                    p.put("propertyRef", res.get("propertyRef"));
                    p.put("ulpin", res.get("ulpin"));
                    p.put("tokenRef", res.get("tokenRef"));
                    p.put("stateCode", res.get("stateCode"));
                    p.put("changedFields", res.get("changedFields"));
                    p.put("status", "MISMATCH");
                    problems.add(p);
                }
            }
        }

        int emailsSent = 0;
        if (!propertyMismatches.isEmpty() || mismatches > 0) {
            emailsSent = notifyAdmins(trigger, propertyMismatches, problems);
        }

        String outcome = !anyConnected ? "NOT_CONFIGURED" : mismatches > 0 ? "MISMATCH"
                : notAnchored > 0 ? "PARTIAL" : "VERIFIED";
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("trigger", trigger);
        out.put("outcome", outcome);
        out.put("tokensChecked", tokens.size());
        out.put("propertiesChecked", propertiesChecked);
        out.put("statesChecked", states.size());
        out.put("notAnchored", notAnchored);
        out.put("mismatches", mismatches);
        out.put("emailsSent", emailsSent);
        out.put("problems", problems);
        try {
            jdbc.update("""
                    INSERT INTO chain.reconciliation_run (trigger, finished_at, outcome, tokens_checked, states_checked,
                        not_anchored, mismatches, details_json)
                    VALUES (:trigger, now(), :outcome, :tokens, :states, :notAnchored, :mismatches, cast(:details AS jsonb))
                    """, new MapSqlParameterSource().addValue("trigger", trigger).addValue("outcome", outcome)
                    .addValue("tokens", tokens.size()).addValue("states", states.size())
                    .addValue("notAnchored", notAnchored).addValue("mismatches", mismatches)
                    .addValue("details", mapper.writeValueAsString(problems)));
        } catch (Exception e) {
            throw new IllegalStateException("Cannot record reconciliation run", e);
        }
        return out;
    }

    private int notifyAdmins(String trigger, List<Map<String, Object>> propertyMismatches,
                             List<Map<String, Object>> allProblems) {
        if (emailService == null) {
            return 0;
        }
        List<Map<String, Object>> mismatchesOnly = propertyMismatches.isEmpty()
                ? allProblems.stream().filter(p -> "MISMATCH".equals(p.get("status"))).toList()
                : propertyMismatches;
        if (mismatchesOnly.isEmpty()) {
            return 0;
        }

        // Group mismatches by state_code for STATE_ADMIN alerts
        Map<String, List<Map<String, Object>>> byState = new LinkedHashMap<>();
        for (Map<String, Object> m : mismatchesOnly) {
            String sc = m.get("stateCode") == null ? "" : m.get("stateCode").toString().trim();
            byState.computeIfAbsent(sc, k -> new ArrayList<>()).add(m);
        }

        int sent = 0;
        Set<String> alreadyNotified = new LinkedHashSet<>();

        // 1. State Admins for each affected state
        for (var entry : byState.entrySet()) {
            String stateCode = entry.getKey();
            if (stateCode.isEmpty()) {
                continue;
            }
            List<String> stateAdmins = adminEmails("STATE_ADMIN", stateCode);
            String subject = "[SLATE ALERT] Hyperledger vs DB mismatch detected (" + stateCode + " - "
                    + entry.getValue().size() + " properties)";
            String body = formatAlertBody(trigger, stateCode, entry.getValue());
            for (String email : stateAdmins) {
                if (emailService.sendSystemAlert(email, subject, body)) {
                    sent++;
                }
                alreadyNotified.add(email.toLowerCase());
            }
        }

        // 2. Central Admins (all mismatched properties across states)
        List<String> centralAdmins = adminEmails("CENTRAL_ADMIN", null);
        String centralSubject = "[SLATE ALERT] Hyperledger vs DB mismatch detected ("
                + mismatchesOnly.size() + " properties)";
        String centralBody = formatAlertBody(trigger, "ALL STATES", mismatchesOnly);
        for (String email : centralAdmins) {
            if (alreadyNotified.contains(email.toLowerCase())) {
                continue;
            }
            if (emailService.sendSystemAlert(email, centralSubject, centralBody)) {
                sent++;
            }
        }
        log.warn("Reconciliation ({}) found {} mismatch(es); sent {} admin alert email(s)",
                trigger, mismatchesOnly.size(), sent);
        return sent;
    }

    private List<String> adminEmails(String roleCode, String stateCode) {
        String sql = """
                SELECT DISTINCT trim(u.email) AS email
                  FROM sec."user" u
                  JOIN sec.user_role ur ON ur.user_id = u.id
                  JOIN sec.role r ON r.id = ur.role_id
                 WHERE u.status = 'ACTIVE'
                   AND u.email IS NOT NULL AND trim(u.email) <> ''
                   AND r.code = :role
                """ + (stateCode != null ? " AND trim(u.state_code) = :state" : "");
        MapSqlParameterSource params = new MapSqlParameterSource("role", roleCode);
        if (stateCode != null) {
            params.addValue("state", stateCode);
        }
        return jdbc.query(sql, params, (rs, i) -> rs.getString("email"));
    }

    private static String formatAlertBody(String trigger, String scope, List<Map<String, Object>> items) {
        StringBuilder sb = new StringBuilder();
        sb.append("SLATE Automated Integrity Verification Alert\n");
        sb.append("============================================\n");
        sb.append("Run Trigger : ").append(trigger).append('\n');
        sb.append("Scope       : ").append(scope).append('\n');
        sb.append("Timestamp   : ").append(OffsetDateTime.now().format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)).append('\n');
        sb.append("Mismatches  : ").append(items.size()).append("\n\n");
        sb.append("The following properties have PostgreSQL values that do not match Hyperledger Fabric:\n\n");
        int idx = 1;
        for (Map<String, Object> m : items) {
            sb.append(idx++).append(". Property Ref: ").append(m.getOrDefault("propertyRef", "-"))
                    .append(" | ULPIN: ").append(m.getOrDefault("ulpin", "-"))
                    .append(" | Token: ").append(m.getOrDefault("tokenRef", "-"))
                    .append(" | State: ").append(m.getOrDefault("stateCode", "-"))
                    .append('\n');
            Object fields = m.get("changedFields");
            if (fields instanceof List<?> list && !list.isEmpty()) {
                sb.append("   Changed Fields: ").append(String.join(", ", list.stream().map(String::valueOf).toList()))
                        .append('\n');
            } else if (m.get("stateVersion") != null) {
                sb.append("   Issue: Anchored state version ").append(m.get("stateVersion"))
                        .append(" not found on Hyperledger Fabric\n");
            }
        }
        sb.append("\nAction Required: New transfers on these properties are automatically blocked until an Administrator reviews and resolves the discrepancy.\n");
        return sb.toString();
    }

    public Map<String, Object> latest() {
        var rows = jdbc.queryForList("""
                SELECT id, trigger, started_at, finished_at, outcome, tokens_checked, states_checked,
                       not_anchored, mismatches, details_json::text AS problems
                  FROM chain.reconciliation_run ORDER BY id DESC LIMIT 1
                """, Map.of());
        return rows.isEmpty() ? Map.of("outcome", "NEVER_RUN") : rows.get(0);
    }
}
