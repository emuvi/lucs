package br.com.pointel.lucs;

import java.io.BufferedWriter;
import java.io.File;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.DosFileAttributeView;
import java.nio.file.attribute.FileTime;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Indexes supported documents in a folder and searches their extracted text.
 *
 * <p>Each index is stored in a {@value #INDEX_DIR_NAME} subdirectory of its
 * source folder and is hidden when created or updated. Documents are selected by extension and read by
 * {@link DocReader}. Files are reindexed when their size or modification time
 * changes. Changes preserving both attributes are not detected.
 *
 * <p>Search results use Lucene query syntax, with {@code &}, {@code |}, and
 * {@code !} accepted as aliases for {@code AND}, {@code OR}, and {@code NOT}
 * outside quoted phrases.
 */
public class Lucs {

    /** Name of the subdirectory, relative to the source folder, that stores the index. */
    public static final String INDEX_DIR_NAME = ".lucs";

    /** Base name of the H2 database file inside {@link #INDEX_DIR_NAME}. */
    public static final String DB_NAME = "index";

    /** On-disk filename H2 2.x creates for the database named {@value #DB_NAME}. */
    public static final String DB_FILE_NAME = DB_NAME + ".mv.db";

    /** Prefix for timestamped logs of indexing runs inside {@link #INDEX_DIR_NAME}. */
    public static final String INDEX_LOG_PREFIX = "indexing-";

    private static final DateTimeFormatter INDEX_LOG_FILENAME_TIMESTAMP =
            DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS").withZone(ZoneOffset.UTC);

    private static final MemoryGate MEMORY_GATE = new MemoryGate((long) (Runtime.getRuntime().maxMemory() * 0.5));

    /**
     * Counts the successfully created, updated, removed, or unchanged files
     * processed during one indexing run. Files that failed are reported through
     * {@link IndexObserver#onError(String, Exception)} and are not included here.
     *
     * @param created   number of new files added to the index
     * @param modified  number of changed files reindexed
     * @param deleted   number of missing files removed from the index
     * @param unchanged number of files that did not need reindexing
     */
    public record IndexStats(int created, int modified, int deleted, int unchanged) {}

    /**
     * A file matched by a search, represented by its resolved path, index-relative
     * path, and Lucene relevance score.
     *
     * @param file         absolute, normalized path resolved from the indexed folder
     * @param relativePath path relative to the indexed folder, with forward slashes
     * @param score        Lucene BM25 score; larger values rank higher for the same query
     */
    public record SearchResult(Path file, String relativePath, float score) {}

    /** Outcome reported for a file processed during indexing. */
    public enum IndexAction {
        /** A new supported file was added to the index. */
        CREATED,
        /** A supported file whose size or modification time changed was reindexed. */
        MODIFIED,
        /** An index entry was removed because the file was no longer present. */
        DELETED,
        /** The file matched its indexed size and modification time and was not reindexed. */
        UNCHANGED,
        /** The file could not be indexed; processing continues with other files. */
        FAILED
    }

    /**
     * Observes the progress of an indexing run. All methods have default
     * implementations and may be overridden as needed.
     *
     * <p>File parsing uses worker threads. Progress events are serialized, but
     * {@code onFile} and {@code onError} may be invoked from a worker thread and
     * in an order unrelated to the folder traversal. Implementations should
     * return promptly and should not assume callbacks run on the Swing event thread.
     */
    public interface IndexObserver {

        /**
         * Called once before the folder is scanned.
         *
         * @param folder absolute, normalized source folder
         */
        default void onStart(Path folder) {}

        /**
         * Called after a supported file is processed or an obsolete entry is removed.
         *
         * @param relativePath file path relative to the source folder, using forward slashes
         * @param action processing outcome
         */
        default void onFile(String relativePath, IndexAction action) {}

        /**
         * Called when a file or directory cannot be processed; the run continues
         * with accessible files.
         *
         * @param relativePath path relative to the source folder
         * @param error cause of the indexing failure
         */
        default void onError(String relativePath, Exception error) {}

        /**
         * Called once when indexing completes normally, including runs with
         * per-file failures.
         *
         * @param stats successfully processed file counts
         */
        default void onFinish(IndexStats stats) {}

        /**
         * Polled during scanning and before processing files.
         *
         * @return {@code true} to stop early; the current run's changes are retained
         */
        default boolean isCancelled() { return false; }

        /**
         * Called once after an early stop. Unvisited files are not treated as
         * deleted, and already processed changes remain in the index.
         *
         * @param stats successfully processed file counts at cancellation
         */
        default void onCancel(IndexStats stats) {}
    }

    private record PendingFile(String relPath, Future<?> future) {}

    private record DocMeta(
            long id,
            String filePath,
            long lastModifiedMillis,
            Integer lastModifiedNanos,
            long fileSize) {

        boolean matchesMetadata(long modifiedMillis, int modifiedNanos, long size) {
            if (fileSize != size || lastModifiedMillis != modifiedMillis) {
                return false;
            }
            return lastModifiedNanos == null || lastModifiedNanos.intValue() == modifiedNanos;
        }

    }

    @FunctionalInterface
    interface TextExtractor {
        String extract(File file) throws Exception;
    }

    /**
     * Launches the command-line application (or the GUI when no arguments are supplied).
     *
     * @param args command-line arguments; see {@link LucsCMD}
     */
    public static void main(String[] args) {
        LucsCMD.main(args);
    }

    static String getJdbcUrl(Path folderPath) {
        Path dbBasePath = folderPath.resolve(INDEX_DIR_NAME).resolve(DB_NAME).toAbsolutePath().normalize();
        return "jdbc:h2:file:" + dbBasePath.toString();
    }

    private static void initDatabase(Connection conn) throws SQLException {
        try (Statement stmt = conn.createStatement()) {
            stmt.execute("CREATE ALIAS IF NOT EXISTS FTL_INIT FOR 'org.h2.fulltext.FullTextLucene.init'");
            stmt.execute("CALL FTL_INIT()");

            stmt.execute("""
                CREATE TABLE IF NOT EXISTS DOCUMENTS (
                    ID BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY,
                    FILE_PATH VARCHAR(2048) UNIQUE NOT NULL,
                    FILE_NAME VARCHAR(512) NOT NULL,
                    LAST_MODIFIED BIGINT NOT NULL,
                    FILE_SIZE BIGINT NOT NULL,
                    CONTENT CLOB
                )
                """);

            stmt.execute("""
                CREATE TABLE IF NOT EXISTS DOCUMENT_STATE (
                    DOCUMENT_ID BIGINT PRIMARY KEY,
                    LAST_MODIFIED_MILLIS BIGINT NOT NULL,
                    LAST_MODIFIED_NANOS INT NOT NULL,
                    FILE_SIZE BIGINT NOT NULL,
                    CONTENT_HASH VARCHAR(64),
                    INDEXED_AT_MILLIS BIGINT NOT NULL,
                    FOREIGN KEY (DOCUMENT_ID) REFERENCES DOCUMENTS(ID) ON DELETE CASCADE
                )
                """);
            // Older indexes require a hash; retain their column but no longer calculate one.
            stmt.execute("ALTER TABLE DOCUMENT_STATE ALTER COLUMN CONTENT_HASH DROP NOT NULL");

            try (ResultSet rs = stmt.executeQuery(
                    "SELECT COUNT(*) FROM FTL.INDEXES WHERE SCHEMA = 'PUBLIC' AND \"TABLE\" = 'DOCUMENTS'")) {
                if (rs.next() && rs.getInt(1) == 0) {
                    stmt.execute("CALL FTL_CREATE_INDEX('PUBLIC', 'DOCUMENTS', 'FILE_NAME, CONTENT')");
                }
            }
        }
    }

    /**
     * Creates or updates the index for a folder.
     *
     * <p>Supported files are scanned recursively, excluding index directories.
     * Only new files and files with a changed size or modification time are
     * extracted and indexed; unchanged files are skipped and entries
     * for files that are no longer present are removed.
     * If a file or directory fails, the error is reported to standard error and
     * processing continues; failures are not represented in the returned statistics.
     * Existing entries under an inaccessible path are retained.
     *
     * @param folderPath folder to index
     * @return counts of created, modified, deleted, and unchanged files
     * @throws IllegalArgumentException if {@code folderPath} is null, does not exist,
     *                                  or is not a directory
     * @throws Exception if the folder cannot be scanned or the index cannot be created or updated
     */
    public static IndexStats indexFolder(Path folderPath) throws Exception {
        return indexFolder(folderPath, null);
    }

    /**
     * Creates or updates the index for a folder, reporting progress to an observer.
     * The index is committed periodically and once at the end; if the observer
     * requests cancellation, processed changes are retained and unseen files are
     * not removed.
     *
     * @param folderPath folder to index
     * @param observer   receives progress events; may be {@code null}
     * @return counts of created, modified, deleted, and unchanged files
     * @throws IllegalArgumentException if {@code folderPath} is null, does not exist,
     *                                  or is not a directory
     * @throws Exception if the folder cannot be scanned or the index cannot be created or updated
     * @see #indexFolder(Path)
     */
    public static IndexStats indexFolder(Path folderPath, IndexObserver observer) throws Exception {
        return indexFolder(folderPath, observer, Lucs::extractText);
    }

    static IndexStats indexFolder(Path folderPath, IndexObserver observer, TextExtractor extractor) throws Exception {
        if (folderPath == null || !Files.exists(folderPath) || !Files.isDirectory(folderPath)) {
            throw new IllegalArgumentException("The specified path is not a valid folder: " + folderPath);
        }

        Path normalizedFolder = folderPath.toAbsolutePath().normalize();
        Path indexDir = normalizedFolder.resolve(INDEX_DIR_NAME);
        Files.createDirectories(indexDir);
        if (!Files.isHidden(indexDir)) {
            DosFileAttributeView attributes = Files.getFileAttributeView(indexDir, DosFileAttributeView.class);
            if (attributes == null) {
                throw new IOException("Cannot hide index directory: " + indexDir);
            }
            attributes.setHidden(true);
            if (!Files.isHidden(indexDir)) {
                throw new IOException("Cannot hide index directory: " + indexDir);
            }
        }

        try (IndexRunLog runLog = new IndexRunLog(indexDir, observer)) {
            try {
                return indexPreparedFolder(normalizedFolder, runLog, extractor);
            } catch (Exception | Error error) {
                runLog.onFatal(error);
                throw error;
            }
        }
    }

    private static IndexStats indexPreparedFolder(
            Path normalizedFolder, IndexObserver obs, TextExtractor extractor) throws Exception {
        obs.onStart(normalizedFolder);
        try (Connection conn = DriverManager.getConnection(getJdbcUrl(normalizedFolder))) {
            initDatabase(conn);
            conn.setAutoCommit(false);

            Map<String, DocMeta> existingDocs = loadExistingDocs(conn);
            Set<String> seenPaths = new HashSet<>();
            Set<Path> inaccessiblePaths = new HashSet<>();

            int[] counts = new int[4]; // [0]=created, [1]=modified, [2]=deleted, [3]=unchanged
            int[] uncommittedWrites = new int[1];
            AtomicBoolean cancelled = new AtomicBoolean();

            String insertSql = "INSERT INTO DOCUMENTS (FILE_PATH, FILE_NAME, LAST_MODIFIED, FILE_SIZE, CONTENT) VALUES (?, ?, ?, ?, ?)";
            String updateSql = "UPDATE DOCUMENTS SET FILE_NAME = ?, LAST_MODIFIED = ?, FILE_SIZE = ?, CONTENT = ? WHERE ID = ?";
            String deleteSql = "DELETE FROM DOCUMENTS WHERE ID = ?";
            String upsertStateSql = """
                MERGE INTO DOCUMENT_STATE
                    (DOCUMENT_ID, LAST_MODIFIED_MILLIS, LAST_MODIFIED_NANOS, FILE_SIZE, CONTENT_HASH, INDEXED_AT_MILLIS)
                KEY (DOCUMENT_ID)
                VALUES (?, ?, ?, ?, ?, ?)
                """;

            try (PreparedStatement insertStmt = conn.prepareStatement(insertSql, Statement.RETURN_GENERATED_KEYS);
                 PreparedStatement updateStmt = conn.prepareStatement(updateSql);
                 PreparedStatement deleteStmt = conn.prepareStatement(deleteSql);
                 PreparedStatement upsertStateStmt = conn.prepareStatement(upsertStateSql)) {

                int threads = Math.max(1, Runtime.getRuntime().availableProcessors());
                ExecutorService pool = Executors.newFixedThreadPool(threads);
                Deque<PendingFile> pending = new ArrayDeque<>();
                Object lock = new Object();
                try {
                    Files.walkFileTree(normalizedFolder, new SimpleFileVisitor<>() {
                        @Override
                        public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                            if (!dir.equals(normalizedFolder) && dir.getFileName().toString().equals(INDEX_DIR_NAME)) {
                                return FileVisitResult.SKIP_SUBTREE;
                            }
                            return FileVisitResult.CONTINUE;
                        }

                        @Override
                        public FileVisitResult visitFile(Path filePath, BasicFileAttributes attrs) throws IOException {
                            if (cancelled.get() || obs.isCancelled()) {
                                cancelled.set(true);
                                return FileVisitResult.TERMINATE;
                            }
                            File file = filePath.toFile();
                            if (!DocReader.canRead(file)) {
                                return FileVisitResult.CONTINUE;
                            }

                            String relPath = normalizedFolder.relativize(filePath).toString().replace('\\', '/');
                            BasicFileAttributes fileAttrs = attrs;
                            if (attrs.isSymbolicLink()) {
                                try {
                                    fileAttrs = Files.readAttributes(filePath, BasicFileAttributes.class);
                                } catch (IOException e) {
                                    seenPaths.add(relPath);
                                    synchronized (lock) {
                                        reportIndexFailure(relPath, e, obs);
                                    }
                                    return FileVisitResult.CONTINUE;
                                }
                            }
                            if (!fileAttrs.isRegularFile()) {
                                return FileVisitResult.CONTINUE;
                            }
                            seenPaths.add(relPath);

                            FileTime modifiedTime = fileAttrs.lastModifiedTime();
                            long lastModifiedMillis = modifiedTime.toMillis();
                            int lastModifiedNanos = modifiedTime.toInstant().getNano();
                            long fileSize = fileAttrs.size();
                            DocMeta existing = existingDocs.get(relPath);

                            if (existing != null
                                    && existing.matchesMetadata(lastModifiedMillis, lastModifiedNanos, fileSize)) {
                                synchronized (lock) {
                                    counts[3]++;
                                    obs.onFile(relPath, IndexAction.UNCHANGED);
                                }
                                return FileVisitResult.CONTINUE;
                            }

                            if (pending.size() >= (long) threads * 2) {
                                try {
                                    awaitFile(pending.removeFirst(), obs, lock);
                                } catch (InterruptedException e) {
                                    Thread.currentThread().interrupt();
                                    throw new IOException("Interrupted while indexing " + normalizedFolder, e);
                                }
                            }
                            Future<?> future = pool.submit(() -> {
                                synchronized (lock) {
                                    if (cancelled.get() || obs.isCancelled()) {
                                        cancelled.set(true);
                                        return;
                                    }
                                }
                                long weight = 0;
                                try {
                                    weight = MEMORY_GATE.acquire(estimateHeapCost(file, fileSize));
                                    String content = extractor.extract(file);
                                    BasicFileAttributes after = Files.readAttributes(filePath, BasicFileAttributes.class);
                                    if (!after.isRegularFile()
                                            || after.size() != fileSize
                                            || !after.lastModifiedTime().equals(modifiedTime)) {
                                        throw new IOException("File changed while being indexed: " + filePath);
                                    }
                                    synchronized (lock) {
                                        if (existing == null) {
                                            insertStmt.setString(1, relPath);
                                            insertStmt.setString(2, file.getName());
                                            insertStmt.setLong(3, lastModifiedMillis);
                                            insertStmt.setLong(4, fileSize);
                                            insertStmt.setString(5, content);
                                            insertStmt.executeUpdate();
                                            long id = readGeneratedId(insertStmt, relPath);
                                            upsertDocumentState(upsertStateStmt, id,
                                                    lastModifiedMillis, lastModifiedNanos, fileSize);
                                            counts[0]++;
                                            uncommittedWrites[0]++;
                                            flushIfNeeded(conn, uncommittedWrites);
                                            obs.onFile(relPath, IndexAction.CREATED);
                                        } else {
                                            updateStmt.setString(1, file.getName());
                                            updateStmt.setLong(2, lastModifiedMillis);
                                            updateStmt.setLong(3, fileSize);
                                            updateStmt.setString(4, content);
                                            updateStmt.setLong(5, existing.id());
                                            updateStmt.executeUpdate();
                                            upsertDocumentState(upsertStateStmt, existing.id(),
                                                    lastModifiedMillis, lastModifiedNanos, fileSize);
                                            counts[1]++;
                                            uncommittedWrites[0]++;
                                            flushIfNeeded(conn, uncommittedWrites);
                                            obs.onFile(relPath, IndexAction.MODIFIED);
                                        }
                                    }
                                } catch (Exception e) {
                                    synchronized (lock) {
                                        reportIndexFailure(relPath, e, obs);
                                    }
                                } finally {
                                    MEMORY_GATE.release(weight);
                                }
                            });
                            pending.addLast(new PendingFile(relPath, future));
                            return FileVisitResult.CONTINUE;
                        }

                        @Override
                        public FileVisitResult visitFileFailed(Path path, IOException error) {
                            return reportTraversalFailure(path, error);
                        }

                        @Override
                        public FileVisitResult postVisitDirectory(Path dir, IOException error) {
                            return error == null ? FileVisitResult.CONTINUE : reportTraversalFailure(dir, error);
                        }

                        private FileVisitResult reportTraversalFailure(Path path, IOException error) {
                            inaccessiblePaths.add(path);
                            String relPath = normalizedFolder.relativize(path).toString().replace('\\', '/');
                            synchronized (lock) {
                                reportIndexFailure(relPath.isEmpty() ? normalizedFolder.toString() : relPath, error, obs);
                            }
                            return FileVisitResult.CONTINUE;
                        }
                    });
                    while (!pending.isEmpty()) {
                        awaitFile(pending.removeFirst(), obs, lock);
                    }
                } finally {
                    shutdownAndAwait(pool);
                }

                // Skipped when cancelled: unseen paths would wrongly look deleted.
                if (!cancelled.get()) {
                    for (DocMeta doc : existingDocs.values()) {
                        Path indexedPath = normalizedFolder.resolve(doc.filePath()).normalize();
                        if (!seenPaths.contains(doc.filePath())
                                && inaccessiblePaths.stream().noneMatch(indexedPath::startsWith)) {
                            deleteStmt.setLong(1, doc.id());
                            deleteStmt.executeUpdate();
                            counts[2]++;
                            uncommittedWrites[0]++;
                            flushIfNeeded(conn, uncommittedWrites);
                            obs.onFile(doc.filePath(), IndexAction.DELETED);
                        }
                    }
                }
            } catch (Throwable t) {
                if (uncommittedWrites[0] > 0) {
                    try {
                        commitAndCheckpoint(conn, uncommittedWrites);
                    } catch (SQLException commitEx) {
                        t.addSuppressed(commitEx);
                    }
                }
                throw t;
            }

            if (uncommittedWrites[0] > 0) {
                commitAndCheckpoint(conn, uncommittedWrites);
            }
            IndexStats stats = new IndexStats(counts[0], counts[1], counts[2], counts[3]);
            if (cancelled.get()) {
                obs.onCancel(stats);
            } else {
                obs.onFinish(stats);
            }
            return stats;
        }
    }

    private static final class IndexRunLog implements IndexObserver, AutoCloseable {

        private final IndexObserver delegate;
        private final BufferedWriter writer;

        IndexRunLog(Path indexDir, IndexObserver delegate) throws IOException {
            this.delegate = delegate != null ? delegate : new IndexObserver() {};
            String timestamp = INDEX_LOG_FILENAME_TIMESTAMP.format(Instant.now());
            Path logFile = indexDir.resolve(INDEX_LOG_PREFIX + timestamp + ".log");
            int suffix = 1;
            BufferedWriter logWriter;
            while (true) {
                try {
                    logWriter = Files.newBufferedWriter(
                            logFile, StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW);
                    break;
                } catch (FileAlreadyExistsException e) {
                    logFile = indexDir.resolve(INDEX_LOG_PREFIX + timestamp + "-" + suffix++ + ".log");
                }
            }
            writer = logWriter;
            write("STARTED");
        }

        private synchronized void write(String message) {
            try {
                writer.write(DateTimeFormatter.ISO_INSTANT.format(Instant.now()));
                writer.write(" ");
                writer.write(message);
                writer.newLine();
            } catch (IOException e) {
                throw new UncheckedIOException("Failed to write indexing log", e);
            }
        }

        @Override
        public void onStart(Path folder) {
            write("Folder: " + folder);
            delegate.onStart(folder);
        }

        @Override
        public void onFile(String relativePath, IndexAction action) {
            write(action + " " + relativePath);
            delegate.onFile(relativePath, action);
        }

        @Override
        public void onError(String relativePath, Exception error) {
            StringWriter trace = new StringWriter();
            error.printStackTrace(new PrintWriter(trace));
            write("ERROR " + relativePath + System.lineSeparator() + trace);
            delegate.onError(relativePath, error);
        }

        @Override
        public boolean isCancelled() {
            return delegate.isCancelled();
        }

        @Override
        public void onFinish(IndexStats stats) {
            write("FINISHED " + stats);
            delegate.onFinish(stats);
        }

        @Override
        public void onCancel(IndexStats stats) {
            write("CANCELLED " + stats);
            delegate.onCancel(stats);
        }

        void onFatal(Throwable error) {
            StringWriter trace = new StringWriter();
            error.printStackTrace(new PrintWriter(trace));
            write("FATAL ERROR" + System.lineSeparator() + trace);
        }

        @Override
        public synchronized void close() throws IOException {
            writer.close();
        }
    }

    private static void awaitFile(PendingFile pending, IndexObserver observer, Object lock)
            throws InterruptedException {
        try {
            pending.future().get();
        } catch (ExecutionException e) {
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            Exception error = cause instanceof Exception exception
                    ? exception
                    : new Exception("Index worker failed", cause);
            synchronized (lock) {
                reportIndexFailure(pending.relPath(), error, observer);
            }
        }
    }

    private static final int FLUSH_EVERY = 100;

    /** Estimates the heap needed to parse a file, since parsers expand compressed formats. */
    private static long estimateHeapCost(File file, long fileSize) {
        String name = file.getName().toLowerCase();
        boolean compressedOffice = name.endsWith(".docx") || name.endsWith(".xlsx")
                || name.endsWith(".pptx") || DocReaderODF.canRead(file);
        long factor = compressedOffice ? 30 : name.endsWith(".pdf") ? 8 : 6;
        return Math.max(1L << 20, fileSize * factor);
    }

    /** Bounds the combined estimated heap of the files being parsed at the same time. */
    private static final class MemoryGate {
        private final long budget;
        private long used;

        MemoryGate(long budget) {
            this.budget = Math.max(1L << 20, budget);
        }

        /** Blocks until the cost fits (a cost above the budget waits for an idle gate) and returns the cost reserved. */
        synchronized long acquire(long cost) throws InterruptedException {
            long reserved = Math.min(cost, budget);
            while (used > 0 && used + reserved > budget) {
                wait();
            }
            used += reserved;
            return reserved;
        }

        synchronized void release(long reserved) {
            if (reserved > 0) {
                used -= reserved;
                notifyAll();
            }
        }
    }

    // Commits and checkpoints periodically so pending changes and the full-text index reach disk
    // instead of accumulating in memory. Callers must hold the index lock.
    private static void flushIfNeeded(Connection conn, int[] uncommittedWrites) throws SQLException {
        if (uncommittedWrites[0] >= FLUSH_EVERY) {
            commitAndCheckpoint(conn, uncommittedWrites);
        }
    }

    private static void commitAndCheckpoint(Connection conn, int[] uncommittedWrites) throws SQLException {
        conn.commit();
        try (Statement stmt = conn.createStatement()) {
            stmt.execute("CHECKPOINT SYNC");
        }
        uncommittedWrites[0] = 0;
    }

    private static long readGeneratedId(PreparedStatement insertStmt, String relPath) throws SQLException {
        try (ResultSet keys = insertStmt.getGeneratedKeys()) {
            if (!keys.next()) {
                throw new SQLException("No generated key returned for " + relPath);
            }
            return keys.getLong(1);
        }
    }

    private static void upsertDocumentState(
            PreparedStatement upsertStateStmt,
            long documentId,
            long lastModifiedMillis,
            int lastModifiedNanos,
            long fileSize) throws SQLException {
        upsertStateStmt.setLong(1, documentId);
        upsertStateStmt.setLong(2, lastModifiedMillis);
        upsertStateStmt.setInt(3, lastModifiedNanos);
        upsertStateStmt.setLong(4, fileSize);
        upsertStateStmt.setNull(5, java.sql.Types.VARCHAR);
        upsertStateStmt.setLong(6, System.currentTimeMillis());
        upsertStateStmt.executeUpdate();
    }

    private static void shutdownAndAwait(ExecutorService pool) {
        pool.shutdownNow();
        boolean interrupted = false;
        while (!pool.isTerminated()) {
            try {
                pool.awaitTermination(Long.MAX_VALUE, TimeUnit.NANOSECONDS);
            } catch (InterruptedException e) {
                interrupted = true;
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private static String extractText(File file) throws Exception {
        String text = new DocReader(file).read();
        return text != null ? text : "";
    }

    private static void reportIndexFailure(String relativePath, Exception error, IndexObserver observer) {
        System.err.println("Failed to index " + relativePath + ": " + error);
        error.printStackTrace(System.err);
        observer.onFile(relativePath, IndexAction.FAILED);
        observer.onError(relativePath, error);
    }

    private static Map<String, DocMeta> loadExistingDocs(Connection conn) throws SQLException {
        Map<String, DocMeta> map = new HashMap<>();
        String sql = """
            SELECT D.ID,
                   D.FILE_PATH,
                   COALESCE(S.LAST_MODIFIED_MILLIS, D.LAST_MODIFIED) AS LAST_MODIFIED_MILLIS,
                   S.LAST_MODIFIED_NANOS,
                   COALESCE(S.FILE_SIZE, D.FILE_SIZE) AS FILE_SIZE
            FROM DOCUMENTS D
            LEFT JOIN DOCUMENT_STATE S ON S.DOCUMENT_ID = D.ID
            """;
        try (Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery(sql)) {
            while (rs.next()) {
                int nanosValue = rs.getInt("LAST_MODIFIED_NANOS");
                Integer lastModifiedNanos = rs.wasNull() ? null : nanosValue;
                DocMeta meta = new DocMeta(
                        rs.getLong("ID"),
                        rs.getString("FILE_PATH"),
                        rs.getLong("LAST_MODIFIED_MILLIS"),
                        lastModifiedNanos,
                        rs.getLong("FILE_SIZE")
                );
                map.put(meta.filePath(), meta);
            }
        }
        return map;
    }

    /**
     * Searches the index associated with a folder.
     *
     * <p>Results are ordered by descending BM25 score, with relative paths used
     * to break ties. When multiple non-empty terms are supplied without Boolean
     * operators, they are joined with {@code AND}. A single query uses Lucene's
     * default {@code OR} between terms. Queries support Lucene syntax and the
     * case-sensitive {@code FILE_NAME} and {@code CONTENT} fields. Shorthand
     * Boolean operators are normalized outside quoted or escaped text. An absent
     * index, null/blank-only terms, or an empty query produces an empty list.
     *
     * @param folderPath folder containing the index
     * @param keys search terms or a Lucene query; separate ordinary terms are
     *             combined with {@code AND}, and null/blank entries are ignored
     * @return all matching files ordered by relevance, or an empty list if no
     *         index or usable query is available
     * @throws IllegalArgumentException if {@code folderPath} is null
     * @throws Exception if the index cannot be opened or the query cannot be executed
     */
    public static List<SearchResult> searchFolder(Path folderPath, String... keys) throws Exception {
        return searchFolderPage(folderPath, 0, Integer.MAX_VALUE, keys);
    }

    /**
     * Searches a page of results from the index associated with a folder.
     * Ordering and query handling are the same as for {@link #searchFolder(Path, String...)}.
     *
     * @param folderPath folder containing the index
     * @param offset number of highest-ranked results to skip; zero starts at the top
     * @param limit maximum number of results to return; must be positive
     * @param keys search terms or a Lucene query, optionally including Boolean operators
     * @return at most {@code limit} matching files for this page, ordered by relevance
     * @throws IllegalArgumentException if {@code folderPath} is null, {@code offset}
     *                                  is negative, or {@code limit} is not positive
     * @throws Exception if the index cannot be opened or the query cannot be executed
     */
    public static List<SearchResult> searchFolderPage(
            Path folderPath, int offset, int limit, String... keys) throws Exception {
        if (folderPath == null) {
            throw new IllegalArgumentException("Folder path cannot be null.");
        }
        if (offset < 0) {
            throw new IllegalArgumentException("Search offset cannot be negative.");
        }
        if (limit <= 0) {
            throw new IllegalArgumentException("Search limit must be positive.");
        }
        Path normalizedFolder = folderPath.toAbsolutePath().normalize();
        Path dbFile = normalizedFolder.resolve(INDEX_DIR_NAME).resolve(DB_FILE_NAME);
        if (!Files.exists(dbFile)) {
            return Collections.emptyList();
        }

        String query = buildLuceneQuery(keys);
        if (query.isBlank()) {
            return Collections.emptyList();
        }

        try (Connection conn = DriverManager.getConnection(getJdbcUrl(normalizedFolder))) {
            String sql = """
                SELECT D.FILE_PATH, FT.SCORE
                FROM FTL_SEARCH_DATA(?, ?, 0) FT
                JOIN DOCUMENTS D ON FT."TABLE" = 'DOCUMENTS' AND D.ID = CAST(FT."KEYS"[1] AS BIGINT)
                ORDER BY FT.SCORE DESC, D.FILE_PATH ASC
                LIMIT ? OFFSET ?
                """;

            try (PreparedStatement stmt = conn.prepareStatement(sql)) {
                stmt.setString(1, query);
                // A zero limit makes H2 cap the Lucene hits at 100, so request every hit up to this page.
                stmt.setInt(2, (int) Math.min((long) offset + limit, Integer.MAX_VALUE));
                stmt.setInt(3, limit);
                stmt.setInt(4, offset);
                try (ResultSet rs = stmt.executeQuery()) {
                    List<SearchResult> results = new ArrayList<>();
                    while (rs.next()) {
                        String relPath = rs.getString("FILE_PATH");
                        float score = rs.getFloat("SCORE");
                        Path fullPath = normalizedFolder.resolve(relPath).normalize();
                        results.add(new SearchResult(fullPath, relPath, score));
                    }

                    return results;
                }
            }
        }
    }

    static String buildLuceneQuery(String... keys) {
        if (keys == null || keys.length == 0) {
            return "";
        }
        List<String> nonEmpty = new ArrayList<>();
        for (String key : keys) {
            if (key != null && !key.isBlank()) {
                nonEmpty.add(key.trim());
            }
        }
        if (nonEmpty.isEmpty()) {
            return "";
        }
        String query = normalizeOperators(String.join(" ", nonEmpty));
        if (hasBooleanOperator(query) || nonEmpty.size() == 1) {
            return query;
        }
        return normalizeOperators(String.join(" AND ", nonEmpty));
    }

    private static boolean hasBooleanOperator(String query) {
        StringBuilder token = new StringBuilder();
        boolean quoted = false;
        for (int i = 0; i <= query.length(); i++) {
            char c = i == query.length() ? ' ' : query.charAt(i);
            if (c == '\\' && i + 1 < query.length()) {
                token.append('\0');
                i++;
            } else if (c == '"') {
                quoted = !quoted;
                token.append('\0');
            } else if (!quoted && (Character.isWhitespace(c) || c == '(' || c == ')')) {
                String word = token.toString();
                if (word.equals("AND") || word.equals("OR") || word.equals("NOT")) {
                    return true;
                }
                token.setLength(0);
            } else {
                token.append(c);
            }
        }
        return false;
    }

    static String[] splitSearchText(String text) {
        List<String> terms = new ArrayList<>();
        StringBuilder term = new StringBuilder();
        boolean quoted = false;
        int depth = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '\\' && i + 1 < text.length()) {
                term.append(c).append(text.charAt(++i));
            } else if (c == '"') {
                quoted = !quoted;
                term.append(c);
            } else if (!quoted && Character.isWhitespace(c) && depth == 0) {
                if (term.length() > 0) {
                    terms.add(term.toString());
                    term.setLength(0);
                }
            } else {
                if (!quoted) {
                    if (c == '(' || c == '[' || c == '{') {
                        depth++;
                    } else if ((c == ')' || c == ']' || c == '}') && depth > 0) {
                        depth--;
                    }
                }
                term.append(c);
            }
        }
        if (term.length() > 0) {
            terms.add(term.toString());
        }
        return terms.toArray(String[]::new);
    }

    /** Converts "&", "&&", "|", "||" and "!" outside quotes to Lucene AND, OR and NOT. */
    static String normalizeOperators(String text) {
        StringBuilder out = new StringBuilder();
        boolean quoted = false;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '\\' && i + 1 < text.length()) {
                out.append(c).append(text.charAt(++i));
                continue;
            }
            if (c == '"') {
                quoted = !quoted;
                out.append(c);
                continue;
            }
            if (quoted) {
                out.append(c);
                continue;
            }
            if (c == '&' || c == '|') {
                while (i + 1 < text.length() && text.charAt(i + 1) == c) {
                    i++;
                }
                out.append(c == '&' ? " AND " : " OR ");
            } else if (c == '!') {
                out.append(" NOT ");
            } else {
                out.append(c);
            }
        }
        StringBuilder normalized = new StringBuilder();
        quoted = false;
        boolean pendingSpace = false;
        for (int i = 0; i < out.length(); i++) {
            char c = out.charAt(i);
            if (!quoted && Character.isWhitespace(c)) {
                pendingSpace = normalized.length() > 0;
                continue;
            }
            if (pendingSpace) {
                normalized.append(' ');
                pendingSpace = false;
            }
            normalized.append(c);
            if (c == '\\' && i + 1 < out.length()) {
                normalized.append(out.charAt(++i));
            } else if (c == '"') {
                quoted = !quoted;
            }
        }
        return normalized.toString();
    }

}
