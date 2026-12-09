package br.com.pointel.lucs;

import com.formdev.flatlaf.FlatLightLaf;
import java.awt.BorderLayout;
import java.awt.Component;
import java.awt.Desktop;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.Point;
import java.awt.Rectangle;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import javax.swing.BorderFactory;
import javax.swing.DefaultListCellRenderer;
import javax.swing.DefaultListModel;
import javax.swing.JButton;
import javax.swing.JComponent;
import javax.swing.JDialog;
import javax.swing.JFileChooser;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JList;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JTextArea;
import javax.swing.JTextField;
import javax.swing.KeyStroke;
import javax.swing.ListCellRenderer;
import javax.swing.ListSelectionModel;
import javax.swing.SwingUtilities;
import javax.swing.SwingWorker;
import javax.swing.UIManager;
import javax.swing.text.Position;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;

/**
 * Swing graphical interface for managing indexed folders and searching their
 * document contents.
 *
 * <p>Folder selections are persisted in {@code paths.ini} in the application's
 * working directory. Indexing and search operations run off the event-dispatch
 * thread so the interface remains responsive.
 */
public class LucsGUI extends JFrame {

    private static final String PATHS_FILE = "paths.ini";
    private static final int SEARCH_PAGE_SIZE = 50;
    private static final URI SUGGESTIONS_URI = URI.create("https://www.pointel.com.br/sugestoes.htm");

    private final DefaultListModel<Path> model = new DefaultListModel<>();
    private final JList<Path> list = createFolderList(model);
    private final JTextField searchField = new JTextField();
    private final Set<Path> indexing = new HashSet<>();

    /**
     * Creates the main window and loads previously saved folder paths.
     *
     * <p>Construct and show this window on the Swing event-dispatch thread.
     */
    public LucsGUI() {
        super("Lucs");
        setDefaultCloseOperation(EXIT_ON_CLOSE);

        JButton add = new JButton("+");
        JButton remove = new JButton("-");
        JButton index = new JButton("#");
        add.addActionListener(e -> addFolder());
        remove.addActionListener(e -> removeSelected());
        index.addActionListener(e -> indexSelected());
        searchField.addActionListener(e -> search());

        JPanel top = new JPanel(new BorderLayout(WindowConfig.GAP, 0));
        JPanel leftButtons = new JPanel(new FlowLayout(FlowLayout.LEFT, WindowConfig.GAP, 0));
        leftButtons.add(add);
        leftButtons.add(remove);
        leftButtons.add(index);
        top.add(leftButtons, BorderLayout.WEST);
        top.add(searchField, BorderLayout.CENTER);
        top.add(createSearchButtons(
                this::search, this::showSearchHelp, () -> openWebsite(this, SUGGESTIONS_URI)), BorderLayout.EAST);

        list.addMouseListener(new MouseAdapter() {
            @Override
            public void mouseClicked(MouseEvent e) {
                if (e.getClickCount() == 2) {
                    int index = list.locationToIndex(e.getPoint());
                    if (index >= 0 && list.getCellBounds(index, index).contains(e.getPoint())) {
                        openPath(model.get(index));
                    }
                }
            }
        });

        JPanel content = new JPanel(new BorderLayout(0, WindowConfig.GAP));
        content.setBorder(BorderFactory.createEmptyBorder(
                WindowConfig.PADDING, WindowConfig.PADDING, WindowConfig.PADDING, WindowConfig.PADDING));
        content.add(top, BorderLayout.NORTH);
        content.add(new JScrollPane(list), BorderLayout.CENTER);
        setContentPane(content);
        setPreferredSize(new Dimension(760, 380));
        pack();
        WindowConfig.track(this, "main");
        loadPaths();
    }

    static JPanel createSearchButtons(Runnable searchAction, Runnable helpAction, Runnable suggestionsAction) {
        JButton search = new JButton("Search");
        search.addActionListener(e -> searchAction.run());
        JButton help = new JButton("?");
        help.setToolTipText("Indexing and search help");
        help.getAccessibleContext().setAccessibleName("Indexing and search help");
        help.addActionListener(e -> helpAction.run());
        JButton suggestions = new JButton("!");
        suggestions.setToolTipText("Send a suggestion");
        suggestions.getAccessibleContext().setAccessibleName("Send a suggestion");
        suggestions.addActionListener(e -> suggestionsAction.run());
        JPanel buttons = new JPanel(new FlowLayout(FlowLayout.RIGHT, WindowConfig.GAP, 0));
        buttons.add(search);
        buttons.add(help);
        buttons.add(suggestions);
        return buttons;
    }

