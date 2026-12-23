package in.gov.slate.security;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Base64;
import java.util.Deque;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import in.gov.slate.common.ApiException;

@Service
public class CaptchaService {

    private static final String ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";
    private static final int CODE_LENGTH = 6;
    private static final long TTL_SECONDS = 300;
    private static final int MAX_CHALLENGES = 10_000;
    private static final int RESET_LIMIT_MAX = 5;
    private static final long RESET_WINDOW_SECONDS = 900;

    private record Challenge(String answer, Instant expiresAt) {
    }

    private final SecureRandom random = new SecureRandom();
    private final ConcurrentHashMap<String, Challenge> challenges = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Deque<Instant>> resetHits = new ConcurrentHashMap<>();

    public Map<String, Object> generate() {
        pruneExpired();
        String code = randomCode();
        String id = UUID.randomUUID().toString();
        challenges.put(id, new Challenge(code, Instant.now().plusSeconds(TTL_SECONDS)));
        String svg = renderSvg(code);
        String dataUrl = "data:image/svg+xml;base64,"
                + Base64.getEncoder().encodeToString(svg.getBytes(StandardCharsets.UTF_8));
        return Map.of(
                "captchaId", id,
                "imageDataUrl", dataUrl,
                "expiresInSeconds", TTL_SECONDS);
    }

    public void verifyAndConsume(String captchaId, String answer) {
        if (captchaId == null || captchaId.isBlank() || answer == null || answer.isBlank()) {
            throw invalidCaptcha();
        }
        Challenge challenge = challenges.remove(captchaId.trim());
        if (challenge == null || Instant.now().isAfter(challenge.expiresAt())) {
            throw invalidCaptcha();
        }
        String normalized = answer.trim().toUpperCase(Locale.ROOT);
        if (!challenge.answer().equals(normalized)) {
            throw invalidCaptcha();
        }
    }

    public void checkPasswordResetRateLimit(String ip, String loginId) {
        Instant now = Instant.now();
        String ipKey = "ip:" + (ip == null || ip.isBlank() ? "unknown" : ip.trim());
        String acctKey = "acct:" + (loginId == null ? "" : loginId.trim().toLowerCase(Locale.ROOT));
        enforceWindow(ipKey, now);
        enforceWindow(acctKey, now);
    }

    private void enforceWindow(String key, Instant now) {
        Deque<Instant> hits = resetHits.computeIfAbsent(key, k -> new ArrayDeque<>());
        synchronized (hits) {
            Instant cutoff = now.minusSeconds(RESET_WINDOW_SECONDS);
            while (!hits.isEmpty() && hits.peekFirst().isBefore(cutoff)) {
                hits.pollFirst();
            }
            if (hits.size() >= RESET_LIMIT_MAX) {
                throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "RATE_LIMIT_EXCEEDED",
                        "Too many password reset requests. Please try again later.");
            }
            hits.addLast(now);
        }
    }

    private String randomCode() {
        StringBuilder sb = new StringBuilder(CODE_LENGTH);
        for (int i = 0; i < CODE_LENGTH; i++) {
            sb.append(ALPHABET.charAt(random.nextInt(ALPHABET.length())));
        }
        return sb.toString();
    }

    private void pruneExpired() {
        if (challenges.size() < MAX_CHALLENGES) {
            return;
        }
        Instant now = Instant.now();
        challenges.entrySet().removeIf(e -> now.isAfter(e.getValue().expiresAt()));
    }

    private String renderSvg(String code) {
        StringBuilder svg = new StringBuilder();
        svg.append("<svg xmlns='http://www.w3.org/2000/svg' width='200' height='56' viewBox='0 0 200 56'>");
        svg.append("<rect width='200' height='56' rx='8' fill='#F1F5F9'/>");
        for (int i = 0; i < 6; i++) {
            int x1 = random.nextInt(200);
            int y1 = random.nextInt(56);
            int x2 = random.nextInt(200);
            int y2 = random.nextInt(56);
            svg.append("<line x1='").append(x1).append("' y1='").append(y1)
                    .append("' x2='").append(x2).append("' y2='").append(y2)
                    .append("' stroke='#94A3B8' stroke-width='1.2' opacity='0.6'/>");
        }
        for (int i = 0; i < code.length(); i++) {
            int x = 20 + i * 28 + random.nextInt(5);
            int y = 36 + random.nextInt(7) - 3;
            int rot = random.nextInt(25) - 12;
            svg.append("<text x='").append(x).append("' y='").append(y)
                    .append("' font-family='monospace' font-size='26' font-weight='bold' fill='#0F172A' transform='rotate(")
                    .append(rot).append(" ").append(x).append(" ").append(y).append(")'>")
                    .append(code.charAt(i)).append("</text>");
        }
        svg.append("</svg>");
        return svg.toString();
    }

    private ApiException invalidCaptcha() {
        return new ApiException(HttpStatus.BAD_REQUEST, "INVALID_CAPTCHA", "Invalid or expired CAPTCHA code");
    }
}
