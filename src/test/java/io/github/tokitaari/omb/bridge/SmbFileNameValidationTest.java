package io.github.tokitaari.omb.bridge;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * File names that SMB cannot store as plain files are rejected before writing.
 * See docs/testing/test-catalog.md (T-22, T-144).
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
        // A message error: the bridge parks the message immediately and does not retry it.
        assertThatThrownBy(() -> BridgeRoutes.validateSmbFileName(name)).isInstanceOf(MessageErrorException.class);
    }

    /** Names from message data must not leave the target directory or hit reserved names (T-144). */
    @ParameterizedTest
    @ValueSource(strings = {"../x.txt", "../../etc/passwd", "sub/../../x.txt", "a/./b.txt", "/abs.txt", "sub//x.txt",
            "sub/", "..", ".", ".omb-tmp-order.xml", "sub/.omb-tmp-x", "CON", "nul.txt", "sub/COM1.log", "LPT9",
            "aux.tar.gz", "prn"})
    void rejectsNamesThatLeaveTheDirectoryOrAreReserved(String name) {
        assertThatThrownBy(() -> BridgeRoutes.validateSmbFileName(name)).isInstanceOf(MessageErrorException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"..x.txt", "x..txt", "sub/con-tract.pdf", "CONSOLE.txt", "omb-tmp-x", ".hidden"})
    void acceptsNamesThatOnlyLookSimilar(String name) {
        assertThatCode(() -> BridgeRoutes.validateSmbFileName(name)).doesNotThrowAnyException();
    }
}