    private static void openWebsite(Component parent, URI uri) {
        Thread.ofVirtual().name("lucs-open-website").start(() -> {
            try {
                if (!Desktop.isDesktopSupported()) {
                    throw new IOException("Opening websites is not supported on this system.");
                }
                Desktop desktop = Desktop.getDesktop();
                if (!desktop.isSupported(Desktop.Action.BROWSE)) {
                    throw new IOException("Opening websites is not supported on this system.");
                }
                desktop.browse(uri);
            } catch (IOException | IllegalArgumentException | UnsupportedOperationException | SecurityException ex) {
                SwingUtilities.invokeLater(() -> JOptionPane.showMessageDialog(
                        parent, "Could not open " + uri + ": " + ex.getMessage(),
                        "Error", JOptionPane.ERROR_MESSAGE));
            }
        });
    }

    static JList<Path> createFolderList(DefaultListModel<Path> model) {
        JList<Path> folderList = new JList<>(model) {
            @Override
            public int getNextMatch(String prefix, int startIndex, Position.Bias bias) {
                if (prefix == null) {
                    throw new IllegalArgumentException("Prefix cannot be null.");
                }
                int max = getModel().getSize();
                if (startIndex < 0 || startIndex >= max) {
                    throw new IllegalArgumentException("Invalid start index: " + startIndex);
                }
                String upperPrefix = prefix.toUpperCase();
                int increment = bias == Position.Bias.Forward ? 1 : -1;
                int index = startIndex;
                do {
                    Path element = getModel().getElementAt(index);
                    if (element != null && formatFolder(element).toUpperCase().startsWith(upperPrefix)) {
                        return index;
                    }
                    index = (index + increment + max) % max;
                } while (index != startIndex);
                return -1;
            }
        };
        folderList.setSelectionMode(ListSelectionModel.MULTIPLE_INTERVAL_SELECTION);
        folderList.setCellRenderer(createFolderCellRenderer());
        return folderList;
    }

    static ListCellRenderer<? super Path> createFolderCellRenderer() {
        return new DefaultListCellRenderer() {
            @Override
            public Component getListCellRendererComponent(
                    JList<?> list, Object value, int index, boolean isSelected, boolean cellHasFocus) {
                Object rendered = value instanceof Path path ? formatFolder(path) : value;
                return super.getListCellRendererComponent(list, rendered, index, isSelected, cellHasFocus);
            }
        };
    }

    static String formatFolder(Path folder) {
        return formatPath(folder, null);
    }

    static String formatPath(Path path, Path searchRoot) {
        Path normalized = path.toAbsolutePath().normalize();
        String first = formatSegment(normalized);
        if (first.isEmpty()) {
            return normalized.toString();
        }
        StringBuilder label = new StringBuilder(first);
        Path root = searchRoot != null ? searchRoot.toAbsolutePath().normalize() : null;
        for (Path parent = normalized.getParent();
                parent != null && (root == null || parent.startsWith(root));
                parent = parent.getParent()) {
            String segment = formatSegment(parent);
            if (!segment.isEmpty()) {
                label.append(" | ").append(segment);
            }
        }
        return label.toString();
    }

    private static String formatSegment(Path path) {
        Path fileName = path.getFileName();
        if (fileName != null) {
            return fileName.toString();
        }
        String text = path.toString();
        int end = text.length();
        while (end > 0 && (text.charAt(end - 1) == '\\' || text.charAt(end - 1) == '/')) {
            end--;
        }
        return text.substring(0, end);
    }

