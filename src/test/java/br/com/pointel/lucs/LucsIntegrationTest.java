package br.com.pointel.lucs;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermission;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

class LucsIntegrationTest {

    @TempDir
    Path tempDir;

    @Test
    void shouldCreateHiddenIndexDirectory() throws Exception {
        Files.writeString(tempDir.resolve("document.txt"), "searchable content");

        Lucs.indexFolder(tempDir);

        assertTrue(Files.isHidden(tempDir.resolve(Lucs.INDEX_DIR_NAME)));
        assertEquals(1, Lucs.searchFolder(tempDir, "searchable").size());
    }

    @Test
    void shouldSaveTimestampedLogForEachIndexingRun() throws Exception {
        Files.writeString(tempDir.resolve("document.txt"), "searchable content");

        Lucs.indexFolder(tempDir);
        Lucs.indexFolder(tempDir);

        Path indexDir = tempDir.resolve(Lucs.INDEX_DIR_NAME);
        List<Path> logs;
        try (var files = Files.list(indexDir)) {
            logs = files.filter(path -> path.getFileName().toString().startsWith(Lucs.INDEX_LOG_PREFIX))
                    .filter(path -> path.getFileName().toString().endsWith(".log"))
                    .toList();
        }

        assertEquals(2, logs.size());
        assertTrue(logs.stream().allMatch(path -> path.getFileName().toString()
                .matches("indexing-\\d{8}-\\d{6}-\\d{3}(?:-\\d+)?\\.log")));
        StringBuilder allLogs = new StringBuilder();
        int finishedRuns = 0;
        for (Path log : logs) {
            String contents = Files.readString(log);
            allLogs.append(contents);
            if (contents.contains("FINISHED IndexStats")) {
                finishedRuns++;
            }
        }
        assertTrue(allLogs.toString().contains("CREATED document.txt"));
        assertTrue(allLogs.toString().contains("UNCHANGED document.txt"));
        assertEquals(2, finishedRuns);
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    void shouldHideExistingIndexDirectoryWhenReindexing() throws Exception {
        Files.writeString(tempDir.resolve("document.txt"), "searchable content");
        Lucs.indexFolder(tempDir);
        Path indexDir = tempDir.resolve(Lucs.INDEX_DIR_NAME);
        Files.setAttribute(indexDir, "dos:hidden", false);
        assertFalse(Files.isHidden(indexDir));

        Lucs.indexFolder(tempDir);

        assertTrue(Files.isHidden(indexDir));
        assertEquals(1, Lucs.searchFolder(tempDir, "searchable").size());
    }

    @Test
    void shouldExtractMultipleDocumentsInParallel() throws Exception {
        assumeTrue(Runtime.getRuntime().availableProcessors() >= 2);
        Files.writeString(tempDir.resolve("first.txt"), "parallelcontent");
        Files.writeString(tempDir.resolve("second.txt"), "parallelcontent");
        CountDownLatch started = new CountDownLatch(2);

        Lucs.IndexStats stats = Lucs.indexFolder(tempDir, null, file -> {
            started.countDown();
            if (!started.await(10, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Document extraction did not run in parallel");
            }
            return Files.readString(file.toPath());
        });

        assertEquals(new Lucs.IndexStats(2, 0, 0, 0), stats);
        assertEquals(2, Lucs.searchFolder(tempDir, "parallelcontent").size());
    }

    @Test
    void shouldProcessFilesDuringScanningAndPreserveUnvisitedEntriesOnCancellation() throws Exception {
        Path oldFile = tempDir.resolve("old.txt");
        Files.writeString(oldFile, "previouscontent");
        Lucs.indexFolder(tempDir);
        Files.delete(oldFile);
        Files.writeString(tempDir.resolve("first.txt"), "newcontent");
        Files.writeString(tempDir.resolve("second.txt"), "newcontent");

        Thread scanningThread = Thread.currentThread();
        AtomicInteger visited = new AtomicInteger();
        CountDownLatch processed = new CountDownLatch(1);
        AtomicBoolean cancelled = new AtomicBoolean();
        Lucs.IndexObserver observer = new Lucs.IndexObserver() {
            @Override
            public boolean isCancelled() {
                if (Thread.currentThread() == scanningThread && visited.incrementAndGet() == 2) {
                    try {
                        if (!processed.await(10, TimeUnit.SECONDS)) {
                            throw new IllegalStateException("Processing did not start during scanning");
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException("Interrupted while waiting for indexing", e);
                    }
                    return true;
                }
                return false;
            }

            @Override
            public void onFile(String relativePath, Lucs.IndexAction action) {
                if (action == Lucs.IndexAction.CREATED) {
                    processed.countDown();
                }
            }

            @Override
            public void onCancel(Lucs.IndexStats stats) {
                cancelled.set(true);
            }
        };

        Lucs.IndexStats stats = Lucs.indexFolder(tempDir, observer);

        assertTrue(cancelled.get());
        assertEquals(new Lucs.IndexStats(1, 0, 0, 0), stats);
        assertEquals(1, Lucs.searchFolder(tempDir, "newcontent").size());
        assertEquals(1, Lucs.searchFolder(tempDir, "previouscontent").size());
    }

    @Test
    void shouldIndexAndSearchAcrossMultipleFileFormatsAndSubdirectories() throws Exception {
        Path subDir = Files.createDirectories(tempDir.resolve("subfolder"));

        Files.writeString(tempDir.resolve("architecture.txt"),
                "Apache Lucene uses the BM25 algorithm for text search ranking.");
        Files.writeString(subDir.resolve("database.md"),
                "The embedded H2 Database integrates full-text search with FTL_INIT.");
        Files.write(tempDir.resolve("ignorado.bin"), new byte[]{0, 1, 2, 3});

        createSamplePdf(tempDir.resolve("manual.pdf").toFile(),
                "Technical manual about inverted indexes and Finite State Transducers.");
        createSampleDocx(subDir.resolve("relatorio.docx").toFile(),
                "Executive performance report about MemorySegment in Java 21.");

        Lucs.IndexStats stats = Lucs.indexFolder(tempDir);
        assertEquals(4, stats.created());
        assertEquals(0, stats.modified());
        assertEquals(0, stats.deleted());
        assertEquals(0, stats.unchanged());

        Path dbFile = tempDir.resolve(Lucs.INDEX_DIR_NAME).resolve(Lucs.DB_FILE_NAME);
        assertTrue(Files.exists(dbFile), "The H2 database file should be saved in the folder itself");

        List<Lucs.SearchResult> bm25Results = Lucs.searchFolder(tempDir, "BM25");
        assertEquals(1, bm25Results.size());
        assertEquals("architecture.txt", bm25Results.get(0).relativePath());

        List<Lucs.SearchResult> pdfResults = Lucs.searchFolder(tempDir, "Transducers");
        assertEquals(1, pdfResults.size());
        assertEquals("manual.pdf", pdfResults.get(0).relativePath());

        List<Lucs.SearchResult> docxResults = Lucs.searchFolder(tempDir, "MemorySegment", "Java");
        assertEquals(1, docxResults.size());
        assertEquals("subfolder/relatorio.docx", docxResults.get(0).relativePath());

        List<Lucs.SearchResult> orResults = Lucs.searchFolder(tempDir, "BM25", "OR", "FTL_INIT");
        assertEquals(2, orResults.size());
    }

    @Test
    void shouldIndexOnlyExtractedHtmlText() throws Exception {
        Files.writeString(tempDir.resolve("page.html"), """
                <html><head><style>.styletoken { color: red }</style></head><body>
                <p data-marker="attributetoken">visibleword caf&eacute;</p>
                <!-- commenttoken --><script>const scripttoken = 1;</script>
                </body></html>
                """);

        Lucs.indexFolder(tempDir);

        assertEquals(1, Lucs.searchFolder(tempDir, "visibleword").size());
        assertEquals(1, Lucs.searchFolder(tempDir, "café").size());
        for (String token : List.of("styletoken", "attributetoken", "commenttoken", "scripttoken")) {
            assertTrue(Lucs.searchFolder(tempDir, token).isEmpty(), token);
        }
    }

    @Test
    void shouldStoreNormalizedExtractedTextInTheIndex() throws Exception {
        Files.writeString(tempDir.resolve("spaces.txt"), " first\n\t  second\r\nthird ");
        Lucs.indexFolder(tempDir);

        try (var connection = DriverManager.getConnection(Lucs.getJdbcUrl(tempDir));
             var statement = connection.createStatement();
             var result = statement.executeQuery("SELECT CONTENT FROM DOCUMENTS WHERE FILE_PATH = 'spaces.txt'")) {
            assertTrue(result.next());
            assertEquals(" first second third ", result.getString(1));
        }
        assertEquals(1, Lucs.searchFolder(tempDir, "second").size());
    }

    @Test
    void shouldContinueIndexingWhenOneOfficeFileIsEmpty() throws Exception {
        Files.writeString(tempDir.resolve("first.txt"), "A searchable valid document.");
        Files.writeString(tempDir.resolve("second.txt"), "Another searchable valid document.");
        Files.createFile(tempDir.resolve("empty.docx"));
        List<String> errors = new CopyOnWriteArrayList<>();
        Lucs.IndexObserver observer = new Lucs.IndexObserver() {
            @Override
            public void onError(String relativePath, Exception error) {
                errors.add(relativePath);
            }
        };

        Lucs.IndexStats stats = Lucs.indexFolder(tempDir, observer);

        assertEquals(new Lucs.IndexStats(2, 0, 0, 0), stats);
        assertEquals(List.of("empty.docx"), errors);
        assertEquals(2, Lucs.searchFolder(tempDir, "searchable").size());
    }

    @Test
    void shouldReturnSearchResultsInRankedPages() throws Exception {
        Files.writeString(tempDir.resolve("first.txt"), "ranking ranking ranking");
        Files.writeString(tempDir.resolve("second.txt"), "ranking ranking");
        Files.writeString(tempDir.resolve("third.txt"), "ranking");
        Lucs.indexFolder(tempDir);

        List<Lucs.SearchResult> allResults = Lucs.searchFolder(tempDir, "ranking");
        List<Lucs.SearchResult> firstPage = Lucs.searchFolderPage(tempDir, 0, 2, "ranking");
        List<Lucs.SearchResult> secondPage = Lucs.searchFolderPage(tempDir, 2, 2, "ranking");

        assertEquals(2, firstPage.size());
        assertEquals(1, secondPage.size());
        assertEquals(allResults, java.util.stream.Stream.concat(
                firstPage.stream(), secondPage.stream()).toList());
        assertTrue(Lucs.searchFolderPage(tempDir, 3, 2, "ranking").isEmpty());
    }

    @Test
    void shouldApplySearchAliasesAndUsePathsToBreakScoreTies() throws Exception {
        Files.writeString(tempDir.resolve("a.txt"), "sharedtiebreak alpha rock & roll");
        Files.writeString(tempDir.resolve("b.txt"), "sharedtiebreak alpha rock & roll");
        Files.writeString(tempDir.resolve("c.txt"), "beta only");
        Files.writeString(tempDir.resolve("d.txt"), "rock plus roll");
        Lucs.indexFolder(tempDir);

        List<Lucs.SearchResult> tiedResults = Lucs.searchFolder(tempDir, "sharedtiebreak");
        assertEquals(List.of("a.txt", "b.txt"),
                tiedResults.stream().map(Lucs.SearchResult::relativePath).toList());

        List<Lucs.SearchResult> aliasResults = Lucs.searchFolder(tempDir, "alpha || beta");
        assertEquals(3, aliasResults.size());

        List<Lucs.SearchResult> phraseResults = Lucs.searchFolder(tempDir, "\"rock & roll\"");
        assertEquals(List.of("a.txt", "b.txt"),
                phraseResults.stream().map(Lucs.SearchResult::relativePath).toList());
    }

    @Test
    void shouldSearchComplexLuceneQueriesAcrossIndexedFields() throws Exception {
        Files.writeString(tempDir.resolve("report-one.txt"), "red fox quick lucene apple shared");
        Files.writeString(tempDir.resolve("report-two.txt"), "red quick fox lucent banana shared");
        Files.writeString(tempDir.resolve("notes.txt"), "red fox hidden carrot shared");
        Files.writeString(tempDir.resolve("other.txt"), "blue fox delta shared");
        Lucs.indexFolder(tempDir);

        assertEquals(List.of("report-one.txt", "report-two.txt"), Lucs.searchFolder(
                tempDir, Lucs.splitSearchText("(red AND fox) AND NOT hidden")).stream()
                .map(Lucs.SearchResult::relativePath).sorted().toList());
        assertEquals(List.of("notes.txt", "report-one.txt"), Lucs.searchFolder(
                tempDir, "CONTENT:\"red fox\"").stream().map(Lucs.SearchResult::relativePath).sorted().toList());
        assertEquals(3, Lucs.searchFolder(tempDir, "CONTENT:\"red fox\"~1").size());
        assertEquals(2, Lucs.searchFolder(tempDir, "CONTENT:lucen*").size());
        assertEquals(2, Lucs.searchFolder(tempDir, "CONTENT:lucene~1").size());
        assertEquals(2, Lucs.searchFolder(tempDir, "CONTENT:[apple TO banana]").size());
        assertEquals("report-one.txt", Lucs.searchFolder(tempDir, "lucene^2 OR lucent").get(0).relativePath());
        String query = "FILE_NAME:report* AND CONTENT:fox";
        assertEquals(2, Lucs.searchFolder(tempDir, query).size());
        assertEquals(1, Lucs.searchFolderPage(tempDir, 1, 1, query).size());
        assertThrows(SQLException.class, () -> Lucs.searchFolder(tempDir, "(red AND"));
    }

    @Test
    void shouldCombineAQuotedBooleanWordWithOtherSearchTerms() throws Exception {
        Files.writeString(tempDir.resolve("matching.txt"), "rock or roll music");
        Files.writeString(tempDir.resolve("phrase-only.txt"), "rock or roll");
        Lucs.indexFolder(tempDir);

        assertEquals(List.of("matching.txt"), Lucs.searchFolder(
                tempDir, Lucs.splitSearchText("\"rock OR roll\" music")).stream()
                .map(Lucs.SearchResult::relativePath).toList());
    }

    @Test
    void shouldReindexSameSizeFilesWhenTheirModificationTimeChanges() throws Exception {
        Path document = tempDir.resolve("changing.txt");
        Files.writeString(document, "oldtoken stable");
        Lucs.indexFolder(tempDir);

        long changedTime = Files.getLastModifiedTime(document).toMillis() + 60_000;
        Files.writeString(document, "newtoken stable");
        Files.setLastModifiedTime(document, FileTime.fromMillis(changedTime));

        Lucs.IndexStats stats = Lucs.indexFolder(tempDir);

        assertEquals(new Lucs.IndexStats(0, 1, 0, 0), stats);
        assertTrue(Lucs.searchFolder(tempDir, "oldtoken").isEmpty());
        assertEquals(List.of("changing.txt"), Lucs.searchFolder(tempDir, "newtoken").stream()
                .map(Lucs.SearchResult::relativePath).toList());
    }

    @Test
    void shouldReturnMoreThanOneHundredResultsAcrossPages() throws Exception {
        for (int i = 0; i < 130; i++) {
            Files.writeString(tempDir.resolve("doc" + i + ".txt"), "manyhits");
        }
        Lucs.indexFolder(tempDir);

        assertEquals(130, Lucs.searchFolder(tempDir, "manyhits").size());
        assertEquals(30, Lucs.searchFolderPage(tempDir, 100, 50, "manyhits").size());
    }

    @Test
    void shouldReportIndexLifecycleAndExcludeTheIndexDirectory() throws Exception {
        Path document = tempDir.resolve("visible.txt");
        Files.writeString(document, "A searchable lifecycle document.");
        Path hiddenDocument = Files.createDirectories(tempDir.resolve(Lucs.INDEX_DIR_NAME))
                .resolve("hidden.txt");
        Files.writeString(hiddenDocument, "This hiddenindexword must not be indexed.");
        Path nestedIndex = Files.createDirectories(tempDir.resolve("subfolder").resolve(Lucs.INDEX_DIR_NAME));
        Files.writeString(nestedIndex.resolve("hidden.txt"), "This nestedindexword must not be indexed.");

        List<Path> startedFolders = new CopyOnWriteArrayList<>();
        List<String> indexedFiles = new CopyOnWriteArrayList<>();
        List<Lucs.IndexAction> actions = new CopyOnWriteArrayList<>();
        List<Lucs.IndexStats> finishedStats = new CopyOnWriteArrayList<>();
        List<String> errors = new CopyOnWriteArrayList<>();
        Lucs.IndexObserver observer = new Lucs.IndexObserver() {
            @Override
            public void onStart(Path folder) {
                startedFolders.add(folder);
            }

            @Override
            public void onFile(String relativePath, Lucs.IndexAction action) {
                indexedFiles.add(relativePath);
                actions.add(action);
            }

            @Override
            public void onError(String relativePath, Exception error) {
                errors.add(relativePath);
            }

            @Override
            public void onFinish(Lucs.IndexStats stats) {
                finishedStats.add(stats);
            }
        };

        Lucs.IndexStats stats = Lucs.indexFolder(tempDir, observer);

        assertEquals(new Lucs.IndexStats(1, 0, 0, 0), stats);
        assertEquals(List.of(tempDir.toAbsolutePath().normalize()), startedFolders);
        assertEquals(List.of("visible.txt"), indexedFiles);
        assertEquals(List.of(Lucs.IndexAction.CREATED), actions);
        assertEquals(List.of(stats), finishedStats);
        assertTrue(errors.isEmpty());
        assertEquals(1, Lucs.searchFolder(tempDir, "lifecycle").size());
        assertTrue(Lucs.searchFolder(tempDir, "hiddenindexword").isEmpty());
        assertTrue(Lucs.searchFolder(tempDir, "nestedindexword").isEmpty());
    }

    @Test
    void shouldPreserveTheExistingIndexWhenIndexingIsCancelled() throws Exception {
        Path originalDocument = tempDir.resolve("original.txt");
        Files.writeString(originalDocument, "previouslyindexedword remains in the index.");
        Lucs.indexFolder(tempDir);

        Files.delete(originalDocument);
        Files.writeString(tempDir.resolve("new.txt"), "newlycreatedword must wait for indexing.");

        List<Lucs.IndexStats> cancelledStats = new CopyOnWriteArrayList<>();
        List<Lucs.IndexStats> finishedStats = new CopyOnWriteArrayList<>();
        Lucs.IndexObserver observer = new Lucs.IndexObserver() {
            @Override
            public boolean isCancelled() {
                return true;
            }

            @Override
            public void onCancel(Lucs.IndexStats stats) {
                cancelledStats.add(stats);
            }

            @Override
            public void onFinish(Lucs.IndexStats stats) {
                finishedStats.add(stats);
            }
        };

        Lucs.IndexStats stats = Lucs.indexFolder(tempDir, observer);

        assertEquals(new Lucs.IndexStats(0, 0, 0, 0), stats);
        assertEquals(List.of(stats), cancelledStats);
        assertTrue(finishedStats.isEmpty());
        List<Lucs.SearchResult> priorResults = Lucs.searchFolder(tempDir, "previouslyindexedword");
        assertEquals(1, priorResults.size());
        assertFalse(Files.exists(priorResults.get(0).file()));
        assertTrue(Lucs.searchFolder(tempDir, "newlycreatedword").isEmpty());
    }

    @Test
    void shouldUpdateIndexWhenFilesAreCreatedModifiedOrDeleted() throws Exception {
        Path doc1 = tempDir.resolve("doc1.txt");
        Path doc2 = tempDir.resolve("doc2.txt");
        Path doc3 = tempDir.resolve("doc3.txt");

        Files.writeString(doc1, "Original content about native search algorithms.");
        Files.writeString(doc2, "Document that will remain unchanged during the test.");
        Files.writeString(doc3, "Temporary document containing the word ephemeral.");

        // 1. Initial indexing
        Lucs.IndexStats initialStats = Lucs.indexFolder(tempDir);
        assertEquals(3, initialStats.created());
        assertEquals(0, initialStats.modified());
        assertEquals(0, initialStats.deleted());
        assertEquals(0, initialStats.unchanged());

        assertEquals(1, Lucs.searchFolder(tempDir, "ephemeral").size());
        assertEquals(1, Lucs.searchFolder(tempDir, "native").size());

        // 2. Reindexing without any file changes
        Lucs.IndexStats unchangedStats = Lucs.indexFolder(tempDir);
        assertEquals(0, unchangedStats.created());
        assertEquals(0, unchangedStats.modified());
        assertEquals(0, unchangedStats.deleted());
        assertEquals(3, unchangedStats.unchanged());

        // 3. Create doc4, modify doc1, and delete doc3
        Path doc4 = tempDir.resolve("doc4.txt");
        Files.writeString(doc4, "New file added with the term encryption.");

        Files.writeString(doc1, "Updated content about distributed indexing engines.");
        Files.setLastModifiedTime(doc1, FileTime.fromMillis(System.currentTimeMillis() + 5000));

        Files.delete(doc3);

        Lucs.IndexStats updatedStats = Lucs.indexFolder(tempDir);
        assertEquals(1, updatedStats.created(), "Should detect 1 created file (doc4.txt)");
        assertEquals(1, updatedStats.modified(), "Should detect 1 modified file (doc1.txt)");
        assertEquals(1, updatedStats.deleted(), "Should detect 1 deleted file (doc3.txt)");
        assertEquals(1, updatedStats.unchanged(), "Should keep 1 unchanged file (doc2.txt)");

        // Verify that the created file can be found
        List<Lucs.SearchResult> createdSearch = Lucs.searchFolder(tempDir, "encryption");
        assertEquals(1, createdSearch.size());
        assertEquals("doc4.txt", createdSearch.get(0).relativePath());

        // Verify that the modified file matches its new content, not the old content
        List<Lucs.SearchResult> modifiedNewTerm = Lucs.searchFolder(tempDir, "distributed");
        assertEquals(1, modifiedNewTerm.size());
        assertEquals("doc1.txt", modifiedNewTerm.get(0).relativePath());
        assertTrue(Lucs.searchFolder(tempDir, "native").isEmpty(),
                "The old term from the modified file should no longer return the document");

        // Verify that the deleted file no longer appears in search results
        assertTrue(Lucs.searchFolder(tempDir, "ephemeral").isEmpty(),
                "The deleted file should no longer appear in search results");
    }

    @Test
    void shouldExtractOnlyNewAndModifiedFilesOnSubsequentRuns() throws Exception {
        Path docA = tempDir.resolve("a.txt");
        Path docB = tempDir.resolve("b.txt");
        Files.writeString(docA, "initial alpha content");
        Files.writeString(docB, "stable beta content");
        FileTime pastTime = FileTime.fromMillis(System.currentTimeMillis() - 60_000);
        Files.setLastModifiedTime(docA, pastTime);
        Files.setLastModifiedTime(docB, pastTime);

        List<String> extracted = new CopyOnWriteArrayList<>();
        Lucs.TextExtractor trackingExtractor = file -> {
            extracted.add(file.getName());
            return new DocReader(file).read();
        };

        assertEquals(new Lucs.IndexStats(2, 0, 0, 0), Lucs.indexFolder(tempDir, null, trackingExtractor));
        assertEquals(Set.of("a.txt", "b.txt"), Set.copyOf(extracted));

        extracted.clear();
        assertEquals(new Lucs.IndexStats(0, 0, 0, 2), Lucs.indexFolder(tempDir, null, trackingExtractor));
        assertTrue(extracted.isEmpty(), "Unchanged files must not be re-extracted");

        Files.writeString(docA, "updated gamma content");
        Files.setLastModifiedTime(docA, FileTime.fromMillis(System.currentTimeMillis() - 10_000));
        Path docC = tempDir.resolve("c.txt");
        Files.writeString(docC, "brand new delta content");
        Files.setLastModifiedTime(docC, FileTime.fromMillis(System.currentTimeMillis() - 10_000));

        assertEquals(new Lucs.IndexStats(1, 1, 0, 1), Lucs.indexFolder(tempDir, null, trackingExtractor));
        assertEquals(Set.of("a.txt", "c.txt"), Set.copyOf(extracted));
        assertTrue(Lucs.searchFolder(tempDir, "alpha").isEmpty());
        assertEquals(List.of("a.txt"), Lucs.searchFolder(tempDir, "gamma").stream()
                .map(Lucs.SearchResult::relativePath).toList());
        assertEquals(List.of("b.txt"), Lucs.searchFolder(tempDir, "beta").stream()
                .map(Lucs.SearchResult::relativePath).toList());
        assertEquals(List.of("c.txt"), Lucs.searchFolder(tempDir, "delta").stream()
                .map(Lucs.SearchResult::relativePath).toList());
    }

    @Test
    void shouldReindexFileWhenOnlyTimestampChanges() throws Exception {
        Path doc = tempDir.resolve("touched.txt");
        Files.writeString(doc, "unchanged unique content");
        long initialMillis = System.currentTimeMillis() - 60_000;
        Files.setLastModifiedTime(doc, FileTime.fromMillis(initialMillis));
        long actualInitialMillis = Files.getLastModifiedTime(doc).toMillis();

        List<String> extracted = new CopyOnWriteArrayList<>();
        Lucs.TextExtractor trackingExtractor = file -> {
            extracted.add(file.getName());
            return new DocReader(file).read();
        };

        assertEquals(new Lucs.IndexStats(1, 0, 0, 0), Lucs.indexFolder(tempDir, null, trackingExtractor));
        assertEquals(List.of("touched.txt"), extracted);

        long touchedMillis = actualInitialMillis + 30_000;
        Files.setLastModifiedTime(doc, FileTime.fromMillis(touchedMillis));
        long actualTouchedMillis = Files.getLastModifiedTime(doc).toMillis();

        extracted.clear();
        assertEquals(new Lucs.IndexStats(0, 1, 0, 0), Lucs.indexFolder(tempDir, null, trackingExtractor));
        assertEquals(List.of("touched.txt"), extracted);
        assertEquals(List.of("touched.txt"), Lucs.searchFolder(tempDir, "unique").stream()
                .map(Lucs.SearchResult::relativePath).toList());

        try (var conn = DriverManager.getConnection(Lucs.getJdbcUrl(tempDir));
             var stmt = conn.createStatement();
             var rs = stmt.executeQuery("""
                     SELECT D.LAST_MODIFIED, S.LAST_MODIFIED_MILLIS
                     FROM DOCUMENTS D
                     JOIN DOCUMENT_STATE S ON S.DOCUMENT_ID = D.ID
                     WHERE D.FILE_PATH = 'touched.txt'
                     """)) {
            assertTrue(rs.next());
            assertEquals(actualTouchedMillis, rs.getLong(1));
            assertEquals(actualTouchedMillis, rs.getLong(2));
        }

        extracted.clear();
        assertEquals(new Lucs.IndexStats(0, 0, 0, 1), Lucs.indexFolder(tempDir, null, trackingExtractor));
        assertTrue(extracted.isEmpty());
    }

    @Test
    void shouldSkipFileWhenSizeAndTimestampRemainUnchanged() throws Exception {
        Path doc = tempDir.resolve("racy.txt");
        Files.writeString(doc, "alpha123");
        FileTime originalTime = Files.getLastModifiedTime(doc);

        assertEquals(new Lucs.IndexStats(1, 0, 0, 0), Lucs.indexFolder(tempDir));
        assertEquals(1, Lucs.searchFolder(tempDir, "alpha123").size());

        Files.writeString(doc, "bravo456");
        Files.setLastModifiedTime(doc, originalTime);

        assertEquals(new Lucs.IndexStats(0, 0, 0, 1), Lucs.indexFolder(tempDir));
        assertEquals(1, Lucs.searchFolder(tempDir, "alpha123").size());
        assertTrue(Lucs.searchFolder(tempDir, "bravo456").isEmpty());
    }

    @Test
    void shouldReindexWhenOnlySizeChanges() throws Exception {
        Path doc = tempDir.resolve("resized.txt");
        Files.writeString(doc, "original");
        FileTime originalTime = Files.getLastModifiedTime(doc);
        assertEquals(new Lucs.IndexStats(1, 0, 0, 0), Lucs.indexFolder(tempDir));

        Files.writeString(doc, "replacement content");
        Files.setLastModifiedTime(doc, originalTime);
        assertEquals(new Lucs.IndexStats(0, 1, 0, 0), Lucs.indexFolder(tempDir));
        assertTrue(Lucs.searchFolder(tempDir, "original").isEmpty());
        assertEquals(1, Lucs.searchFolder(tempDir, "replacement").size());
    }

    @Test
    void shouldPreservePriorIndexWhenFileChangesDuringExtraction() throws Exception {
        Path doc = tempDir.resolve("changing.txt");
        Files.writeString(doc, "original");
        assertEquals(new Lucs.IndexStats(1, 0, 0, 0), Lucs.indexFolder(tempDir));
        Files.writeString(doc, "changed1 longer");
        List<String> failures = new CopyOnWriteArrayList<>();
        Lucs.IndexObserver observer = new Lucs.IndexObserver() {
            @Override
            public void onError(String relativePath, Exception error) {
                failures.add(relativePath);
            }
        };
        Lucs.IndexStats stats = Lucs.indexFolder(tempDir, observer, file -> {
            String text = Files.readString(file.toPath());
            Files.writeString(file.toPath(), "changed2 even longer");
            return text;
        });

        assertEquals(new Lucs.IndexStats(0, 0, 0, 0), stats);
        assertEquals(List.of("changing.txt"), failures);
        assertEquals(1, Lucs.searchFolder(tempDir, "original").size());
        assertTrue(Lucs.searchFolder(tempDir, "changed1").isEmpty());
        assertEquals(new Lucs.IndexStats(0, 1, 0, 0), Lucs.indexFolder(tempDir));
        assertEquals(1, Lucs.searchFolder(tempDir, "changed2").size());
    }

    @Test
    void shouldUpdateIndexesCreatedWithRequiredContentHashes() throws Exception {
        Path doc = tempDir.resolve("old-index.txt");
        Files.writeString(doc, "previous");
        Lucs.indexFolder(tempDir);
        try (var conn = DriverManager.getConnection(Lucs.getJdbcUrl(tempDir));
             var stmt = conn.createStatement()) {
            stmt.execute("UPDATE DOCUMENT_STATE SET CONTENT_HASH = 'oldhash'");
            stmt.execute("ALTER TABLE DOCUMENT_STATE ALTER COLUMN CONTENT_HASH SET NOT NULL");
        }

        assertEquals(new Lucs.IndexStats(0, 0, 0, 1), Lucs.indexFolder(tempDir));
        try (var conn = DriverManager.getConnection(Lucs.getJdbcUrl(tempDir));
             var stmt = conn.createStatement();
             var rs = stmt.executeQuery("SELECT CONTENT_HASH FROM DOCUMENT_STATE")) {
            assertTrue(rs.next());
            assertEquals("oldhash", rs.getString(1));
        }
        Files.writeString(doc, "updated");
        Files.writeString(tempDir.resolve("new.txt"), "newdocument");
        assertEquals(new Lucs.IndexStats(1, 1, 0, 0), Lucs.indexFolder(tempDir));
        assertEquals(1, Lucs.searchFolder(tempDir, "updated").size());
        assertEquals(1, Lucs.searchFolder(tempDir, "newdocument").size());
        try (var conn = DriverManager.getConnection(Lucs.getJdbcUrl(tempDir));
             var stmt = conn.createStatement();
             var rs = stmt.executeQuery("SELECT COUNT(*) FROM DOCUMENT_STATE WHERE CONTENT_HASH IS NULL")) {
            assertTrue(rs.next());
            assertEquals(2, rs.getInt(1));
        }
    }

    @Test
    void shouldDetectSubMillisecondModificationTimeChange() throws Exception {
        Path doc = tempDir.resolve("subms.txt");
        Files.writeString(doc, "oldvalue");
        FileTime firstTime = FileTime.from(Instant.ofEpochSecond(1_700_000_000L, 123_000_000));
        Files.setLastModifiedTime(doc, firstTime);
        FileTime recordedFirst = Files.getLastModifiedTime(doc);

        assertEquals(new Lucs.IndexStats(1, 0, 0, 0), Lucs.indexFolder(tempDir));

        Files.writeString(doc, "newvalue");
        FileTime secondTime = FileTime.from(Instant.ofEpochSecond(1_700_000_000L, 123_500_000));
        Files.setLastModifiedTime(doc, secondTime);
        FileTime recordedSecond = Files.getLastModifiedTime(doc);
        assumeTrue(recordedFirst.toMillis() == recordedSecond.toMillis()
                && recordedFirst.toInstant().getNano() != recordedSecond.toInstant().getNano(),
                "Filesystem does not preserve sub-millisecond timestamps");

        assertEquals(new Lucs.IndexStats(0, 1, 0, 0), Lucs.indexFolder(tempDir));
        assertTrue(Lucs.searchFolder(tempDir, "oldvalue").isEmpty());
        assertEquals(List.of("subms.txt"), Lucs.searchFolder(tempDir, "newvalue").stream()
                .map(Lucs.SearchResult::relativePath).toList());
    }

    @Test
    void shouldNotReindexAlreadyIndexedFilesAfterCancellationAndResume() throws Exception {
        Path first = tempDir.resolve("first.txt");
        Path second = tempDir.resolve("second.txt");
        Files.writeString(first, "firstresume");
        Files.writeString(second, "secondresume");
        FileTime pastTime = FileTime.fromMillis(System.currentTimeMillis() - 60_000);
        Files.setLastModifiedTime(first, pastTime);
        Files.setLastModifiedTime(second, pastTime);

        Thread scanningThread = Thread.currentThread();
        AtomicInteger visited = new AtomicInteger();
        CountDownLatch oneIndexed = new CountDownLatch(1);
        List<String> indexedBeforeCancel = new CopyOnWriteArrayList<>();

        Lucs.IndexStats partialStats = Lucs.indexFolder(tempDir, new Lucs.IndexObserver() {
            @Override
            public boolean isCancelled() {
                if (Thread.currentThread() == scanningThread && visited.incrementAndGet() == 2) {
                    try {
                        if (!oneIndexed.await(10, TimeUnit.SECONDS)) {
                            throw new IllegalStateException("First file was not indexed during scanning");
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException(e);
                    }
                    return true;
                }
                return false;
            }

            @Override
            public void onFile(String relativePath, Lucs.IndexAction action) {
                if (action == Lucs.IndexAction.CREATED) {
                    indexedBeforeCancel.add(relativePath);
                    oneIndexed.countDown();
                }
            }
        });

        assertEquals(new Lucs.IndexStats(1, 0, 0, 0), partialStats);
        assertEquals(1, indexedBeforeCancel.size());

        List<String> extractedOnResume = new CopyOnWriteArrayList<>();
        Lucs.IndexStats resumeStats = Lucs.indexFolder(tempDir, null, file -> {
            extractedOnResume.add(file.getName());
            return new DocReader(file).read();
        });

        assertEquals(new Lucs.IndexStats(1, 0, 0, 1), resumeStats);
        assertEquals(1, extractedOnResume.size());
        assertFalse(extractedOnResume.contains(indexedBeforeCancel.get(0)),
                "File indexed before cancellation must not be extracted again on resume");
        assertEquals(1, Lucs.searchFolder(tempDir, "firstresume").size());
        assertEquals(1, Lucs.searchFolder(tempDir, "secondresume").size());
    }

    @Test
    void shouldKeepLegacyIndexedFilesUnchangedWithoutReindexingOnUpgrade() throws Exception {
        Path legacy = tempDir.resolve("legacy.txt");
        Path changed = tempDir.resolve("changed.txt");
        Files.writeString(legacy, "legacyuntouched");
        Files.writeString(changed, "beforeupgrade");
        FileTime pastTime = FileTime.fromMillis(System.currentTimeMillis() - 60_000);
        Files.setLastModifiedTime(legacy, pastTime);
        Files.setLastModifiedTime(changed, pastTime);

        assertEquals(new Lucs.IndexStats(2, 0, 0, 0), Lucs.indexFolder(tempDir));

        // Simulate an index created before DOCUMENT_STATE existed.
        try (var conn = DriverManager.getConnection(Lucs.getJdbcUrl(tempDir));
             var stmt = conn.createStatement()) {
            stmt.execute("DROP TABLE DOCUMENT_STATE");
        }

        Files.writeString(changed, "afterupgrade");
        Files.setLastModifiedTime(changed, FileTime.fromMillis(System.currentTimeMillis() - 10_000));
        Path added = tempDir.resolve("added.txt");
        Files.writeString(added, "newlyadded");
        Files.setLastModifiedTime(added, FileTime.fromMillis(System.currentTimeMillis() - 10_000));

        List<String> extracted = new CopyOnWriteArrayList<>();
        Lucs.IndexStats stats = Lucs.indexFolder(tempDir, null, file -> {
            extracted.add(file.getName());
            return new DocReader(file).read();
        });

        assertEquals(new Lucs.IndexStats(1, 1, 0, 1), stats);
        assertEquals(Set.of("changed.txt", "added.txt"), Set.copyOf(extracted));
        assertEquals(1, Lucs.searchFolder(tempDir, "legacyuntouched").size());
        assertTrue(Lucs.searchFolder(tempDir, "beforeupgrade").isEmpty());
        assertEquals(1, Lucs.searchFolder(tempDir, "afterupgrade").size());
        assertEquals(1, Lucs.searchFolder(tempDir, "newlyadded").size());
    }

    @Test
    void shouldCleanUpDocumentStateWhenFileIsDeletedAndReindexWhenRecreated() throws Exception {
        Path doc = tempDir.resolve("ephemeral.txt");
        Files.writeString(doc, "firstlife");
        assertEquals(new Lucs.IndexStats(1, 0, 0, 0), Lucs.indexFolder(tempDir));

        Files.delete(doc);
        assertEquals(new Lucs.IndexStats(0, 0, 1, 0), Lucs.indexFolder(tempDir));

        try (var conn = DriverManager.getConnection(Lucs.getJdbcUrl(tempDir));
             var stmt = conn.createStatement();
             var rs = stmt.executeQuery("SELECT COUNT(*) FROM DOCUMENT_STATE")) {
            assertTrue(rs.next());
            assertEquals(0, rs.getInt(1));
        }

        Files.writeString(doc, "secondlife");
        assertEquals(new Lucs.IndexStats(1, 0, 0, 0), Lucs.indexFolder(tempDir));
        assertTrue(Lucs.searchFolder(tempDir, "firstlife").isEmpty());
        assertEquals(1, Lucs.searchFolder(tempDir, "secondlife").size());
    }

    @Test
    void shouldContinueIndexingAndReportErrorsWhenAFileCannotBeRead() throws Exception {
        Files.writeString(tempDir.resolve("broken.pdf"), "not a PDF");
        Files.writeString(tempDir.resolve("valid.txt"), "A valid document with a searchable keyword.");
        ByteArrayOutputStream errorBuffer = new ByteArrayOutputStream();
        PrintStream originalErr = System.err;
        List<String> failedFiles = new CopyOnWriteArrayList<>();
        try {
            System.setErr(new PrintStream(errorBuffer, true, StandardCharsets.UTF_8));

            Lucs.IndexStats stats = Lucs.indexFolder(tempDir, new Lucs.IndexObserver() {
                @Override
                public void onError(String relativePath, Exception error) {
                    failedFiles.add(relativePath);
                }

            });

            assertEquals(1, stats.created());
            assertEquals(1, Lucs.searchFolder(tempDir, "searchable").size());
            assertTrue(failedFiles.contains("broken.pdf"));
            assertTrue(errorBuffer.toString(StandardCharsets.UTF_8).contains("Failed to index broken.pdf"));
        } finally {
            System.setErr(originalErr);
        }
    }

    @Test
    void shouldContinueAfterAnUnreadableDirectoryAndRetainItsIndexedEntries() throws Exception {
        assumeTrue(Files.getFileStore(tempDir).supportsFileAttributeView("posix"));
        Path inaccessible = Files.createDirectory(tempDir.resolve("inaccessible"));
        Files.writeString(inaccessible.resolve("old.txt"), "retainedkeyword");
        Lucs.indexFolder(tempDir);
        Files.writeString(tempDir.resolve("valid.txt"), "newkeyword");
        Set<PosixFilePermission> permissions = Files.getPosixFilePermissions(inaccessible);
        List<String> errors = new CopyOnWriteArrayList<>();
        try {
            Files.setPosixFilePermissions(inaccessible, Set.of());
            assumeTrue(!Files.isReadable(inaccessible), "Current user can still read the directory");
            Lucs.IndexStats stats = Lucs.indexFolder(tempDir, new Lucs.IndexObserver() {
                @Override
                public void onError(String relativePath, Exception error) {
                    errors.add(relativePath);
                }
            });
            assertEquals(1, stats.created());
            assertEquals(0, stats.deleted());
            assertEquals(List.of("inaccessible"), errors);
            assertEquals(1, Lucs.searchFolder(tempDir, "newkeyword").size());
            assertEquals(1, Lucs.searchFolder(tempDir, "retainedkeyword").size());
        } finally {
            Files.setPosixFilePermissions(inaccessible, permissions);
        }
    }

    @Test
    void shouldContinueProcessingAfterAWorkerFailsUnexpectedly() throws Exception {
        Files.writeString(tempDir.resolve("worker-error.txt"), "This worker will fail.");
        Files.writeString(tempDir.resolve("valid.txt"), "A valid document with a searchable keyword.");
        AtomicBoolean injectedFailure = new AtomicBoolean();
        List<String> failedFiles = new CopyOnWriteArrayList<>();
        PrintStream originalErr = System.err;
        ByteArrayOutputStream errorBuffer = new ByteArrayOutputStream();
        try {
            System.setErr(new PrintStream(errorBuffer, true, StandardCharsets.UTF_8));

            Lucs.IndexStats stats = Lucs.indexFolder(tempDir, new Lucs.IndexObserver() {
                @Override
                public void onFile(String relativePath, Lucs.IndexAction action) {
                    if (relativePath.equals("worker-error.txt")
                            && action == Lucs.IndexAction.CREATED
                            && injectedFailure.compareAndSet(false, true)) {
                        throw new AssertionError("Unexpected worker failure");
                    }
                }

                @Override
                public void onError(String relativePath, Exception error) {
                    failedFiles.add(relativePath);
                }
            });

            assertEquals(2, stats.created());
            assertEquals(1, Lucs.searchFolder(tempDir, "searchable").size());
            assertEquals(1, failedFiles.size());
            assertTrue(errorBuffer.toString(StandardCharsets.UTF_8).contains("Failed to index worker-error.txt"));
        } finally {
            System.setErr(originalErr);
        }
    }

    @Test
    void shouldExecuteCliCommandsViaMainMethod() throws Exception {
        Path file = tempDir.resolve("cli_test.txt");
        Files.writeString(file, "Command-line test with Lucs and a unique keyword.");

        PrintStream originalOut = System.out;
        ByteArrayOutputStream outBuffer = new ByteArrayOutputStream();
        try {
            System.setOut(new PrintStream(outBuffer, true, StandardCharsets.UTF_8));

            Lucs.main(new String[]{"--index", tempDir.toString()});
            String indexOutput = outBuffer.toString(StandardCharsets.UTF_8);
            assertTrue(indexOutput.contains("Created: 1"));

            outBuffer.reset();
            LucsCMD.main(new String[]{"--search", tempDir.toString(), "unique"});
            String searchOutput = outBuffer.toString(StandardCharsets.UTF_8);
            assertTrue(searchOutput.contains("Files found (1):"));
            assertTrue(searchOutput.contains("cli_test.txt"));

            outBuffer.reset();
            LucsCMD.main(new String[]{"--search", tempDir.toString(), "unique AND (lucs OR missing)"});
            assertTrue(outBuffer.toString(StandardCharsets.UTF_8).contains("cli_test.txt"));

            outBuffer.reset();
            LucsCMD.main(new String[]{"--search", tempDir.toString(), "nonexistent"});
            String emptySearchOutput = outBuffer.toString(StandardCharsets.UTF_8);
            assertTrue(emptySearchOutput.contains("No files found for: nonexistent"));
            assertFalse(emptySearchOutput.contains("cli_test.txt"));
        } finally {
            System.setOut(originalOut);
        }
    }

    private void createSamplePdf(File file, String text) throws Exception {
        try (PDDocument doc = new PDDocument()) {
            PDPage page = new PDPage();
            doc.addPage(page);
            try (PDPageContentStream contentStream = new PDPageContentStream(doc, page)) {
                contentStream.beginText();
                contentStream.setFont(PDType1Font.HELVETICA, 12);
                contentStream.newLineAtOffset(50, 700);
                contentStream.showText(text);
                contentStream.endText();
            }
            doc.save(file);
        }
    }

    private void createSampleDocx(File file, String text) throws Exception {
        try (XWPFDocument doc = new XWPFDocument();
             FileOutputStream out = new FileOutputStream(file)) {
            doc.createParagraph().createRun().setText(text);
            doc.write(out);
        }
    }

}
