package io.github.garima24112000.strata.storage;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Looks for a log's id and secret in what a server shows: as raw bytes, hexadecimal or decimal, in both byte orders. */
public final class SecretForms {
    private SecretForms() {
    }

    /** As {@link #in(byte[], LogIdentity)}, with the identity in the header of {@code logFile}. */
    public static List<String> in(byte[] shown, byte[] logFile) {
        return in(shown, SegmentHeader.decode(logFile).log());
    }

    /** The forms found, by name; empty if nothing is shown. */
    static List<String> in(byte[] shown, LogIdentity log) {
        String raw = new String(shown, StandardCharsets.ISO_8859_1);
        String text = raw.toLowerCase(Locale.ROOT);
        List<String> found = new ArrayList<>();
        Map<String, Long> words = new LinkedHashMap<>();
        words.put("log id", log.logId());
        words.put("first half of the secret", log.secret0());
        words.put("second half of the secret", log.secret1());
        words.forEach((name, word) -> {
            for (long value : new long[] {word, Long.reverseBytes(word)}) {
                byte[] bytes = ByteBuffer.allocate(Long.BYTES).putLong(value).array();
                if (raw.contains(new String(bytes, StandardCharsets.ISO_8859_1))) {
                    found.add(name + " as bytes");
                }
                for (String form : List.of(Long.toString(value), Long.toUnsignedString(value), Long.toHexString(value))) {
                    if (text.contains(form)) {
                        found.add(name + " as " + form);
                    }
                }
            }
        });
        return found;
    }
}