    private void showSearchHelp() {
        JTextArea text = new JTextArea("""
                INDEXING

                Use + to add folders, select one or more with Ctrl or Shift, and press # to create or update their indexes. Each folder has its own progress window. Lucs scans the selected folder and its subfolders, excluding any .lucs directories, and stores the index in a hidden .lucs folder inside the selected folder.

                Lucs extracts text from supported PDF, Microsoft Office and OpenDocument/OpenOffice files (including .odt, .ods, .odp and .odg), and text or code files such as .txt, .md, .htm, .html, .php, .phtml, .java, .py and .log. Base (.odb) forms and reports can contain searchable text, but database table data is not read. Encrypted documents are reported as errors.

                HTML markup, scripts and styles are excluded; whitespace sequences in extracted text are replaced by a single space. Unsupported files are skipped. The original files are not changed.

                Indexing reads multiple documents in parallel. On later runs, new files and files whose size or modification time changed are indexed; unchanged files are skipped and deleted entries are removed. Changes preserving both size and modification time are not detected. If either attribute changes during extraction, its error is reported; retry indexing to process it.

                The progress window shows created, modified, deleted, unchanged and failed counts. If a file cannot be read, its error is shown and indexing continues. Stop requests cancellation: already processed changes are kept, in-progress work may finish, and unseen files are not removed from the index.

                SEARCHING

                Select one or more indexed folders and enter a query. Use # to create or update an index first. Search uses the most recently indexed file names and extracted text; reindex to pick up changes. Results are ordered by Lucene's BM25 relevance score; use Load more to see further results. Double-click a result with the left mouse button to open the document in the default application, or double-click with the right mouse button to open its folder in the system file manager with the file selected.

                BASIC TERMS AND PHRASES

                lucene database         Both terms must match.
                "search engine"         The analyzed words must appear together in order.
                "rock OR roll"         OR inside quotes is part of the phrase.

                Separate ordinary terms in the search box are combined with AND. Inside a grouped Lucene expression, terms without explicit operators use OR. Text is analyzed into terms, so punctuation and letter case are not matched as an exact whole string.

                BOOLEAN OPERATORS AND GROUPS

                lucene AND search       Both clauses must match.
                lucene OR database      Either clause may match.
                lucene AND NOT database Exclude documents matching database.
                (lucene OR database) AND search

                AND, OR and NOT must be uppercase. You can also use & or && for AND, | or || for OR, and ! for NOT. A negative clause needs a positive clause. Use parentheses to make grouping explicit.

                SEARCHABLE FIELDS

                CONTENT:lucene          Search extracted document text.
                FILE_NAME:report*       Search the file name.
                CONTENT:"search engine" Search for a phrase in the text.

                Field names are case-sensitive. Without a field, the search uses both file name and content. File names and content are analyzed into terms, so a field search is not an exact whole-file-name comparison.

                ADVANCED SYNTAX

                CONTENT:search*         * matches zero or more characters.
                CONTENT:te?t            ? matches one character.
                CONTENT:lucene~1        Fuzzy match with up to one character edit.
                CONTENT:"search engine"~2  Allow up to two positions of phrase movement.
                CONTENT:[apple TO banana]  Inclusive lexicographic term range.
                lucene^2 OR database    Increase the relevance weight of lucene.

                Escape Lucene special characters with a backslash, for example \\( to treat a parenthesis as query text instead of grouping. The analyzer can discard punctuation. Quoted phrases preserve characters such as & and | rather than treating them as Boolean shortcuts. Invalid queries are reported as errors.
                """);
        text.setEditable(false);
        text.setLineWrap(true);
        text.setWrapStyleWord(true);
        text.setFont(UIManager.getFont("Label.font"));
        text.getAccessibleContext().setAccessibleName("Indexing and search help");
        text.setCaretPosition(0);

        JDialog dialog = new JDialog(this, "Indexing and search help", true);
        dialog.setDefaultCloseOperation(JDialog.DISPOSE_ON_CLOSE);
        JPanel content = new JPanel(new BorderLayout(0, WindowConfig.GAP));
        content.setBorder(BorderFactory.createEmptyBorder(
                WindowConfig.PADDING, WindowConfig.PADDING, WindowConfig.PADDING, WindowConfig.PADDING));
        content.add(new JScrollPane(text), BorderLayout.CENTER);
        JButton close = new JButton("Close");
        close.addActionListener(e -> dialog.dispose());
        close.registerKeyboardAction(e -> dialog.dispose(), KeyStroke.getKeyStroke("ESCAPE"),
                JComponent.WHEN_IN_FOCUSED_WINDOW);
        JPanel bottom = new JPanel(new FlowLayout(FlowLayout.RIGHT, 0, 0));
        bottom.add(close);
        content.add(bottom, BorderLayout.SOUTH);
        content.setPreferredSize(new Dimension(700, 500));
        dialog.setContentPane(content);
        dialog.pack();
        WindowConfig.track(dialog, "searchHelp");
        dialog.setVisible(true);
    }

