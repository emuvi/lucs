package br.com.pointel.lucs;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import javax.swing.JButton;
import javax.swing.JPanel;
import javax.swing.SwingUtilities;
import javax.swing.SwingWorker;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class LucsGUIWorkerTest {

    @TempDir
    Path tempDir;

    @Test
    void searchHelpButtonIsAdjacentAndRunsItsOwnAction() throws Exception {
        AtomicInteger searches = new AtomicInteger();
        AtomicInteger helpRequests = new AtomicInteger();

        SwingUtilities.invokeAndWait(() -> {
            JPanel buttons = LucsGUI.createSearchButtons(searches::incrementAndGet, helpRequests::incrementAndGet);
            assertEquals(2, buttons.getComponentCount());
            JButton search = (JButton) buttons.getComponent(0);
            JButton help = (JButton) buttons.getComponent(1);
            assertEquals("Indexing and search help", help.getAccessibleContext().getAccessibleName());
            help.doClick();
            assertEquals(0, searches.get());
            assertEquals(1, helpRequests.get());
            search.doClick();
            assertEquals(1, searches.get());
            assertEquals(1, helpRequests.get());
        });
    }

    @Test
    void indexesAndSearchesSelectedFoldersConcurrently() throws Exception {
        Path first = Files.createDirectory(tempDir.resolve("first"));
        Path second = Files.createDirectory(tempDir.resolve("second"));
        Files.writeString(first.resolve("one.txt"), "shared firstword");
        Files.writeString(second.resolve("two.txt"), "shared secondword");

        CountDownLatch indexStarted = new CountDownLatch(2);
        CountDownLatch indexRelease = new CountDownLatch(1);
        SwingWorker<Lucs.IndexStats, Void> firstIndex = indexWorker(first, indexStarted, indexRelease);
        SwingWorker<Lucs.IndexStats, Void> secondIndex = indexWorker(second, indexStarted, indexRelease);
        LucsGUI.startWorker(firstIndex);
        LucsGUI.startWorker(secondIndex);
        try {
            assertTrue(indexStarted.await(10, TimeUnit.SECONDS), "Both index workers should start concurrently");
        } finally {
            indexRelease.countDown();
        }
        assertEquals(1, firstIndex.get(60, TimeUnit.SECONDS).created());
        assertEquals(1, secondIndex.get(60, TimeUnit.SECONDS).created());

        CountDownLatch searchStarted = new CountDownLatch(2);
        CountDownLatch searchRelease = new CountDownLatch(1);
        SwingWorker<List<Lucs.SearchResult>, Void> firstSearch = searchWorker(first, searchStarted, searchRelease);
        SwingWorker<List<Lucs.SearchResult>, Void> secondSearch = searchWorker(second, searchStarted, searchRelease);
        LucsGUI.startWorker(firstSearch);
        LucsGUI.startWorker(secondSearch);
        try {
            assertTrue(searchStarted.await(10, TimeUnit.SECONDS), "Both search workers should start concurrently");
        } finally {
            searchRelease.countDown();
        }
        assertEquals(List.of("one.txt"), firstSearch.get(60, TimeUnit.SECONDS).stream()
                .map(Lucs.SearchResult::relativePath).toList());
        assertEquals(List.of("two.txt"), secondSearch.get(60, TimeUnit.SECONDS).stream()
                .map(Lucs.SearchResult::relativePath).toList());
    }

    @Test
    void oneIndexFailureDoesNotPreventAnotherFolderFromBeingIndexed() throws Exception {
        Path valid = Files.createDirectory(tempDir.resolve("valid"));
        Files.writeString(valid.resolve("one.txt"), "searchable");
        CountDownLatch started = new CountDownLatch(2);
        CountDownLatch release = new CountDownLatch(1);
        SwingWorker<Lucs.IndexStats, Void> failed = indexWorker(tempDir.resolve("missing"), started, release);
        SwingWorker<Lucs.IndexStats, Void> successful = indexWorker(valid, started, release);
        LucsGUI.startWorker(failed);
        LucsGUI.startWorker(successful);
        try {
            assertTrue(started.await(10, TimeUnit.SECONDS));
        } finally {
            release.countDown();
        }
        assertThrows(ExecutionException.class, () -> failed.get(60, TimeUnit.SECONDS));
        assertEquals(1, successful.get(60, TimeUnit.SECONDS).created());
    }

    private SwingWorker<Lucs.IndexStats, Void> indexWorker(
            Path folder, CountDownLatch started, CountDownLatch release) {
        return new SwingWorker<>() {
            @Override
            protected Lucs.IndexStats doInBackground() throws Exception {
                started.countDown();
                if (!release.await(10, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("Index workers did not start together");
                }
                return Lucs.indexFolder(folder);
            }
        };
    }

    private SwingWorker<List<Lucs.SearchResult>, Void> searchWorker(
            Path folder, CountDownLatch started, CountDownLatch release) {
        return new SwingWorker<>() {
            @Override
            protected List<Lucs.SearchResult> doInBackground() throws Exception {
                started.countDown();
                if (!release.await(10, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("Search workers did not start together");
                }
                return Lucs.searchFolderPage(folder, 0, 51, "shared");
            }
        };
    }
}
