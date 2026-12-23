package in.gov.slate.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import in.gov.slate.common.ApiException;

class CaptchaServiceTest {

    private final CaptchaService service = new CaptchaService();

    @Test
    void generateAndVerifySingleUseCaptcha() {
        var generated = service.generate();
        String id = (String) generated.get("captchaId");
        String dataUrl = (String) generated.get("imageDataUrl");
        assertThat(id).isNotBlank();
        assertThat(dataUrl).startsWith("data:image/svg+xml;base64,");

        String svg = new String(
                Base64.getDecoder().decode(dataUrl.substring("data:image/svg+xml;base64,".length())),
                StandardCharsets.UTF_8);
        StringBuilder code = new StringBuilder();
        Matcher m = Pattern.compile(">([A-Z0-9])</text>").matcher(svg);
        while (m.find()) {
            code.append(m.group(1));
        }
        assertThat(code).hasSize(6);

        service.verifyAndConsume(id, code.toString().toLowerCase());

        assertThatThrownBy(() -> service.verifyAndConsume(id, code.toString()))
                .isInstanceOf(ApiException.class)
                .extracting(e -> ((ApiException) e).getStatus())
                .isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void invalidCaptchaIsRejected() {
        var generated = service.generate();
        String id = (String) generated.get("captchaId");
        assertThatThrownBy(() -> service.verifyAndConsume(id, "WRONG1"))
                .isInstanceOf(ApiException.class)
                .extracting(e -> ((ApiException) e).getStatus())
                .isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void passwordResetRateLimitBlocksSixthRequest() {
        for (int i = 0; i < 5; i++) {
            service.checkPasswordResetRateLimit("203.0.113.10", "ro.adyar");
        }
        assertThatThrownBy(() -> service.checkPasswordResetRateLimit("203.0.113.10", "ro.adyar"))
                .isInstanceOf(ApiException.class)
                .extracting(e -> ((ApiException) e).getStatus())
                .isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
    }
}
