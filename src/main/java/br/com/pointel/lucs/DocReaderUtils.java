package br.com.pointel.lucs;

import java.util.regex.Pattern;

/**
 * Package-private text operations shared by the document readers.
 *
 * <p>This class centralizes whitespace normalization, preview slicing and whitespace-token counting so
 * the supported document formats use the same definitions.
 */
final class DocReaderUtils {

    private static final Pattern WHITESPACE = Pattern.compile("\\s+");

    private DocReaderUtils() {}

    static String normalizeWhitespace(String text) {
        return WHITESPACE.matcher(text).replaceAll(" ");
    }

    static String preview(String text, int length) {
        return text.substring(0, Math.min(text.length(), length));
    }

    static int wordCount(String text) {
        if (text == null || text.trim().isEmpty()) {
            return 0;
        }
        return text.trim().split("\\s+").length;
    }
}
