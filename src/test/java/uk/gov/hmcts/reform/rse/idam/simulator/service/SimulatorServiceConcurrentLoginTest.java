package uk.gov.hmcts.reform.rse.idam.simulator.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.server.ResponseStatusException;
import uk.gov.hmcts.reform.rse.idam.simulator.service.user.LiveMemoryService;
import uk.gov.hmcts.reform.rse.idam.simulator.service.user.SimObject;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SuppressWarnings({"PMD.JUnitAssertionsShouldIncludeMessage"})
public class SimulatorServiceConcurrentLoginTest {

    private static final String EMAIL = "user@example.com";
    private static final String USER_ID = "user-id";

    private final SimulatorService service = new SimulatorService();

    @BeforeEach
    public void setUp() {
        LiveMemoryService userService = new LiveMemoryService();
        userService.putSimObject(USER_ID, SimObject.builder().id(USER_ID).email(EMAIL).roles(List.of()).build());
        ReflectionTestUtils.setField(service, "userService", userService);
    }

    @Test
    public void shouldHonourEachCodeWhenOneUserLogsInTwiceAtOnce() {
        String first = service.geAuthCodeFromUserName(EMAIL, "first-nonce");
        String second = service.geAuthCodeFromUserName(EMAIL, "second-nonce");

        assertThat(service.checkUserInMemoryNotEmptyByCode(first).getEmail()).isEqualTo(EMAIL);
        service.invalidateAuthCode(first);

        // Exchanging the first login's code leaves the second's usable.
        assertThat(service.checkUserInMemoryNotEmptyByCode(second).getEmail()).isEqualTo(EMAIL);
        service.invalidateAuthCode(second);
    }

    @Test
    public void shouldRefuseACodeAlreadyExchanged() {
        String code = service.geAuthCodeFromUserName(EMAIL, null);
        service.invalidateAuthCode(code);

        assertThatThrownBy(() -> service.checkUserInMemoryNotEmptyByCode(code))
            .isInstanceOfSatisfying(ResponseStatusException.class,
                exception -> assertThat(exception.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED));
    }
}
