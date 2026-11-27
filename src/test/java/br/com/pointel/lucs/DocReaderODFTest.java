package br.com.pointel.lucs;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.apache.tika.exception.EncryptedDocumentException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class DocReaderODFTest {
    private static final String NAMESPACES = """
            xmlns:office="urn:oasis:names:tc:opendocument:xmlns:office:1.0"
            xmlns:text="urn:oasis:names:tc:opendocument:xmlns:text:1.0"
            xmlns:table="urn:oasis:names:tc:opendocument:xmlns:table:1.0"
            xmlns:draw="urn:oasis:names:tc:opendocument:xmlns:drawing:1.0"
            """;

    @TempDir
    Path tempDir;

    @Test
    void shouldExtractOpenDocumentFormatsAndIndexThem() throws Exception {
        createPackage("document.ODT", "text", "<text:p>writer   searchable</text:p>");
        createPackage("sheet.ods", "spreadsheet",
                "<table:table><table:table-row><table:table-cell><text:p>calc searchable</text:p>"
                        + "</table:table-cell></table:table-row></table:table><table:table/>");
        createPackage("slides.odp", "presentation",
                "<draw:page><draw:text-box><text:p>impress searchable</text:p></draw:text-box></draw:page>"
                        + "<draw:page/><draw:page/>");
        createPackage("drawing.odg", "drawing",
                "<draw:page><draw:text-box><text:p>draw searchable</text:p></draw:text-box></draw:page>");
        createPackage("template.ott", "text", "<text:p>template searchable</text:p>");
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(tempDir.resolve("legacy.sxw")))) {
            put(zip, "content.xml", """
                    <office:document-content xmlns:office="http://openoffice.org/2000/office"
                      xmlns:text="http://openoffice.org/2000/text">
                      <office:body><text:p>legacy searchable</text:p></office:body>
                    </office:document-content>
                    """);
        }
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(tempDir.resolve("database.odb")))) {
            put(zip, "content.xml", "<office:document-content " + NAMESPACES
                    + "><office:body><office:database/></office:body></office:document-content>");
            put(zip, "forms/Form1/content.xml", "<office:document-content " + NAMESPACES
                    + "><office:body><office:text><text:p>baseform searchable</text:p>"
                    + "</office:text></office:body></office:document-content>");
        }

        assertTrue(DocReader.canRead(tempDir.resolve("document.ODT").toFile()));
        assertFalse(DocReaderODF.canRead(tempDir.resolve("document.docx").toFile()));
        DocReader reader = new DocReader(tempDir.resolve("document.ODT").toFile());
        assertEquals("writer searchable", reader.read().trim());
        assertEquals("Example title", reader.getTitle());
        assertEquals("Example author", reader.getAuthor());
        assertEquals(2, reader.countPages());
        assertEquals(Date.from(Instant.parse("2020-01-02T03:04:05Z")), reader.getCreationDate());
        assertEquals(2, reader.getWordCount());
        assertEquals(reader.read().length(), reader.getCharCount());
        assertEquals("writer", reader.readPreview(6));
        assertEquals(List.of(reader.read()), reader.readLines());
        assertEquals(2, new DocReader(tempDir.resolve("sheet.ods").toFile()).countPages());
        assertEquals(3, new DocReader(tempDir.resolve("slides.odp").toFile()).countPages());
        assertEquals(1, new DocReader(tempDir.resolve("drawing.odg").toFile()).countPages());

        assertEquals(7, Lucs.indexFolder(tempDir).created());
        for (String token : List.of("writer", "calc", "impress", "draw", "template", "legacy", "baseform")) {
            assertEquals(1, Lucs.searchFolder(tempDir, token).size(), token);
        }
    }

    @Test
    void shouldReadFlatOpenDocumentAndFormulaText() throws Exception {
        for (String[] format : List.of(
                new String[]{"fodt", "text"}, new String[]{"fods", "spreadsheet"},
                new String[]{"fodp", "presentation"}, new String[]{"fodg", "drawing"})) {
            Path flat = tempDir.resolve("flat." + format[0]);
            Files.writeString(flat, "<office:document " + NAMESPACES
                    + "><office:body><office:" + format[1] + "><text:p>flat document</text:p>"
                    + "</office:" + format[1] + "></office:body></office:document>");
            assertTrue(new DocReader(flat.toFile()).read().contains("flat document"), format[0]);
        }

        Path formula = tempDir.resolve("formula.odf");
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(formula))) {
            put(zip, "content.xml", """
                    <?xml version="1.0"?>
                    <!DOCTYPE math:math SYSTEM "http://example.invalid/math.dtd">
                    <math:math xmlns:math="http://www.w3.org/1998/Math/MathML">
                      <math:semantics><math:mi>x</math:mi>
                        <math:annotation math:encoding="StarMath 5.0">alpha + beta</math:annotation>
                      </math:semantics>
                    </math:math>
                    """);
        }
        assertEquals("alpha + beta", new DocReader(formula.toFile()).read().trim());
        assertEquals(5, Lucs.indexFolder(tempDir).created());
        assertEquals(1, Lucs.searchFolder(tempDir, "alpha").size());
    }

    @Test
    void shouldExtractFormulaTokensWhenThereIsNoAnnotation() throws Exception {
        Path formula = tempDir.resolve("formula.sxm");
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(formula))) {
            put(zip, "content.xml", """
                    <math:math xmlns:math="http://www.w3.org/1998/Math/MathML">
                      <math:mi>x</math:mi><math:mo>+</math:mo><math:mn>2</math:mn>
                    </math:math>
                    """);
        }
        assertEquals("x + 2", new DocReader(formula.toFile()).read().trim());
    }

    @Test
    void shouldNotTruncateLargeDocumentText() throws Exception {
        createPackage("long.odt", "text", "<text:p>" + "word ".repeat(21_000) + "lastword</text:p>");
        assertTrue(new DocReader(tempDir.resolve("long.odt").toFile()).read().contains("lastword"));
    }

    @Test
    void shouldReportInvalidAndEncryptedPackages() throws Exception {
        Path invalid = tempDir.resolve("invalid.odt");
        Files.writeString(invalid, "not a zip file");
        assertThrows(IOException.class, () -> new DocReader(invalid.toFile()).read());

        Path incorrect = tempDir.resolve("incorrect.odt");
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(incorrect))) {
            put(zip, "content.xml", "<document/>");
        }
        assertThrows(IOException.class, () -> new DocReader(incorrect.toFile()).read());

        Path encrypted = tempDir.resolve("encrypted.odt");
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(encrypted))) {
            put(zip, "content.xml", "<document/>");
            put(zip, "META-INF/manifest.xml", """
                    <manifest:manifest xmlns:manifest="urn:oasis:names:tc:opendocument:xmlns:manifest:1.0">
                      <manifest:file-entry><manifest:encryption-data/></manifest:file-entry>
                    </manifest:manifest>
                    """);
        }
        assertThrows(EncryptedDocumentException.class, () -> new DocReader(encrypted.toFile()).read());
    }

    private void createPackage(String name, String type, String body) throws IOException {
        Path path = tempDir.resolve(name);
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(path))) {
            put(zip, "mimetype", "application/vnd.oasis.opendocument." + type);
            put(zip, "content.xml", "<office:document-content " + NAMESPACES
                    + "><office:body><office:" + type + ">" + body
                    + "</office:" + type + "></office:body></office:document-content>");
            put(zip, "meta.xml", """
                    <office:document-meta
                      xmlns:office="urn:oasis:names:tc:opendocument:xmlns:office:1.0"
                      xmlns:meta="urn:oasis:names:tc:opendocument:xmlns:meta:1.0"
                      xmlns:dc="http://purl.org/dc/elements/1.1/">
                      <office:meta><dc:title>Example title</dc:title>
                        <meta:initial-creator>Example author</meta:initial-creator>
                        <meta:creation-date>2020-01-02T03:04:05Z</meta:creation-date>
                        <meta:document-statistic meta:page-count="2"/>
                      </office:meta>
                    </office:document-meta>
                    """);
        }
    }

    private void put(ZipOutputStream zip, String name, String content) throws IOException {
        zip.putNextEntry(new ZipEntry(name));
        zip.write(content.getBytes(StandardCharsets.UTF_8));
        zip.closeEntry();
    }
}