    private void addFolder() {
        JFileChooser chooser = new JFileChooser();
        chooser.setFileSelectionMode(JFileChooser.DIRECTORIES_ONLY);
        chooser.setMultiSelectionEnabled(true);
        if (chooser.showOpenDialog(this) == JFileChooser.APPROVE_OPTION) {
            boolean changed = false;
            for (java.io.File file : chooser.getSelectedFiles()) {
                Path path = file.toPath().toAbsolutePath().normalize();
                if (!model.contains(path)) {
                    model.addElement(path);
                    changed = true;
                }
            }
            if (changed) {
                savePaths();
            }
        }
    }

    private void removeSelected() {
        int[] selected = list.getSelectedIndices();
        if (selected.length > 0) {
            for (int i = selected.length - 1; i >= 0; i--) {
                model.remove(selected[i]);
            }
            savePaths();
        }
    }

    private void loadPaths() {
        Path file = Path.of(PATHS_FILE);
        if (!java.nio.file.Files.exists(file)) {
            return;
        }
        try {
            for (String line : java.nio.file.Files.readAllLines(file, java.nio.charset.StandardCharsets.UTF_8)) {
                String text = line.trim();
                if (!text.isEmpty()) {
                    Path path = Path.of(text).toAbsolutePath().normalize();
                    if (!model.contains(path)) {
                        model.addElement(path);
                    }
                }
            }
        } catch (java.io.IOException | java.nio.file.InvalidPathException ex) {
            JOptionPane.showMessageDialog(this, "Could not read " + PATHS_FILE + ": " + ex.getMessage(),
                    "Error", JOptionPane.ERROR_MESSAGE);
        }
    }

    private void savePaths() {
        List<String> lines = new ArrayList<>();
        for (int i = 0; i < model.size(); i++) {
            lines.add(model.get(i).toString());
        }
        try {
            java.nio.file.Files.write(Path.of(PATHS_FILE), lines, java.nio.charset.StandardCharsets.UTF_8);
        } catch (java.io.IOException ex) {
            JOptionPane.showMessageDialog(this, "Could not save " + PATHS_FILE + ": " + ex.getMessage(),
                    "Error", JOptionPane.ERROR_MESSAGE);
        }
    }

    private void indexSelected() {
        List<Path> folders = list.getSelectedValuesList();
        if (folders.isEmpty()) {
            JOptionPane.showMessageDialog(this, "Select one or more folders from the list.");
            return;
        }
        List<Path> alreadyIndexing = folders.stream().filter(indexing::contains).toList();
        folders.stream().filter(folder -> !indexing.contains(folder)).forEach(this::startIndexing);
        if (!alreadyIndexing.isEmpty()) {
            JOptionPane.showMessageDialog(this, "Already indexing:\n" + formatFolders(alreadyIndexing),
                    "Indexing in progress", JOptionPane.INFORMATION_MESSAGE);
        }
    }

    private void startIndexing(Path folder) {
        if (!indexing.add(folder)) {
            return;
        }
        IndexMonitor monitor = new IndexMonitor(this, folder);
        monitor.setVisible(true);
        startWorker(new SwingWorker<Lucs.IndexStats, Void>() {
            @Override
            protected Lucs.IndexStats doInBackground() throws Exception {
                return Lucs.indexFolder(folder, monitor);
            }

            @Override
            protected void done() {
                indexing.remove(folder);
                try {
                    get();
                    monitor.ended();
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    monitor.onError(folder.toString(), ex);
                    monitor.ended();
                } catch (ExecutionException ex) {
                    monitor.onError(folder.toString(), ex);
                    monitor.ended();
                }
            }
        });
    }

