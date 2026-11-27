package br.com.pointel.lucs;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.Deque;
import java.util.List;
import java.util.Set;
import java.util.zip.ZipFile;
import javax.xml.namespace.QName;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamReader;
import org.apache.tika.io.TikaInputStream;
import org.apache.tika.metadata.Metadata;
import org.apache.tika.metadata.Office;
import org.apache.tika.metadata.TikaCoreProperties;
import org.apache.tika.parser.ParseContext;
import org.apache.tika.parser.Parser;
import org.apache.tika.parser.odf.FlatOpenDocumentParser;
import org.apache.tika.parser.odf.OpenDocumentParser;
import org.apache.tika.sax.BodyContentHandler;

/**
 * Extracts text and metadata from OpenDocument and legacy OpenOffice files.
 * Packaged files are read with Apache Tika; flat OpenDocument XML is also supported.
 * Supported extensions are listed by {@link DocReaderODFUtils}.
 */
public class DocReaderODF {
    private static final Set<String> MATH_TOKENS = Set.of("mi", "mn", "mo", "mtext", "ms");
    private static final String MATH_NS = "http://www.w3.org/1998/Math/MathML";
    private static final String OFFICE_NS = "urn:oasis:names:tc:opendocument:xmlns:office:1.0";
    private static final String LEGACY_OFFICE_NS = "http://openoffice.org/2000/office";

    private final File file;

    /** Checks whether the file has a supported OpenDocument or OpenOffice extension. */
    public static boolean canRead(File file) {
        return DocReaderODFUtils.isODFFile(file);
    }

    /** Creates a reader for an OpenDocument or OpenOffice file. */
    public DocReaderODF(File file) {
        this.file = file;
    }

    private record Parsed(String text, Metadata metadata) {}

    private Parsed parse() throws Exception {
        String extension = DocReaderODFUtils.extension(file.getName());
        if (!DocReaderODFUtils.isODFFile(file)) {
            throw new IOException("Unsupported OpenDocument extension: " + file);
        }
        boolean flat = DocReaderODFUtils.isFlat(extension);
        if (!flat) {
            try (ZipFile zip = new ZipFile(file)) {
                if (zip.getEntry("content.xml") == null) {
                    throw new IOException("OpenDocument package has no content.xml: " + file);
                }
            }
        }
        Metadata metadata = new Metadata();
        BodyContentHandler handler = new BodyContentHandler(-1);
        Parser parser = flat ? new FlatOpenDocumentParser() : new OpenDocumentParser();
        try (TikaInputStream input = TikaInputStream.get(file.toPath())) {
            parser.parse(input, handler, metadata, new ParseContext());
        }
        if (flat) {
            try (InputStream input = Files.newInputStream(file.toPath())) {
                validateRoot(input, true, false);
            }
        } else {
            try (ZipFile zip = new ZipFile(file); InputStream input = zip.getInputStream(zip.getEntry("content.xml"))) {
                validateRoot(input, false, DocReaderODFUtils.isFormula(extension));
            }
        }
        String text = handler.toString();
        if (DocReaderODFUtils.isFormula(extension)) {
            String formula = readFormula();
            if (!formula.isBlank()) {
                text = text.isBlank() ? formula : text + " " + formula;
            }
        }
        return new Parsed(DocReaderUtils.normalizeWhitespace(text), metadata);
    }

    private static XMLInputFactory xmlFactory() {
        XMLInputFactory factory = XMLInputFactory.newFactory();
        factory.setProperty(XMLInputFactory.SUPPORT_DTD, false);
        factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
        return factory;
    }

    private void validateRoot(InputStream input, boolean flat, boolean formula) throws Exception {
        XMLStreamReader reader = xmlFactory().createXMLStreamReader(input);
        try {
            while (reader.hasNext()) {
                if (reader.next() == XMLStreamConstants.START_ELEMENT) {
                    String namespace = reader.getNamespaceURI();
                    String name = reader.getLocalName();
                    if (((OFFICE_NS.equals(namespace) || LEGACY_OFFICE_NS.equals(namespace))
                            && name.equals(flat ? "document" : "document-content"))
                            || (formula && MATH_NS.equals(namespace) && name.equals("math"))) {
                        return;
                    }
                    break;
                }
            }
            throw new IOException("Invalid OpenDocument content: " + file);
        } finally {
            reader.close();
        }
    }

    private String readFormula() throws Exception {
        try (ZipFile zip = new ZipFile(file); InputStream input = zip.getInputStream(zip.getEntry("content.xml"))) {
            XMLStreamReader reader = xmlFactory().createXMLStreamReader(input);
            try {
                StringBuilder annotation = new StringBuilder();
                StringBuilder tokens = new StringBuilder();
                boolean inAnnotation = false;
                boolean inToken = false;
                while (reader.hasNext()) {
                    int event = reader.next();
                    if (event == XMLStreamConstants.START_ELEMENT
                            && MATH_NS.equals(reader.getNamespaceURI())) {
                        String name = reader.getLocalName();
                        inAnnotation = name.equals("annotation");
                        inToken = MATH_TOKENS.contains(name);
                        if (inToken && tokens.length() > 0) {
                            tokens.append(' ');
                        }
                    } else if (event == XMLStreamConstants.CHARACTERS || event == XMLStreamConstants.CDATA) {
                        if (inAnnotation) {
                            annotation.append(reader.getText());
                        } else if (inToken) {
                            tokens.append(reader.getText());
                        }
                    } else if (event == XMLStreamConstants.END_ELEMENT
                            && MATH_NS.equals(reader.getNamespaceURI())) {
                        if (reader.getLocalName().equals("annotation")) {
                            inAnnotation = false;
                        } else if (MATH_TOKENS.contains(reader.getLocalName())) {
                            inToken = false;
                        }
                    }
                }
                return annotation.toString().isBlank() ? tokens.toString() : annotation.toString();
            } finally {
                reader.close();
            }
        }
    }

