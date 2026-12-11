package io.github.tokitaari.omb.bridge;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * File names that SMB cannot store as plain files are rejected before writing.
 * See docs/testing/test-catalog.md (T-22).
 */
class SmbFileNameValidationTest {

    @ParameterizedTest
    @ValueSource(strings = {"order-1.xml", "Lieferschein 5001.txt", "sub/dir/file.txt", "report-2026-12-09.csv"})
    void acceptsValidNames(String name) {
        assertThatCode(() -> BridgeRoutes.validateSmbFileName(name)).doesNotThrowAnyException();
    }

    @ParameterizedTest
    @ValueSource(strings = {"a:b.txt", "a*b", "a?b", "a\"b", "a<b", "a>b", "a|b", "a\\b", "a\tb", " ", ""})
    void rejectsInvalidNames(String name) {
        // A message error: the message is parked at once instead of being retried.
        assertThatThrownBy(() -> BridgeRoutes.validateSmbFileName(name)).isInstanceOf(MessageErrorException.class);
    }
}
