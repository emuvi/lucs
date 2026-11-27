package br.com.pointel.lucs;

import com.formdev.flatlaf.FlatLightLaf;
import java.awt.BorderLayout;
import java.awt.Desktop;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import javax.swing.BorderFactory;
import javax.swing.DefaultListModel;
import javax.swing.JButton;
import javax.swing.JFileChooser;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JList;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JTextField;
import javax.swing.ListSelectionModel;
import javax.swing.SwingUtilities;
import javax.swing.SwingWorker;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.util.concurrent.ExecutionException;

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

    private final DefaultListModel<Path> model = new DefaultListModel<>();
    private final JList<Path> list = new JList<>(model);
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
        JButton search = new JButton("Search");
        add.addActionListener(e -> addFolder());
        remove.addActionListener(e -> removeSelected());
        index.addActionListener(e -> indexSelected());
        search.addActionListener(e -> search());
        searchField.addActionListener(e -> search());

        JPanel top = new JPanel(new BorderLayout(WindowConfig.GAP, 0));
        JPanel leftButtons = new JPanel(new FlowLayout(FlowLayout.LEFT, WindowConfig.GAP, 0));
        leftButtons.add(add);
        leftButtons.add(remove);
        leftButtons.add(index);
        top.add(leftButtons, BorderLayout.WEST);
        top.add(searchField, BorderLayout.CENTER);
        top.add(search, BorderLayout.EAST);

        list.setSelectionMode(ListSelectionModel.MULTIPLE_INTERVAL_SELECTION);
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
                monitor.ended();
                try {
                    get();
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    JOptionPane.showMessageDialog(LucsGUI.this, "Indexing interrupted: " + folder,
                            "Error", JOptionPane.ERROR_MESSAGE);
                } catch (ExecutionException ex) {
                    JOptionPane.showMessageDialog(LucsGUI.this,
                            "Indexing failed for " + folder + ": " + ex.getCause(),
                            "Error", JOptionPane.ERROR_MESSAGE);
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
        String[] keys = text.split("\\s+(?=(?:[^\"]*\"[^\"]*\")*[^\"]*$)");
        List<Path> notIndexed = new ArrayList<>();
        for (Path folder : folders) {
            if (!java.nio.file.Files.exists(folder.resolve(Lucs.INDEX_DIR_NAME).resolve(Lucs.DB_FILE_NAME))) {
                notIndexed.add(folder);
            } else {
                searchFolder(folder, text, keys, folders.size() > 1);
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

    private void searchFolder(Path folder, String text, String[] keys, boolean multipleFolders) {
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
                        showResults(results, text, folder, keys, multipleFolders);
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
            List<Lucs.SearchResult> firstPage, String query, Path folder, String[] keys, boolean multipleFolders) {
        List<Lucs.SearchResult> loaded = new ArrayList<>();
        DefaultListModel<String> resultModel = new DefaultListModel<>();
        int firstPageSize = Math.min(firstPage.size(), SEARCH_PAGE_SIZE);
        for (int i = 0; i < firstPageSize; i++) {
            addResult(firstPage.get(i), folder, loaded, resultModel);
        }
        JList<String> view = new JList<>(resultModel);
        view.addMouseListener(new MouseAdapter() {
            @Override
            public void mouseClicked(MouseEvent e) {
                if (e.getClickCount() == 2) {
                    int index = view.locationToIndex(e.getPoint());
                    if (index >= 0 && view.getCellBounds(index, index).contains(e.getPoint())) {
                        openPath(loaded.get(index).file());
                    }
                }
            }
        });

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

        JFrame resultsWindow = new JFrame("Search: " + query + (multipleFolders ? " - " + folder : ""));
        resultsWindow.setDefaultCloseOperation(JFrame.DISPOSE_ON_CLOSE);
        resultsWindow.setContentPane(content);
        resultsWindow.pack();
        WindowConfig.track(resultsWindow, "results");
        resultsWindow.setVisible(true);
    }

    private static void addResult(
            Lucs.SearchResult result, Path searchRoot,
            List<Lucs.SearchResult> loaded, DefaultListModel<String> model) {
        loaded.add(result);
        Path file = result.file();
        StringBuilder label = new StringBuilder(String.format("[%.4f]: %s ",
                result.score(), file.getFileName()));
        Path root = searchRoot.toAbsolutePath().normalize();
        for (Path parent = file.getParent();
                parent != null && parent.startsWith(root);
                parent = parent.getParent()) {
            if (parent.getFileName() != null) {
                label.append(" | ").append(parent.getFileName());
            }
        }
        model.addElement(label.toString());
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
        try {
            if (!Desktop.isDesktopSupported()) {
                throw new IOException("Opening files is not supported on this system.");
            }
            Desktop desktop = Desktop.getDesktop();
            if (!desktop.isSupported(Desktop.Action.OPEN)) {
                throw new IOException("Opening files is not supported on this system.");
            }
            desktop.open(path.toFile());
        } catch (IOException | UnsupportedOperationException | SecurityException ex) {
            JOptionPane.showMessageDialog(this, "Could not open " + path + ": " + ex.getMessage(),
                    "Error", JOptionPane.ERROR_MESSAGE);
        }
    }

    /**
     * Installs the FlatLaf look and feel and schedules the main window to be
     * shown on the Swing event-dispatch thread.
     */
    public static void launch() {
        FlatLightLaf.setup();
        SwingUtilities.invokeLater(() -> new LucsGUI().setVisible(true));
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