    private void search() {
        List<Path> folders = list.getSelectedValuesList();
        if (folders.isEmpty()) {
            JOptionPane.showMessageDialog(this, "Select one or more folders from the list.");
            return;
        }
        String text = searchField.getText().trim();
        if (text.isEmpty()) {
            JOptionPane.showMessageDialog(this, "Enter search terms.");
            return;
        }
        String[] keys = Lucs.splitSearchText(text);
        List<Path> notIndexed = new ArrayList<>();
        for (Path folder : folders) {
            if (!java.nio.file.Files.exists(folder.resolve(Lucs.INDEX_DIR_NAME).resolve(Lucs.DB_FILE_NAME))) {
                notIndexed.add(folder);
            } else {
                searchFolder(folder, text, keys);
            }
        }
        if (!notIndexed.isEmpty()) {
            JOptionPane.showMessageDialog(this, "Index these folders before searching:\n" + formatFolders(notIndexed),
                    "Folders not indexed", JOptionPane.INFORMATION_MESSAGE);
        }
    }

    private static String formatFolders(List<Path> folders) {
        return String.join("\n", folders.stream().map(Path::toString).toList());
    }

    private void searchFolder(Path folder, String text, String[] keys) {
        startWorker(new SwingWorker<List<Lucs.SearchResult>, Void>() {
            @Override
            protected List<Lucs.SearchResult> doInBackground() throws Exception {
                return Lucs.searchFolderPage(folder, 0, SEARCH_PAGE_SIZE + 1, keys);
            }

            @Override
            protected void done() {
                try {
                    List<Lucs.SearchResult> results = get();
                    if (results.isEmpty()) {
                        JOptionPane.showMessageDialog(LucsGUI.this, "No files found in " + folder + ".",
                                "No results for: " + text, JOptionPane.INFORMATION_MESSAGE);
                    } else {
                        showResults(results, text, folder, keys);
                    }
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    JOptionPane.showMessageDialog(LucsGUI.this, "Search interrupted for " + folder,
                            "Error", JOptionPane.ERROR_MESSAGE);
                } catch (ExecutionException ex) {
                    JOptionPane.showMessageDialog(LucsGUI.this, "Search failed for " + folder + ": " + ex.getCause(),
                            "Error", JOptionPane.ERROR_MESSAGE);
                }
            }
        });
    }

    static void startWorker(SwingWorker<?, ?> worker) {
        Thread.ofVirtual().name("lucs-folder-operation").start(worker);
    }

    private void showResults(
            List<Lucs.SearchResult> firstPage, String query, Path folder, String[] keys) {
        List<Lucs.SearchResult> loaded = new ArrayList<>();
        DefaultListModel<String> resultModel = new DefaultListModel<>();
        int firstPageSize = Math.min(firstPage.size(), SEARCH_PAGE_SIZE);
        for (int i = 0; i < firstPageSize; i++) {
            addResult(firstPage.get(i), folder, loaded, resultModel);
        }
        JFrame resultsWindow = new JFrame(formatSearchTitle(query, folder));
        JList<String> view = createResultList(
                resultModel,
                loaded,
                path -> openPath(resultsWindow, path),
                path -> openFileLocation(resultsWindow, path));

        JLabel status = new JLabel();
        JButton loadMore = new JButton();
        updateSearchStatus(status, loadMore, loaded.size(), firstPage.size() > SEARCH_PAGE_SIZE);
        loadMore.addActionListener(e ->
                loadMoreResults(folder, keys, loaded, resultModel, status, loadMore));

        JPanel content = new JPanel(new BorderLayout(0, WindowConfig.GAP));
        content.add(new JScrollPane(view), BorderLayout.CENTER);
        JPanel bottom = new JPanel(new BorderLayout(WindowConfig.GAP, 0));
        bottom.add(status, BorderLayout.CENTER);
        bottom.add(loadMore, BorderLayout.EAST);
        content.add(bottom, BorderLayout.SOUTH);
        content.setBorder(BorderFactory.createEmptyBorder(
                WindowConfig.PADDING, WindowConfig.PADDING, WindowConfig.PADDING, WindowConfig.PADDING));
        content.setPreferredSize(new Dimension(700, 340));

        resultsWindow.setDefaultCloseOperation(JFrame.DISPOSE_ON_CLOSE);
        resultsWindow.setContentPane(content);
        resultsWindow.pack();
        WindowConfig.track(resultsWindow, "results");
        resultsWindow.setVisible(true);
    }

    static String formatSearchTitle(String query, Path folder) {
        Path folderName = folder.getFileName();
        return "Search \"" + query + "\" on " + (folderName == null ? folder : folderName);
    }

