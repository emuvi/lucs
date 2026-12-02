package br.com.pointel.lucs;

import java.awt.BorderLayout;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.Window;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Path;
import javax.swing.BorderFactory;
import javax.swing.DefaultListModel;
import javax.swing.JButton;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JList;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JProgressBar;
import javax.swing.JScrollPane;
import javax.swing.JTextArea;
import javax.swing.SwingUtilities;

/**
 * Non-modal Swing window that displays the progress and outcome of an indexing run.
 *
 * <p>Observer callbacks update this window on the Swing event-dispatch thread.
 * Use the Stop button to request cancellation; completed changes are retained.
 */
public class IndexMonitor extends JFrame implements Lucs.IndexObserver {

    private final DefaultListModel<String> log = new DefaultListModel<>();
    private final JList<String> logList = new JList<>(log);
    private final JLabel counters = new JLabel("Starting...");
    private final JProgressBar bar = new JProgressBar();
    private final JButton close = new JButton("Close");
    private final JButton stop = new JButton("Stop");
    private final JButton showErrors = new JButton("View errors");
    private final JTextArea errors = new JTextArea(20, 70);
    private volatile boolean cancelRequested;
    private int created, modified, deleted, unchanged, failed;

    /**
     * Creates a monitor for an indexing run. The caller should show the window
     * on the Swing event-dispatch thread and pass this instance as the
     * {@link Lucs.IndexObserver}.
     *
     * @param owner  parent window
     * @param folder folder being indexed
     */
    public IndexMonitor(Window owner, Path folder) {
        super("Indexing " + folder.getFileName());
        setDefaultCloseOperation(DISPOSE_ON_CLOSE);

        bar.setIndeterminate(true);
        close.setEnabled(false);
        close.addActionListener(e -> dispose());
        errors.setEditable(false);
        showErrors.setVisible(false);
        showErrors.addActionListener(e -> {
            errors.setCaretPosition(0);
            JOptionPane.showMessageDialog(this, new JScrollPane(errors), "Indexing errors",
                    JOptionPane.ERROR_MESSAGE);
        });
        stop.addActionListener(e -> {
            cancelRequested = true;
            stop.setEnabled(false);
            append("Stopping...");
        });

        JPanel top = new JPanel(new BorderLayout(0, WindowConfig.GAP));
        top.add(counters, BorderLayout.NORTH);
        top.add(bar, BorderLayout.SOUTH);
        JPanel bottom = new JPanel(new FlowLayout(FlowLayout.CENTER, WindowConfig.GAP, 0));
        bottom.add(stop);
        bottom.add(showErrors);
        bottom.add(close);

        JPanel content = new JPanel(new BorderLayout(0, WindowConfig.GAP));
        content.setBorder(BorderFactory.createEmptyBorder(
                WindowConfig.PADDING, WindowConfig.PADDING, WindowConfig.PADDING, WindowConfig.PADDING));
        content.add(top, BorderLayout.NORTH);
        content.add(new JScrollPane(logList), BorderLayout.CENTER);
        content.add(bottom, BorderLayout.SOUTH);
        setContentPane(content);
        setPreferredSize(new Dimension(640, 420));
        pack();
        WindowConfig.track(this, "indexMonitor", owner);
    }

    private void updateCounters() {
        if (!isDisplayable()) return;
        counters.setText(String.format("Created: %d  Modified: %d  Deleted: %d  Unchanged: %d  Failed: %d",
                created, modified, deleted, unchanged, failed));
    }

    private void append(String line) {
        if (!isDisplayable()) return;
        log.addElement(line);
        logList.ensureIndexIsVisible(log.size() - 1);
    }

    private void finished(String message) {
        if (!isDisplayable()) return;
        bar.setIndeterminate(false);
        bar.setValue(bar.getMaximum());
        close.setEnabled(true);
        stop.setEnabled(false);
        append(message);
    }

    /** {@inheritDoc} */
    @Override
    public boolean isCancelled() {
        return cancelRequested;
    }

    /** {@inheritDoc} */
    @Override
    public void onCancel(Lucs.IndexStats stats) {
        SwingUtilities.invokeLater(() -> {
            if (isDisplayable()) {
                finished("Stopped by user. Files processed so far were kept in the index.");
            }
        });
    }

    /** {@inheritDoc} */
    @Override
    public void onStart(Path folder) {
        SwingUtilities.invokeLater(() -> {
            if (isDisplayable()) {
                append("Started: " + folder);
            }
        });
    }

    /** {@inheritDoc} */
    @Override
    public void onFile(String relativePath, Lucs.IndexAction action) {
        SwingUtilities.invokeLater(() -> {
            if (!isDisplayable()) return;
            switch (action) {
                case CREATED -> created++;
                case MODIFIED -> modified++;
                case DELETED -> deleted++;
                case UNCHANGED -> unchanged++;
                case FAILED -> failed++;
            }
            updateCounters();
            if (action != Lucs.IndexAction.UNCHANGED) {
                append(action + "  " + relativePath);
            }
        });
    }

    /** {@inheritDoc} */
    @Override
    public void onError(String relativePath, Exception error) {
        SwingUtilities.invokeLater(() -> {
            if (!isDisplayable()) return;
            StringWriter trace = new StringWriter();
            error.printStackTrace(new PrintWriter(trace));
            errors.append("Error on " + relativePath + ":\n" + trace + "\n");
            showErrors.setVisible(true);
            append("Error on " + relativePath + ": " + error);
        });
    }

    /** {@inheritDoc} */
    @Override
    public void onFinish(Lucs.IndexStats stats) {
        SwingUtilities.invokeLater(() -> {
            if (isDisplayable()) {
                finished("Finished.");
            }
        });
    }

    /**
     * Closes a successful monitor with no errors, or leaves it open for review.
     * Cancellation and fatal errors leave the monitor open.
     *
     * @param completed whether the worker completed without a fatal error
     */
    public void ended(boolean completed) {
        SwingUtilities.invokeLater(() -> {
            if (!isDisplayable()) return;
            bar.setIndeterminate(false);
            stop.setEnabled(false);
            close.setEnabled(true);
            if (completed && !cancelRequested && errors.getDocument().getLength() == 0) {
                dispose();
            }
        });
    }

    /**
     * Enables closing after a worker ends without automatically closing the monitor.
     */
    public void ended() {
        ended(false);
    }
}
