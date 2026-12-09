package br.com.pointel.lucs;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

import java.awt.Component;
import java.awt.Container;
import java.awt.GraphicsEnvironment;
import java.awt.Rectangle;
import java.awt.event.InputEvent;
import java.awt.event.MouseEvent;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import javax.swing.DefaultListModel;
import javax.swing.JButton;
import javax.swing.JLabel;
import javax.swing.JList;
import javax.swing.JPanel;
import javax.swing.SwingUtilities;
import javax.swing.SwingWorker;
import javax.swing.JTextArea;
import javax.swing.text.Position;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

class LucsGUIWorkerTest {

    @TempDir
    Path tempDir;

    @Test
    void searchHelpAndSuggestionsButtonsAreOrderedAndRunSeparateActions() throws Exception {
        AtomicInteger searches = new AtomicInteger();
        AtomicInteger helpRequests = new AtomicInteger();
        AtomicInteger suggestions = new AtomicInteger();

        SwingUtilities.invokeAndWait(() -> {
            JPanel buttons = LucsGUI.createSearchButtons(
                    searches::incrementAndGet, helpRequests::incrementAndGet, suggestions::incrementAndGet);
            assertEquals(3, buttons.getComponentCount());
            JButton search = (JButton) buttons.getComponent(0);
            JButton help = (JButton) buttons.getComponent(1);
            JButton suggestionsButton = (JButton) buttons.getComponent(2);
            assertEquals("?", help.getText());
            assertEquals("!", suggestionsButton.getText());
            assertEquals("Send a suggestion",
                    suggestionsButton.getAccessibleContext().getAccessibleName());
            assertEquals("Indexing and search help", help.getAccessibleContext().getAccessibleName());
            help.doClick();
            assertEquals(0, searches.get());
            assertEquals(1, helpRequests.get());
            suggestionsButton.doClick();
            assertEquals(0, searches.get());
            assertEquals(1, helpRequests.get());
            assertEquals(1, suggestions.get());
            search.doClick();
            assertEquals(1, searches.get());
            assertEquals(1, helpRequests.get());
            assertEquals(1, suggestions.get());
        });
    }

    @Test
    void folderListFormatsPathsLikeSearchResultsWhileKeepingPathSelection() throws Exception {
        Path docs = tempDir.resolve("Documentos").toAbsolutePath().normalize();
        Path cartorio = docs.resolve("Cartório");
        Path fazendario = docs.resolve("Fazendário");
        String expectedPrefix = "Cartório | Documentos | " + tempDir.toAbsolutePath().normalize().getFileName();
        assertTrue(LucsGUI.formatFolder(cartorio).startsWith(expectedPrefix));
        assertEquals("Contrato.pdf | 2026 | Cartório",
                LucsGUI.formatPath(cartorio.resolve("2026").resolve("Contrato.pdf"), cartorio));

        Path root = cartorio.getRoot();
        assertTrue(!LucsGUI.formatFolder(root).isEmpty());

        SwingUtilities.invokeAndWait(() -> {
            DefaultListModel<Path> model = new DefaultListModel<>();
            model.addElement(cartorio);
            model.addElement(fazendario);
            JList<Path> list = LucsGUI.createFolderList(model);
            list.setSelectedIndex(0);

            Component cell = list.getCellRenderer().getListCellRendererComponent(list, cartorio, 0, true, false);
            assertEquals(LucsGUI.formatFolder(cartorio), ((JLabel) cell).getText());
            assertEquals(List.of(cartorio), list.getSelectedValuesList());
            assertEquals(1, list.getNextMatch("f", 0, Position.Bias.Forward));
            assertEquals(0, list.getNextMatch("c", 1, Position.Bias.Forward));
        });
    }