    static JList<String> createResultList(
            DefaultListModel<String> resultModel,
            List<Lucs.SearchResult> loaded,
            Consumer<Path> openAction,
            Consumer<Path> openLocationAction) {
        JList<String> view = new JList<>(resultModel);
        view.addMouseListener(new MouseAdapter() {
            @Override
            public void mousePressed(MouseEvent e) {
                if (SwingUtilities.isRightMouseButton(e)) {
                    int index = resultIndexAt(view, loaded.size(), e.getPoint());
                    if (index >= 0) {
                        view.setSelectedIndex(index);
                    }
                }
            }

            @Override
            public void mouseClicked(MouseEvent e) {
                if (e.getClickCount() != 2) {
                    return;
                }
                int index = resultIndexAt(view, loaded.size(), e.getPoint());
                if (index < 0) {
                    return;
                }
                if (SwingUtilities.isLeftMouseButton(e)) {
                    view.setSelectedIndex(index);
                    openAction.accept(loaded.get(index).file());
                } else if (SwingUtilities.isRightMouseButton(e)) {
                    view.setSelectedIndex(index);
                    openLocationAction.accept(loaded.get(index).file());
                }
            }
        });
        return view;
    }

    private static int resultIndexAt(JList<?> view, int itemCount, Point point) {
        int index = view.locationToIndex(point);
        if (index < 0 || index >= itemCount) {
            return -1;
        }
        Rectangle bounds = view.getCellBounds(index, index);
        return bounds != null && bounds.contains(point) ? index : -1;
    }

    private static void addResult(
            Lucs.SearchResult result, Path searchRoot,
            List<Lucs.SearchResult> loaded, DefaultListModel<String> model) {
        loaded.add(result);
        model.addElement(String.format("[%.4f]: %s",
                result.score(), formatPath(result.file(), searchRoot)));
    }

    private static void updateSearchStatus(JLabel status, JButton loadMore, int loaded, boolean hasMore) {
        status.setText("Showing " + loaded + " results");
        loadMore.setText(hasMore ? "Load more" : "All results loaded");
        loadMore.setEnabled(hasMore);
    }

    private void loadMoreResults(
            Path folder,
            String[] keys,
            List<Lucs.SearchResult> loaded,
            DefaultListModel<String> model,
            JLabel status,
            JButton loadMore) {
        int offset = loaded.size();
        loadMore.setEnabled(false);
        loadMore.setText("Loading...");
        startWorker(new SwingWorker<List<Lucs.SearchResult>, Void>() {
            @Override
            protected List<Lucs.SearchResult> doInBackground() throws Exception {
                return Lucs.searchFolderPage(folder, offset, SEARCH_PAGE_SIZE + 1, keys);
            }

            @Override
            protected void done() {
                try {
                    List<Lucs.SearchResult> page = get();
                    int pageSize = Math.min(page.size(), SEARCH_PAGE_SIZE);
                    for (int i = 0; i < pageSize; i++) {
                        addResult(page.get(i), folder, loaded, model);
                    }
                    updateSearchStatus(status, loadMore, loaded.size(), page.size() > SEARCH_PAGE_SIZE);
                } catch (Exception ex) {
                    Throwable cause = ex.getCause() != null ? ex.getCause() : ex;
                    loadMore.setText("Load more");
                    loadMore.setEnabled(true);
                    JOptionPane.showMessageDialog(LucsGUI.this, "Could not load more results: "
                            + cause.getMessage(), "Error", JOptionPane.ERROR_MESSAGE);
                }
            }
        });
    }

    private void openPath(Path path) {
        openPath(this, path);
    }

    private static void openPath(Component parent, Path path) {
        Thread.ofVirtual().name("lucs-open-path").start(() -> {
            try {
                Path normalized = path.toAbsolutePath().normalize();
                if (!Files.exists(normalized)) {
                    throw new IOException("File does not exist.");
                }
                if (!Desktop.isDesktopSupported()) {
                    throw new IOException("Opening files is not supported on this system.");
                }
                Desktop desktop = Desktop.getDesktop();
                if (!desktop.isSupported(Desktop.Action.OPEN)) {
                    throw new IOException("Opening files is not supported on this system.");
                }
                desktop.open(normalized.toFile());
            } catch (IOException | IllegalArgumentException | UnsupportedOperationException | SecurityException ex) {
                SwingUtilities.invokeLater(() -> JOptionPane.showMessageDialog(
                        parent, "Could not open " + path + ": " + ex.getMessage(),
                        "Error", JOptionPane.ERROR_MESSAGE));
            }
        });
    }

