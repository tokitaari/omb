package io.github.tokitaari.omb.deadletter;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.util.Map;

import org.junit.jupiter.api.Test;

/** How the web UI shows a dead letter's content: text or hex. See docs/testing/test-catalog.md (T-133). */
class DeadLetterContentTest {

    private static DeadLetter letter(byte[] body, boolean text) {
        return new DeadLetter("id-1", body, text, Map.of(), null);
    }

    private static byte[] utf8(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    /** T-133 */
    @Test
    void textIsShownAsTextAndBinaryAsHex() {
        assertThat(letter(utf8("{\"name\": \"Müller\",\n\t\"total\": 12.5}\r\n"), true).printable()).isTrue();
        assertThat(letter(new byte[0], false).printable()).isTrue();
        // A PDF from an SMB share is marked as text by the store, but is not printable.
        byte[] pdf = {'%', 'P', 'D', 'F', '-', '1', '.', '7', '\n', (byte) 0xE2, (byte) 0xE3, (byte) 0xCF, (byte) 0xD3, 0};
        assertThat(letter(pdf, true).printable()).isFalse();
        assertThat(letter(new byte[] {'a', 0, 'b'}, true).printable()).isFalse();
        assertThat(letter(new byte[] {(byte) 0xC3, (byte) 0x28}, true).printable()).as("invalid UTF-8").isFalse();
        assertThat(letter(new byte[] {'a', 0x1B, 'b'}, true).printable()).as("escape character").isFalse();

        byte[] binary = new byte[20];
        for (int i = 0; i < binary.length; i++) {
            binary[i] = (byte) (0x41 + i);
        }
        binary[3] = 0;
        assertThat(letter(binary, false).hexDump()).isEqualTo(
                "00000000  41 42 43 00 45 46 47 48  49 4a 4b 4c 4d 4e 4f 50  |ABC.EFGHIJKLMNOP|\n"
                        + "00000010  51 52 53 54                                       |QRST|");

        // Only the beginning is shown on the page; the download has everything.
        byte[] large = new byte[DeadLetter.HEX_LIMIT + 100];
        assertThat(letter(large, false).hexDump().lines()).hasSize(DeadLetter.HEX_LIMIT / 16);
        assertThat(letter(large, false).truncated()).isTrue();
        String longText = "x".repeat(DeadLetter.TEXT_LIMIT + 10);
        assertThat(letter(utf8(longText), true).displayText()).hasSize(DeadLetter.TEXT_LIMIT);
        assertThat(letter(utf8(longText), true).truncated()).isTrue();
        assertThat(letter(utf8("short"), true).truncated()).isFalse();
        // A multi-byte character at the limit is not cut in half.
        String umlauts = "ü".repeat(DeadLetter.TEXT_LIMIT);
        assertThat(letter(utf8(umlauts), true).displayText()).isEqualTo("ü".repeat(DeadLetter.TEXT_LIMIT / 2));
    }

    /** T-133 */
    @Test
    void downloadNamesAreSafe() {
        assertThat(new DeadLetter("id-1", new byte[0], true, Map.of("ombDeadLetterFileName", "invoice 7.pdf"), null)
                .downloadName()).isEqualTo("invoice 7.pdf");
        assertThat(new DeadLetter("id-1", new byte[0], true, Map.of("ombDeadLetterFileName", "..\\x\"y.pdf"), null)
                .downloadName()).isEqualTo("___x_y.pdf");
        assertThat(letter(utf8("text"), true).downloadName()).isEqualTo("id-1.txt");
        assertThat(letter(new byte[] {0, 1}, false).downloadName()).isEqualTo("id-1.bin");
        assertThat(new DeadLetter("invoice-7.pdf", new byte[] {0}, true, Map.of(), null).downloadName())
                .isEqualTo("invoice-7.pdf");
        assertThat(new DeadLetter("414d5120514d31", new byte[] {0}, false, Map.of(), null).downloadName())
                .isEqualTo("414d5120514d31.bin");
    }
}
