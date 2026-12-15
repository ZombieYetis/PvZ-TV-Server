package org.marshive;

import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.regex.Pattern;

final class PlayerNamePolicy {
    private static final int MAX_UNITS = 12;
    private static final String[] MODE_PREFIXES = {"[VS]", "[COOP]"};
    private static final Pattern TEXT_ELEMENT = Pattern.compile("\\X");
    private final SensitiveWordFilter words;

    PlayerNamePolicy(SensitiveWordFilter words) {
        this.words = words;
    }

    static String decode(byte[] bytes) {
        // UTF-8 never needs more UTF-16 units than input bytes.
        CharBuffer text = CharBuffer.allocate(bytes.length);
        StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.IGNORE)
                .decode(ByteBuffer.wrap(bytes), text, true);
        return text.flip().toString();
    }

    String roomNameForAdmission(String raw) {
        if (raw != null) {
            for (String prefix : MODE_PREFIXES) {
                if (raw.startsWith(prefix)) return prefix + filterName(raw.substring(prefix.length()));
            }
        }
        return filterName(raw);
    }

    String playerName(String raw) {
        return maskHan(filterName(raw));
    }

    private String filterName(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        int[] points = raw.codePoints().filter(PlayerNamePolicy::allowed).toArray();
        return words.mask(new String(points, 0, points.length), MAX_UNITS);
    }

    static String maskHan(String name) {
        if (name.chars().allMatch(c -> c <= 0x7F)) return name;
        var elements = TEXT_ELEMENT.matcher(name);
        StringBuilder masked = null;
        int lastEnd = 0;
        while (elements.find()) {
            String element = elements.group();
            if (element.codePoints().anyMatch(PlayerNamePolicy::isHan)
                    || Normalizer.normalize(element, Normalizer.Form.NFKC).codePoints().anyMatch(PlayerNamePolicy::isHan)) {
                if (masked == null) masked = new StringBuilder(name.length());
                masked.append(name, lastEnd, elements.start()).append('*');
                lastEnd = elements.end();
            }
        }
        return masked == null ? name : masked.append(name, lastEnd, name.length()).toString();
    }

    private static boolean isHan(int point) {
        return Character.UnicodeScript.of(point) == Character.UnicodeScript.HAN
                // CJK Extensions I, H and J postdate the Unicode data in Java 17.
                || (point >= 0x2EBF0 && point <= 0x2EE5D)
                || (point >= 0x31350 && point <= 0x33479);
    }

    private static boolean allowed(int point) {
        return switch (Character.getType(point)) {
            case Character.FORMAT -> point == 0x200D; // Keep joined emoji intact.
            case Character.CONTROL, Character.SURROGATE, Character.LINE_SEPARATOR,
                    Character.PARAGRAPH_SEPARATOR -> false;
            default -> true;
        };
    }
}