    private static void openFileLocation(Component parent, Path path) {
        Thread.ofVirtual().name("lucs-open-location").start(() -> {
            try {
                revealFileInExplorer(path);
            } catch (IOException | IllegalArgumentException | UnsupportedOperationException | SecurityException ex) {
                SwingUtilities.invokeLater(() -> JOptionPane.showMessageDialog(
                        parent, "Could not open folder for " + path + ": " + ex.getMessage(),
                        "Error", JOptionPane.ERROR_MESSAGE));
            }
        });
    }

    static void revealFileInExplorer(Path path) throws IOException {
        Path normalized = path.toAbsolutePath().normalize();
        if (!Files.exists(normalized)) {
            throw new IOException("File does not exist.");
        }
        if (Desktop.isDesktopSupported()) {
            Desktop desktop = Desktop.getDesktop();
            if (desktop.isSupported(Desktop.Action.BROWSE_FILE_DIR)) {
                desktop.browseFileDirectory(normalized.toFile());
                return;
            }
        }
        String osName = System.getProperty("os.name", "");
        List<String> command = buildSelectFileCommand(normalized, osName);
        if (!command.isEmpty()) {
            if (isLinuxOrUnix(osName)) {
                if (runSelectCommandWithCheck(command)) {
                    return;
                }
            } else {
                new ProcessBuilder(command).start();
                return;
            }
        }
        Path parentDir = normalized.getParent();
        if (parentDir != null && Desktop.isDesktopSupported()) {
            Desktop desktop = Desktop.getDesktop();
            if (desktop.isSupported(Desktop.Action.OPEN)) {
                desktop.open(parentDir.toFile());
                return;
            }
        }
        throw new IOException("Opening file location is not supported on this system.");
    }

    static List<String> buildSelectFileCommand(Path file, String osName) {
        Path normalized = file.toAbsolutePath().normalize();
        String os = osName == null ? "" : osName.toLowerCase(Locale.ROOT);
        if (os.contains("win")) {
            String target = normalized.toString();
            String quotedTarget = target.indexOf('"') < 0 ? "\"" + target + "\"" : target;
            return List.of("explorer.exe", "/select,", quotedTarget);
        }
        if (os.contains("mac") || os.contains("darwin")) {
            return List.of("open", "-R", normalized.toString());
        }
        if (isLinuxOrUnix(os)) {
            String fileUri = normalized.toUri().toString().replace(",", "%2C");
            return List.of(
                    "dbus-send",
                    "--session",
                    "--print-reply",
                    "--dest=org.freedesktop.FileManager1",
                    "--type=method_call",
                    "/org/freedesktop/FileManager1",
                    "org.freedesktop.FileManager1.ShowItems",
                    "array:string:" + fileUri,
                    "string:");
        }
        return List.of();
    }

    private static boolean isLinuxOrUnix(String osName) {
        String os = osName == null ? "" : osName.toLowerCase(Locale.ROOT);
        return os.contains("nux") || os.contains("nix") || os.contains("aix") || os.contains("bsd");
    }

    private static boolean runSelectCommandWithCheck(List<String> command) {
        try {
            Process process = new ProcessBuilder(command)
                    .redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .start();
            if (!process.waitFor(3, TimeUnit.SECONDS)) {
                return true;
            }
            return process.exitValue() == 0;
        } catch (IOException ex) {
            return false;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /**
     * Installs the FlatLaf look and feel and schedules the main window to be
     * shown on the Swing event-dispatch thread.
     */
    public static void launch() {
        SwingUtilities.invokeLater(() -> {
            try {
                FlatLightLaf.setup();
            } catch (Exception ex) {
                java.util.logging.Logger.getLogger(LucsGUI.class.getName())
                        .log(java.util.logging.Level.WARNING, 
                             "FlatLaf setup failed, using default look and feel", ex);
            }
            new LucsGUI().setVisible(true);
        });
    }

    /**
     * Launches the graphical interface.
     *
     * @param args unused command-line arguments
     */
    public static void main(String[] args) {
        launch();
    }
}
