package br.com.pointel.lucs;

import java.io.File;
import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.DosFileAttributeView;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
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
 * {@link DocReader}. An indexed file is re-read when its size or last-modified
 * time changes; changes that preserve both values are not detected.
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
        /** The file matched its indexed size and modification time and was not re-read. */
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
         * Called when one file cannot be indexed; the run continues with other files.
         *
         * @param relativePath file path relative to the source folder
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

    private record DocMeta(long id, String filePath, long lastModified, long fileSize) {}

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
     * New files are indexed, files whose size or modification time changed are
     * reindexed, and entries for files that are no longer present are removed.
     * If a file fails, the error is reported to standard error and processing
     * continues; failures are not represented in the returned statistics.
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
        final IndexObserver obs = observer != null ? observer : new IndexObserver() {};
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

        obs.onStart(normalizedFolder);
        try (Connection conn = DriverManager.getConnection(getJdbcUrl(normalizedFolder))) {
            initDatabase(conn);
            conn.setAutoCommit(false);

            Map<String, DocMeta> existingDocs = loadExistingDocs(conn);
            Set<String> seenPaths = new HashSet<>();

            int[] counts = new int[4]; // [0]=created, [1]=modified, [2]=deleted, [3]=unchanged
            AtomicBoolean cancelled = new AtomicBoolean();

            String insertSql = "INSERT INTO DOCUMENTS (FILE_PATH, FILE_NAME, LAST_MODIFIED, FILE_SIZE, CONTENT) VALUES (?, ?, ?, ?, ?)";
            String updateSql = "UPDATE DOCUMENTS SET FILE_NAME = ?, LAST_MODIFIED = ?, FILE_SIZE = ?, CONTENT = ? WHERE ID = ?";
            String deleteSql = "DELETE FROM DOCUMENTS WHERE ID = ?";

            try (PreparedStatement insertStmt = conn.prepareStatement(insertSql);
                 PreparedStatement updateStmt = conn.prepareStatement(updateSql);
                 PreparedStatement deleteStmt = conn.prepareStatement(deleteSql)) {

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
                            seenPaths.add(relPath);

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
                                long lastModified = file.lastModified();
                                long fileSize = file.length();
                                DocMeta existing = existingDocs.get(relPath);
                                long weight = 0;
                                try {
                                    boolean changed = existing != null
                                            && (existing.lastModified() != lastModified || existing.fileSize() != fileSize);
                                    String content = null;
                                    if (existing == null || changed) {
                                        weight = MEMORY_GATE.acquire(estimateHeapCost(file, fileSize));
                                        content = extractor.extract(file);
                                    }
                                    synchronized (lock) {
                                        if (existing == null) {
                                            insertStmt.setString(1, relPath);
                                            insertStmt.setString(2, file.getName());
                                            insertStmt.setLong(3, lastModified);
                                            insertStmt.setLong(4, fileSize);
                                            insertStmt.setString(5, content);
                                            insertStmt.executeUpdate();
                                            counts[0]++;
                                            flushIfNeeded(conn, counts);
                                            obs.onFile(relPath, IndexAction.CREATED);
                                        } else if (changed) {
                                            updateStmt.setString(1, file.getName());
                                            updateStmt.setLong(2, lastModified);
                                            updateStmt.setLong(3, fileSize);
                                            updateStmt.setString(4, content);
                                            updateStmt.setLong(5, existing.id());
                                            updateStmt.executeUpdate();
                                            counts[1]++;
                                            flushIfNeeded(conn, counts);
                                            obs.onFile(relPath, IndexAction.MODIFIED);
                                        } else {
                                            counts[3]++;
                                            obs.onFile(relPath, IndexAction.UNCHANGED);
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
                        if (!seenPaths.contains(doc.filePath())) {
                            deleteStmt.setLong(1, doc.id());
                            deleteStmt.executeUpdate();
                            counts[2]++;
                            obs.onFile(doc.filePath(), IndexAction.DELETED);
                        }
                    }
                }
            }

            conn.commit();
            try (Statement stmt = conn.createStatement()) {
                stmt.execute("CHECKPOINT SYNC");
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
    private static void flushIfNeeded(Connection conn, int[] counts) throws SQLException {
        if ((counts[0] + counts[1]) % FLUSH_EVERY == 0) {
            conn.commit();
            try (Statement stmt = conn.createStatement()) {
                stmt.execute("CHECKPOINT SYNC");
            }
        }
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
        String sql = "SELECT ID, FILE_PATH, LAST_MODIFIED, FILE_SIZE FROM DOCUMENTS";
        try (Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery(sql)) {
            while (rs.next()) {
                DocMeta meta = new DocMeta(
                        rs.getLong("ID"),
                        rs.getString("FILE_PATH"),
                        rs.getLong("LAST_MODIFIED"),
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