    @Test
    void searchResultsTitleIncludesTheSearchedFolderName() {
        Path folder = tempDir.resolve("Documentos").resolve("Cartório");

        assertEquals("Search \"key1 key2\" on Cartório", LucsGUI.formatSearchTitle("key1 key2", folder));
        assertEquals("Search \"key1 key2\" on D:\\",
                LucsGUI.formatSearchTitle("key1 key2", Path.of("D:\\")));
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    void formatsWindowsFolderPathsFromLeafToDrive() {
        assertEquals(
                "Cartório | Documentos | OneDrive | emuvi | D:",
                LucsGUI.formatFolder(Path.of("D:\\emuvi\\OneDrive\\Documentos\\Cartório")));
        assertEquals("D:", LucsGUI.formatFolder(Path.of("D:\\")));
    }

    @Test
    void resultListOpensDocumentOnLeftDoubleClickAndSelectsFolderOnRightDoubleClick() throws Exception {
        Path firstFile = tempDir.resolve("first.pdf").toAbsolutePath().normalize();
        Path secondFile = tempDir.resolve("sub").resolve("second.docx").toAbsolutePath().normalize();
        List<Lucs.SearchResult> loaded = List.of(
                new Lucs.SearchResult(firstFile, "first.pdf", 2.5f),
                new Lucs.SearchResult(secondFile, "sub/second.docx", 1.2f));
        List<Path> opened = new ArrayList<>();
        List<Path> revealed = new ArrayList<>();

        SwingUtilities.invokeAndWait(() -> {
            DefaultListModel<String> model = new DefaultListModel<>();
            model.addElement("[2.5000]: first.pdf");
            model.addElement("[1.2000]: second.docx | sub");
            JList<String> list = LucsGUI.createResultList(model, loaded, opened::add, revealed::add);
            list.setSize(400, 300);

            Rectangle firstBounds = list.getCellBounds(0, 0);
            Rectangle secondBounds = list.getCellBounds(1, 1);
            int firstX = firstBounds.x + 10;
            int firstY = firstBounds.y + firstBounds.height / 2;
            int secondX = secondBounds.x + 10;
            int secondY = secondBounds.y + secondBounds.height / 2;

            dispatchMouseClick(list, firstX, firstY, 1, MouseEvent.BUTTON1, InputEvent.BUTTON1_DOWN_MASK);
            assertTrue(opened.isEmpty());
            assertTrue(revealed.isEmpty());

            dispatchMousePressAndClick(list, secondX, secondY, 1, MouseEvent.BUTTON3, InputEvent.BUTTON3_DOWN_MASK);
            assertEquals(1, list.getSelectedIndex());
            assertTrue(opened.isEmpty());
            assertTrue(revealed.isEmpty());

            dispatchMouseClick(list, firstX, firstY, 2, MouseEvent.BUTTON2, InputEvent.BUTTON2_DOWN_MASK);
            assertTrue(opened.isEmpty());
            assertTrue(revealed.isEmpty());

            dispatchMouseClick(list, firstX, firstY, 2, MouseEvent.BUTTON1, InputEvent.BUTTON1_DOWN_MASK);
            assertEquals(0, list.getSelectedIndex());
            assertEquals(List.of(firstFile), opened);
            assertTrue(revealed.isEmpty());

            dispatchMousePressAndClick(list, secondX, secondY, 2, MouseEvent.BUTTON3, InputEvent.BUTTON3_DOWN_MASK);
            assertEquals(1, list.getSelectedIndex());
            assertEquals(List.of(firstFile), opened);
            assertEquals(List.of(secondFile), revealed);

            int belowLastCellY = secondBounds.y + secondBounds.height + 40;
            dispatchMouseClick(list, firstX, belowLastCellY, 2, MouseEvent.BUTTON1, InputEvent.BUTTON1_DOWN_MASK);
            dispatchMousePressAndClick(list, firstX, belowLastCellY, 2, MouseEvent.BUTTON3, InputEvent.BUTTON3_DOWN_MASK);
            assertEquals(List.of(firstFile), opened);
            assertEquals(List.of(secondFile), revealed);
        });
    }

    @Test
    void buildsFileSelectionCommandForEachOperatingSystem() {
        Path file = tempDir.resolve("Pasta Com Espaços").resolve("Contrato, 2026.pdf").toAbsolutePath().normalize();

        assertEquals(
                List.of("explorer.exe", "/select,", "\"" + file + "\""),
                LucsGUI.buildSelectFileCommand(file, "Windows 11"));
        assertEquals(
                List.of("open", "-R", file.toString()),
                LucsGUI.buildSelectFileCommand(file, "Mac OS X"));

        List<String> linuxCmd = LucsGUI.buildSelectFileCommand(file, "Linux");
        assertEquals("dbus-send", linuxCmd.get(0));
        assertEquals("org.freedesktop.FileManager1.ShowItems", linuxCmd.get(6));
        assertEquals("array:string:" + file.toUri().toString().replace(",", "%2C"), linuxCmd.get(7));
        assertEquals("string:", linuxCmd.get(8));

        assertEquals(List.of(), LucsGUI.buildSelectFileCommand(file, "UnknownOS"));
        assertEquals(List.of(), LucsGUI.buildSelectFileCommand(file, null));
    }

    @Test
    void revealFileInExplorerFailsCleanlyForMissingFile() {
        Path missing = tempDir.resolve("missing.pdf");
        assertThrows(IOException.class, () -> LucsGUI.revealFileInExplorer(missing));
    }

    private static void dispatchMouseClick(
            Component target, int x, int y, int clickCount, int button, int modifiersEx) {
        target.dispatchEvent(new MouseEvent(
                target, MouseEvent.MOUSE_CLICKED, System.currentTimeMillis(),
                modifiersEx, x, y, clickCount, false, button));
    }

    private static void dispatchMousePressAndClick(
            Component target, int x, int y, int clickCount, int button, int modifiersEx) {
        long now = System.currentTimeMillis();
        target.dispatchEvent(new MouseEvent(
                target, MouseEvent.MOUSE_PRESSED, now,
                modifiersEx, x, y, clickCount, false, button));
        target.dispatchEvent(new MouseEvent(
                target, MouseEvent.MOUSE_RELEASED, now,
                0, x, y, clickCount, false, button));
        target.dispatchEvent(new MouseEvent(
                target, MouseEvent.MOUSE_CLICKED, now,
                0, x, y, clickCount, false, button));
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

    @Test
    void indexMonitorClosesWhenIndexingEndsRegardlessOfOutcome() throws Exception {
        assumeFalse(GraphicsEnvironment.isHeadless());
        IndexMonitor[] monitors = new IndexMonitor[4];
        SwingUtilities.invokeAndWait(() -> {
            for (int i = 0; i < monitors.length; i++) {
                monitors[i] = new IndexMonitor(null, tempDir);
                for (var listener : monitors[i].getWindowListeners()) monitors[i].removeWindowListener(listener);
                for (var listener : monitors[i].getComponentListeners()) monitors[i].removeComponentListener(listener);
            }
        });
        try {
            JButton errorsButton = findButton(monitors[1], "View errors");
            assertFalse(errorsButton.isVisible());

            Exception cause = new IllegalArgumentException("root cause");
            cause.addSuppressed(new IllegalStateException("suppressed detail"));
            monitors[1].onError("bad.txt", new Exception("outer error", cause));
            monitors[1].onError("another.txt", new Exception("second error"));
            monitors[0].onFinish(new Lucs.IndexStats(0, 0, 0, 0));
            monitors[1].onFinish(new Lucs.IndexStats(0, 0, 0, 0));
            monitors[0].ended(true);
            monitors[1].ended();
            monitors[2].onError(tempDir.toString(), new Exception("fatal error"));
            monitors[2].ended(false);
            SwingUtilities.invokeAndWait(() -> findButton(monitors[3], "Stop").doClick());
            monitors[3].onCancel(new Lucs.IndexStats(0, 0, 0, 0));
            monitors[3].ended();
            SwingUtilities.invokeAndWait(() -> {
                assertFalse(monitors[0].isDisplayable());
                assertFalse(monitors[1].isDisplayable());
                assertFalse(monitors[2].isDisplayable());
                assertFalse(monitors[3].isDisplayable());
                assertTrue(errorsButton.isVisible());
            });
            var field = IndexMonitor.class.getDeclaredField("errors");
            field.setAccessible(true);
            String[] textHolder = new String[1];
            SwingUtilities.invokeAndWait(() -> {
                try {
                    textHolder[0] = ((JTextArea) field.get(monitors[1])).getText();
                } catch (IllegalAccessException ex) {
                    throw new AssertionError(ex);
                }
            });
            String text = textHolder[0];
            assertTrue(text.contains("bad.txt"));
            assertTrue(text.contains("outer error"));
            assertTrue(text.contains("Caused by: java.lang.IllegalArgumentException: root cause"));
            assertTrue(text.contains("Suppressed: java.lang.IllegalStateException: suppressed detail"));
            assertTrue(text.contains("another.txt"));
            assertTrue(text.contains("second error"));
        } finally {
            SwingUtilities.invokeAndWait(() -> {
                for (IndexMonitor monitor : monitors) monitor.dispose();
            });
        }
    }

    private static JButton findButton(Container container, String text) {
        for (Component component : container.getComponents()) {
            if (component instanceof JButton button && text.equals(button.getText())) return button;
            if (component instanceof Container child) {
                JButton result = findButton(child, text);
                if (result != null) return result;
            }
        }
        return null;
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
