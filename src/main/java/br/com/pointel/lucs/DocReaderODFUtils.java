package br.com.pointel.lucs;

import java.io.File;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.apache.commons.io.FilenameUtils;

/** Supported OpenDocument and legacy OpenOffice extensions and recognition helpers. */
public class DocReaderODFUtils {
    private static final List<String> EXTENSIONS = List.of(
            "odt", "ott", "odm", "oth", "ods", "ots", "odp", "otp",
            "odg", "otg", "odc", "otc", "odi", "oti", "odf", "otf", "odb",
            "fodt", "fods", "fodp", "fodg",
            "sxw", "stw", "sxg", "sxc", "stc", "sxi", "sti", "sxd", "std", "sxm");
    private static final Set<String> SUPPORTED_EXTENSIONS = Set.copyOf(EXTENSIONS);
    private static final Set<String> FLAT_EXTENSIONS = Set.of("fodt", "fods", "fodp", "fodg");
    private static final Set<String> FORMULA_EXTENSIONS = Set.of("odf", "otf", "sxm");
    private static final Set<String> SPREADSHEET_EXTENSIONS = Set.of("ods", "ots", "sxc", "stc", "fods");
    private static final Set<String> PRESENTATION_EXTENSIONS = Set.of("odp", "otp", "sxi", "sti", "fodp");
    private static final Set<String> DRAWING_EXTENSIONS = Set.of("odg", "otg", "sxd", "std", "fodg");

    /**
     * Checks whether a file has a supported OpenDocument or OpenOffice extension.
     *
     * @param file the file to check
     * @return {@code true} if its extension is supported
     */
    public static boolean isODFFile(File file) {
        return isODFFile(file.getName());
    }

    /**
     * Checks whether a file name has a supported OpenDocument or OpenOffice extension.
     *
     * @param fileName the file name to check
     * @return {@code true} if its extension is supported
     */
    public static boolean isODFFile(String fileName) {
        return SUPPORTED_EXTENSIONS.contains(extension(fileName));
    }

    /**
     * Returns the supported extensions in lowercase, without leading periods.
     *
     * @return an unmodifiable list of supported extensions
     */
    public static List<String> getAllExtensions() {
        return EXTENSIONS;
    }

    static String extension(String fileName) {
        return FilenameUtils.getExtension(fileName).toLowerCase(Locale.ROOT);
    }

    static boolean isFlat(String extension) {
        return FLAT_EXTENSIONS.contains(extension);
    }

    static boolean isFormula(String extension) {
        return FORMULA_EXTENSIONS.contains(extension);
    }

    static boolean isSpreadsheet(String extension) {
        return SPREADSHEET_EXTENSIONS.contains(extension);
    }

    static boolean isPresentation(String extension) {
        return PRESENTATION_EXTENSIONS.contains(extension);
    }

    static boolean isDrawing(String extension) {
        return DRAWING_EXTENSIONS.contains(extension);
    }
}