    /** Returns extracted text with whitespace sequences normalized to a single space. */
    public String read() throws Exception {
        return parse().text();
    }

    /** Returns the normalized text as a single line. */
    public List<String> readLines() throws Exception {
        return read().lines().toList();
    }

    /** Returns at most the requested number of leading characters. */
    public String readPreview(int length) throws Exception {
        return DocReaderUtils.preview(read(), length);
    }

    /** Returns the sheet, slide or drawing-page count, or the document's recorded page count. */
    public Integer countPages() throws Exception {
        Parsed parsed = parse();
        String extension = DocReaderODFUtils.extension(file.getName());
        if (DocReaderODFUtils.isSpreadsheet(extension)
                || DocReaderODFUtils.isPresentation(extension)
                || DocReaderODFUtils.isDrawing(extension)) {
            if (DocReaderODFUtils.isFlat(extension)) {
                try (InputStream input = Files.newInputStream(file.toPath())) {
                    return countContainers(input, extension);
                }
            }
            try (ZipFile zip = new ZipFile(file); InputStream input = zip.getInputStream(zip.getEntry("content.xml"))) {
                return countContainers(input, extension);
            }
        }
        String count = parsed.metadata().get(Office.PAGE_COUNT);
        if (count == null) {
            return 1;
        }
        try {
            return Integer.valueOf(count);
        } catch (NumberFormatException e) {
            throw new IOException("Invalid OpenDocument page count: " + count, e);
        }
    }

    private int countContainers(InputStream input, String extension) throws Exception {
        boolean spreadsheet = DocReaderODFUtils.isSpreadsheet(extension);
        String container = spreadsheet ? "spreadsheet"
                : DocReaderODFUtils.isPresentation(extension) ? "presentation" : "drawing";
        String element = spreadsheet ? "table" : "page";
        String namespace = spreadsheet ? "urn:oasis:names:tc:opendocument:xmlns:table:1.0"
                : "urn:oasis:names:tc:opendocument:xmlns:drawing:1.0";
        String legacyNamespace = spreadsheet ? "http://openoffice.org/2000/table"
                : "http://openoffice.org/2000/drawing";
        Deque<QName> parents = new ArrayDeque<>();
        XMLStreamReader reader = xmlFactory().createXMLStreamReader(input);
        int count = 0;
        try {
            while (reader.hasNext()) {
                int event = reader.next();
                if (event == XMLStreamConstants.START_ELEMENT) {
                    QName current = reader.getName();
                    QName parent = parents.peek();
                    if (parent != null && current.getLocalPart().equals(element)
                            && (current.getNamespaceURI().equals(namespace)
                                    || current.getNamespaceURI().equals(legacyNamespace))
                            && ((parent.getNamespaceURI().equals(OFFICE_NS)
                                    && parent.getLocalPart().equals(container))
                                    || (parent.getNamespaceURI().equals(LEGACY_OFFICE_NS)
                                            && parent.getLocalPart().equals("body")))) {
                        count++;
                    }
                    parents.push(current);
                } else if (event == XMLStreamConstants.END_ELEMENT) {
                    parents.pop();
                }
            }
            return count;
        } finally {
            reader.close();
        }
    }

    /** Returns the number of whitespace-separated words in the extracted text. */
    public int getWordCount() throws Exception {
        return DocReaderUtils.wordCount(read());
    }

    /** Returns the number of UTF-16 code units in the extracted text. */
    public int getCharCount() throws Exception {
        return read().length();
    }

    /** Returns the document author, or null if unavailable. */
    public String getAuthor() throws Exception {
        return parse().metadata().get(TikaCoreProperties.CREATOR);
    }

    /** Returns the document title, or null if unavailable. */
    public String getTitle() throws Exception {
        return parse().metadata().get(TikaCoreProperties.TITLE);
    }

    /** Returns the creation date from metadata, or the file-system creation time. */
    public Date getCreationDate() throws Exception {
        Metadata metadata = parse().metadata();
        Date date = metadata.getDate(TikaCoreProperties.CREATED);
        if (date != null) {
            return date;
        }
        if (metadata.get(TikaCoreProperties.CREATED) != null) {
            throw new IOException("Invalid OpenDocument creation date: " + metadata.get(TikaCoreProperties.CREATED));
        }
        return new Date(Files.readAttributes(file.toPath(), BasicFileAttributes.class).creationTime().toMillis());
    }
}
