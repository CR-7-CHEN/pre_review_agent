package dev.prreview.review;

import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import static org.assertj.core.api.Assertions.*;

class PolicyTest {
    @Test void githubTokenAndSecretAreNoLongerRequiredEnvironmentVariables() {
        assertThatCode(() -> new Policy(new MockEnvironment())).doesNotThrowAnyException();
    }
}
