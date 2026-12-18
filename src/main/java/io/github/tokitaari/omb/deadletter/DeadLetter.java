package io.github.tokitaari.omb.deadletter;

import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Map;

import io.github.tokitaari.omb.bridge.DeadLetterDetails;

/**
 * A message parked in a dead-letter endpoint.
 *
 * @param id      identifies the message within its dead-letter endpoint: header
 *                {@code ombDeadLetterId}, otherwise the IBM MQ message id or RabbitMQ
 *                {@code message_id}; for SMB the file name
 * @param body    message body as stored
 * @param text    whether the body is text (IBM MQ text message, RabbitMQ {@code text/*}, any file)
 * @param headers  failure details and other application headers
 * @param parkedAt when the message was parked: header {@code ombDeadLetterFailedAt}, otherwise the
 *                 time the dead-letter endpoint records (put time, timestamp, file time); null if unknown
 */
public record DeadLetter(String id, byte[] body, boolean text, Map<String, String> headers, Instant parkedAt) {

    public DeadLetter {
        headers = Map.copyOf(headers);
    }

    /** The parking time from the failure details, otherwise {@code fallback}. */
    static Instant parkedAt(Map<String, String> headers, Instant fallback) {
        String failedAt = headers.get(DeadLetterDetails.FAILED_AT);
        if (failedAt != null) {
            try {
                return Instant.parse(failedAt);
            } catch (DateTimeParseException e) {
                // fall back to the endpoint's time
            }
        }
        return fallback;
    }

    /** At most this many bytes of a text body are shown on the page. */
    public static final int TEXT_LIMIT = 64 * 1024;

    /** At most this many bytes of a binary body are shown as hex on the page. */
    public static final int HEX_LIMIT = 4 * 1024;

    /** The body decoded as UTF-8, for display. */
    public String bodyText() {
        return new String(body, StandardCharsets.UTF_8);
    }

    /**
     * Whether the body can be shown as text: valid UTF-8 without control characters other than tab, line feed,
     * form feed and carriage return. Files from SMB shares count as text for the bridge, but a PDF or image is not
     * printable.
     */
    public boolean printable() {
        CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT);
        CharBuffer chars;
        try {
            chars = decoder.decode(ByteBuffer.wrap(body));
        } catch (CharacterCodingException e) {
            return false;
        }
        for (int i = 0; i < chars.length(); i++) {
            char c = chars.charAt(i);
            if ((c < 0x20 && c != '\t' && c != '\n' && c != '\f' && c != '\r') || c == 0x7F) {
                return false;
            }
        }
        return true;
    }

    /** Whether the page shows only the beginning of the body. */
    public boolean truncated() {
        return body.length > (printable() ? TEXT_LIMIT : HEX_LIMIT);
    }

    /** The text shown on the page: the first {@link #TEXT_LIMIT} bytes, never ending in half a character. */
    public String displayText() {
        if (body.length <= TEXT_LIMIT) {
            return bodyText();
        }
        CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPLACE).onUnmappableCharacter(CodingErrorAction.REPLACE);
        CharBuffer out = CharBuffer.allocate(TEXT_LIMIT);
        // endOfInput=false keeps an incomplete character at the end out of the result.
        decoder.decode(ByteBuffer.wrap(body, 0, TEXT_LIMIT), out, false);
        return out.flip().toString();
    }

    /** The first {@link #HEX_LIMIT} bytes as a hex dump: offset, 16 bytes in hex, the printable ASCII characters. */
    public String hexDump() {
        int length = Math.min(body.length, HEX_LIMIT);
        StringBuilder dump = new StringBuilder();
        for (int line = 0; line < length; line += 16) {
            if (line > 0) {
                dump.append('\n');
            }
            dump.append(String.format("%08x ", line));
            StringBuilder ascii = new StringBuilder();
            for (int i = line; i < line + 16; i++) {
                if (i - line == 8) {
                    dump.append(' ');
                }
                if (i < length) {
                    int b = body[i] & 0xFF;
                    dump.append(String.format(" %02x", b));
                    ascii.append(b >= 0x20 && b < 0x7F ? (char) b : '.');
                } else {
                    dump.append("   ");
                }
            }
            dump.append("  |").append(ascii).append('|');
        }
        return dump.toString();
    }

    /**
     * A safe file name for the download: the original SMB file name if known, or else the id. The name
     * gets {@code .txt} or {@code .bin} if it has no extension.
     */
    public String downloadName() {
        String original = headers.get(DeadLetterDetails.FILE_NAME);
        String name = original != null && !original.isBlank() ? original
                // An SMB dead letter's id is its file name, which usually has an extension already.
                : id.matches(".+\\.[A-Za-z0-9]{1,8}") ? id : id + (printable() ? ".txt" : ".bin");
        name = name.replaceAll("[^A-Za-z0-9._ -]", "_");
        int dots = 0;
        while (dots < name.length() && name.charAt(dots) == '.') {
            dots++;
        }
        // No hidden files and no "..": leading dots become underscores.
        return "_".repeat(dots) + name.substring(dots);
    }
}
