package in.gov.slate.security;

import java.awt.Color;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.geom.AffineTransform;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Base64;
import java.util.Deque;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import javax.imageio.ImageIO;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import in.gov.slate.common.ApiException;

@Service
public class CaptchaService {

    static {
        System.setProperty("java.awt.headless", "true");
    }

    private static final String ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";
    private static final int CODE_LENGTH = 6;
    private static final long TTL_SECONDS = 300;
    private static final int MAX_CHALLENGES = 10_000;
    private static final int MAX_RATE_KEYS = 20_000;
    private static final int RESET_LIMIT_MAX = 5;
    private static final long RESET_WINDOW_SECONDS = 900;

    private record Challenge(String answer, Instant expiresAt) {
    }

    private final SecureRandom random = new SecureRandom();
    private final ConcurrentHashMap<String, Challenge> challenges = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Deque<Instant>> resetHits = new ConcurrentHashMap<>();

    public Map<String, Object> generate() {
        Instant now = Instant.now();
        if (challenges.size() >= MAX_CHALLENGES) {
            challenges.entrySet().removeIf(e -> now.isAfter(e.getValue().expiresAt()));
            if (challenges.size() >= MAX_CHALLENGES) {
                throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "CAPTCHA_CAPACITY_EXCEEDED",
                        "Too many active CAPTCHA challenges. Please try again shortly.");
            }
        }
        String code = randomCode();
        String id = UUID.randomUUID().toString();
        challenges.put(id, new Challenge(code, now.plusSeconds(TTL_SECONDS)));
        String dataUrl = "data:image/png;base64," + Base64.getEncoder().encodeToString(renderPng(code));
        return Map.of(
                "captchaId", id,
                "imageDataUrl", dataUrl,
                "expiresInSeconds", TTL_SECONDS);
    }

    String answerForTest(String captchaId) {
        Challenge c = challenges.get(captchaId);
        return c != null ? c.answer() : null;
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

    public void checkIpRateLimit(String ip) {
        String ipKey = "ip:" + (ip == null || ip.isBlank() ? "unknown" : ip.trim());
        enforceWindow(ipKey, Instant.now());
    }

    public void checkAccountRateLimit(String canonicalAccountKey) {
        String acctKey = "acct:" + (canonicalAccountKey == null ? "" : canonicalAccountKey.trim().toLowerCase(Locale.ROOT));
        enforceWindow(acctKey, Instant.now());
    }

    private void enforceWindow(String key, Instant now) {
        Instant cutoff = now.minusSeconds(RESET_WINDOW_SECONDS);
        if (resetHits.size() >= MAX_RATE_KEYS && !resetHits.containsKey(key)) {
            pruneRateKeys(cutoff);
            if (resetHits.size() >= MAX_RATE_KEYS) {
                throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "RATE_LIMIT_EXCEEDED",
                        "Too many password reset requests. Please try again later.");
            }
        }
        Deque<Instant> hits = resetHits.computeIfAbsent(key, k -> new ArrayDeque<>());
        synchronized (hits) {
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

    private void pruneRateKeys(Instant cutoff) {
        resetHits.entrySet().removeIf(entry -> {
            Deque<Instant> hits = entry.getValue();
            synchronized (hits) {
                while (!hits.isEmpty() && hits.peekFirst().isBefore(cutoff)) {
                    hits.pollFirst();
                }
                return hits.isEmpty();
            }
        });
    }

    private String randomCode() {
        StringBuilder sb = new StringBuilder(CODE_LENGTH);
        for (int i = 0; i < CODE_LENGTH; i++) {
            sb.append(ALPHABET.charAt(random.nextInt(ALPHABET.length())));
        }
        return sb.toString();
    }

    private byte[] renderPng(String code) {
        int width = 200;
        int height = 56;
        BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = image.createGraphics();
        try {
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g.setColor(new Color(0xF1, 0xF5, 0xF9));
            g.fillRect(0, 0, width, height);

            g.setColor(new Color(0x94, 0xA3, 0xB8));
            for (int i = 0; i < 8; i++) {
                g.drawLine(random.nextInt(width), random.nextInt(height),
                        random.nextInt(width), random.nextInt(height));
            }
            for (int i = 0; i < 90; i++) {
                int x = random.nextInt(width);
                int y = random.nextInt(height);
                g.fillRect(x, y, 2, 2);
            }

            g.setFont(new Font(Font.MONOSPACED, Font.BOLD, 28));
            g.setColor(new Color(0x0F, 0x17, 0x2A));
            for (int i = 0; i < code.length(); i++) {
                int x = 18 + i * 28 + random.nextInt(5);
                int y = 38 + random.nextInt(7) - 3;
                double angle = Math.toRadians(random.nextInt(28) - 14);
                AffineTransform saved = g.getTransform();
                g.rotate(angle, x, y);
                g.drawString(String.valueOf(code.charAt(i)), x, y);
                g.setTransform(saved);
            }
        } finally {
            g.dispose();
        }
        try (ByteArrayOutputStream baos = new ByteArrayOutputStream()) {
            ImageIO.write(image, "png", baos);
            return baos.toByteArray();
        } catch (IOException ex) {
            throw new IllegalStateException("Failed to render CAPTCHA image", ex);
        }
    }

    private ApiException invalidCaptcha() {
        return new ApiException(HttpStatus.BAD_REQUEST, "INVALID_CAPTCHA", "Invalid or expired CAPTCHA code");
    }
}
