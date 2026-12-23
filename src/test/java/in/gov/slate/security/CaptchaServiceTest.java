package in.gov.slate.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Base64;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import in.gov.slate.common.ApiException;

class CaptchaServiceTest {

    private final CaptchaService service = new CaptchaService();

    @Test
    void generatePngAndVerifySingleUseCaptcha() {
        var generated = service.generate();
        String id = (String) generated.get("captchaId");
        String dataUrl = (String) generated.get("imageDataUrl");
        assertThat(id).isNotBlank();
        assertThat(dataUrl).startsWith("data:image/png;base64,");
        byte[] png = Base64.getDecoder().decode(dataUrl.substring("data:image/png;base64,".length()));
        assertThat(png.length).isGreaterThan(100);
        // PNG magic bytes: 89 50 4E 47
        assertThat(png[0]).isEqualTo((byte) 0x89);
        assertThat(png[1]).isEqualTo((byte) 0x50);
        assertThat(png[2]).isEqualTo((byte) 0x4E);
        assertThat(png[3]).isEqualTo((byte) 0x47);

        String code = service.answerForTest(id);
        assertThat(code).hasSize(6);

        service.verifyAndConsume(id, code.toLowerCase());

        assertThatThrownBy(() -> service.verifyAndConsume(id, code))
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
    void passwordResetRateLimitsIpAndAccountSeparately() {
        for (int i = 0; i < 5; i++) {
            service.checkIpRateLimit("203.0.113.10");
            service.checkAccountRateLimit("uid:1");
        }
        assertThatThrownBy(() -> service.checkIpRateLimit("203.0.113.10"))
                .isInstanceOf(ApiException.class)
                .extracting(e -> ((ApiException) e).getStatus())
                .isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThatThrownBy(() -> service.checkAccountRateLimit("uid:1"))
                .isInstanceOf(ApiException.class)
                .extracting(e -> ((ApiException) e).getStatus())
                .isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
    }
}
