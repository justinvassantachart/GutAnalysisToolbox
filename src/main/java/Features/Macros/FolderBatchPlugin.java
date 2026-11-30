package Features.Macros;

import ij.IJ;
import ij.plugin.PlugIn;

import javax.swing.*;
import javax.swing.border.EmptyBorder;
import javax.swing.table.AbstractTableModel;
import java.awt.*;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.awt.image.BufferedImage;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.function.Consumer;

/** Fiji entry point for the MacroFork folder workflow. */
public final class FolderBatchPlugin implements PlugIn {
    private static BatchDialog current;

    @Override public void run(String ignored) {
        SwingUtilities.invokeLater(() -> {
            if (current != null && current.isDisplayable()) {
                current.toFront();
                return;
            }
            String problem = FolderBatchRun.availability();
            if (problem != null) {
                IJ.error("Batch from Folder", problem);
                return;
            }
            try {
                current = new BatchDialog(FolderBatchRun.installedSettings());
                current.setVisible(true);
            } catch (Exception e) {
                IJ.error("Batch from Folder", FolderBatchImages.message(e));
            }
        });
    }

    private static final class BatchDialog extends JDialog {
        private final JButton choose = new JButton("Choose Folder…");
        private final JTextField folderPath = new JTextField();
        private final JButton preview = new JButton("Preview Detections");
        private final JButton run = new JButton("Run Batch");
        private final JButton advanced = new JButton("Advanced…");
        private final JButton openOutput = new JButton("Open Results Folder");
        private final JButton stop = new JButton("Stop After Current File");
        private final JLabel state = new JLabel("Choose a folder with calibrated TIFF or Zeiss LSM images.");
        private final JLabel channelHint = new JLabel("Choose the channel containing Hu or HuC/D.");
        private final JLabel detection = new JLabel("Run a preview to see the detections.", SwingConstants.CENTER);
        private final JPanel channelCards = new JPanel(new FlowLayout(FlowLayout.LEFT, 10, 8));
        private final JTabbedPane previews = new JTabbedPane();
        private final JProgressBar progress = new JProgressBar();
        private final FileTable fileTable = new FileTable();
        private final JTable files = new JTable(fileTable);
        private final Map<Integer, FolderBatchRun.Row> outcomes = new HashMap<>();
        private List<FolderBatchImages.Entry> entries = List.of();
        private FolderBatchImages.Entry representative;
        private Path input;
        private Path output;
        private int channel;
        private boolean busy;
        private boolean running;
        private boolean previewAccepted;
        private volatile boolean stopRequested;
        private FolderBatchRun.Settings settings;

        BatchDialog(FolderBatchRun.Settings settings) {
            super(IJ.getInstance(), "Analyse Neurons · Batch from Folder [MacroFork]", false);
            this.settings = settings;
            setDefaultCloseOperation(DO_NOTHING_ON_CLOSE);
            addWindowListener(new WindowAdapter() {
                @Override public void windowClosing(WindowEvent event) {
                    if (!busy) dispose();
                }
            });

            JPanel content = new JPanel(new BorderLayout(0, 12));
            content.setBorder(new EmptyBorder(14, 16, 12, 16));
            setContentPane(content);
            JPanel folder = new JPanel(new BorderLayout(8, 0));
            folderPath.setEditable(false);
            folder.add(choose, BorderLayout.WEST);
            folder.add(folderPath, BorderLayout.CENTER);
            folder.add(advanced, BorderLayout.EAST);
            content.add(folder, BorderLayout.NORTH);

            files.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
            files.setFillsViewportHeight(true);
            files.getColumnModel().getColumn(0).setPreferredWidth(310);
            files.getColumnModel().getColumn(1).setPreferredWidth(95);
            files.getColumnModel().getColumn(2).setPreferredWidth(65);
            files.getColumnModel().getColumn(3).setPreferredWidth(310);
            files.getSelectionModel().addListSelectionListener(event -> {
                if (!event.getValueIsAdjusting() && !busy && files.getSelectedRow() >= 0) {
                    FolderBatchImages.Entry selected = entries.get(files.getSelectedRow());
                    if (selected != representative && selected.problem == null) selectRepresentative(selected);
                }
            });
            JPanel channels = new JPanel(new BorderLayout());
            channelHint.setBorder(new EmptyBorder(8, 10, 0, 10));
            channels.add(channelHint, BorderLayout.NORTH);
            // Put the cards at their natural width so long channel lists scroll horizontally.
            JPanel channelStrip = new JPanel(new BorderLayout());
            channelStrip.add(channelCards, BorderLayout.WEST);
            channels.add(new JScrollPane(channelStrip), BorderLayout.CENTER);
            previews.addTab("Channels", channels);
            previews.addTab("Detections", new JScrollPane(detection));
            JSplitPane work = new JSplitPane(JSplitPane.VERTICAL_SPLIT, new JScrollPane(files), previews);
            work.setResizeWeight(0.30);
            work.setDividerLocation(182);
            work.setContinuousLayout(true);
            content.add(work, BorderLayout.CENTER);

            JPanel footer = new JPanel(new BorderLayout(0, 6));
            JPanel status = new JPanel(new BorderLayout(12, 0));
            status.add(state, BorderLayout.CENTER);
            progress.setStringPainted(true);
            progress.setPreferredSize(new Dimension(160, 18));
            status.add(progress, BorderLayout.EAST);
            footer.add(status, BorderLayout.NORTH);
            JPanel buttons = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 0));
            buttons.add(openOutput);
            buttons.add(stop);
            buttons.add(preview);
            buttons.add(run);
            footer.add(buttons, BorderLayout.SOUTH);
            content.add(footer, BorderLayout.SOUTH);

            choose.addActionListener(event -> chooseFolder());
            preview.addActionListener(event -> previewImage());
            run.addActionListener(event -> runFolder());
            advanced.addActionListener(event -> editSettings());
            stop.addActionListener(event -> {
                stopRequested = true;
                stop.setEnabled(false);
                message("Finishing the current file before stopping…");
            });
            openOutput.addActionListener(event -> {
                try {
                    Desktop.getDesktop().open(output.toFile());
                } catch (Exception e) {
                    message("Results are in " + output);
                }
            });
            setMinimumSize(new Dimension(700, 460));
            setSize(880, 710);
            setLocationRelativeTo(IJ.getInstance());
            updateControls();
        }

        private void chooseFolder() {
            JFileChooser chooser = new JFileChooser(input == null ? null : input.toFile());
            chooser.setDialogTitle("Choose an image folder");
            chooser.setFileSelectionMode(JFileChooser.DIRECTORIES_ONLY);
            if (chooser.showOpenDialog(this) != JFileChooser.APPROVE_OPTION) return;
            input = chooser.getSelectedFile().toPath().toAbsolutePath();
            output = null;
            representative = null;
            channel = 0;
            outcomes.clear();
            entries = List.of();
            folderPath.setText(input.toString());
            folderPath.setToolTipText(input.toString());
            channelCards.removeAll();
            channelHint.setText("Choose the channel containing Hu or HuC/D.");
            invalidatePreview();
            previews.setSelectedIndex(0);
            fileTable.fireTableDataChanged();
            progress.setValue(0);
            task("Scanning folder…", () -> FolderBatchImages.inspect(input), inspected -> {
                entries = inspected;
                fileTable.fireTableDataChanged();
                for (int i = 0; i < entries.size(); i++) {
                    if (entries.get(i).problem == null) {
                        files.setRowSelectionInterval(i, i);
                        return;
                    }
                }
                message(entries.isEmpty() ? "No images or files found in this folder." : "No compatible images. See the file list.");
            });
        }

        private void selectRepresentative(FolderBatchImages.Entry image) {
            representative = image;
            outcomes.clear();
            channel = 0;
            channelCards.removeAll();
            channelCards.revalidate();
            channelCards.repaint();
            invalidatePreview();
            previews.setSelectedIndex(0);
            fileTable.fireTableRowsUpdated(0, entries.size() - 1);
            channelHint.setText(image.name() + " · Choose the channel containing Hu or HuC/D.");
            channelHint.setToolTipText(channelHint.getText());
            task("Loading channel thumbnails…", () -> FolderBatchImages.thumbnails(image), thumbs -> {
                showChannels(image, thumbs);
                message("Select a neuron channel. Check the file list for mismatches.");
            });
        }

        private void showChannels(FolderBatchImages.Entry image, List<BufferedImage> thumbs) {
            ButtonGroup group = new ButtonGroup();
            for (int i = 0; i < thumbs.size(); i++) {
                int selection = i + 1;
                String label = image.channels.get(i).label(i);
                JToggleButton button = new JToggleButton(label, new ImageIcon(thumbs.get(i)));
                button.setVerticalTextPosition(SwingConstants.BOTTOM);
                button.setHorizontalTextPosition(SwingConstants.CENTER);
                button.getAccessibleContext().setAccessibleName(label);
                group.add(button);
                channelCards.add(button);
                button.addActionListener(event -> {
                    channel = selection;
                    invalidatePreview();
                    message("C" + selection + " selected. Preview detections to check the outlines.");
                    updateControls();
                });
            }
            channelCards.revalidate();
            channelCards.repaint();
        }

        private void editSettings() {
            JSpinner probability = new JSpinner(new SpinnerNumberModel(settings.probability, 0d, 1d, 0.01d));
            JSpinner overlap = new JSpinner(new SpinnerNumberModel(settings.overlap, 0d, 1d, 0.01d));
            JPanel options = new JPanel(new GridLayout(2, 2, 8, 8));
            options.add(new JLabel("Detection probability"));
            options.add(probability);
            options.add(new JLabel("Overlap threshold"));
            options.add(overlap);
            if (JOptionPane.showConfirmDialog(this, options, "Detection Settings", JOptionPane.OK_CANCEL_OPTION)
                    != JOptionPane.OK_OPTION) return;
            try {
                probability.commitEdit();
                overlap.commitEdit();
                settings = new FolderBatchRun.Settings(((Number) probability.getValue()).doubleValue(),
                        ((Number) overlap.getValue()).doubleValue());
                invalidatePreview();
                message("Detection settings changed. Preview again to use these settings.");
                updateControls();
            } catch (java.text.ParseException e) {
                message("Enter probability and overlap values from 0 to 1.");
            }
        }

        private void previewImage() {
            invalidatePreview();
            previews.setSelectedIndex(1);
            detection.setText("Analysing " + representative.name() + "…");
            task("Running MacroFork preview…", () -> FolderBatchRun.preview(representative, channel, settings), result -> {
                detection.setIcon(new ImageIcon(result.overlay));
                detection.setText(representative.name() + " · C" + channel + " · " + result.count + " detections");
                detection.setVerticalTextPosition(SwingConstants.TOP);
                detection.setHorizontalTextPosition(SwingConstants.CENTER);
                previewAccepted = true;
                message("Review the outlines and count, then run the batch.");
            });
        }

        private void runFolder() {
            try {
                output = FolderBatchRun.createOutput(input);
            } catch (Exception e) {
                message("Cannot create the results folder. " + FolderBatchImages.message(e));
                return;
            }
            outcomes.clear();
            stopRequested = false;
            running = true;
            busy = true;
            progress.setIndeterminate(false);
            progress.setMaximum(entries.size());
            progress.setValue(0);
            progress.setString("0 / " + entries.size());
            updateControls();
            new SwingWorker<List<FolderBatchRun.Row>, FolderBatchRun.Update>() {
                @Override protected List<FolderBatchRun.Row> doInBackground() throws Exception {
                    return FolderBatchRun.run(output, entries, representative, channel, settings,
                            update -> publish(update), () -> stopRequested);
                }

                @Override protected void process(List<FolderBatchRun.Update> updates) {
                    for (FolderBatchRun.Update update : updates) {
                        outcomes.put(update.index, update.row);
                        fileTable.fireTableRowsUpdated(update.index, update.index);
                        if (update.complete) {
                            int completed = update.index + 1;
                            progress.setValue(completed);
                            progress.setString(completed + " / " + entries.size());
                        } else {
                            message("Analysing " + update.row.entry.name());
                        }
                    }
                }

                @Override protected void done() {
                    running = false;
                    busy = false;
                    try {
                        List<FolderBatchRun.Row> rows = get();
                        long complete = rows.stream().filter(row -> row.status.equals("Complete")).count();
                        long failed = rows.stream().filter(row -> row.status.equals("Failed")).count();
                        long skipped = rows.size() - complete - failed;
                        message(complete + " complete · " + failed + " failed · " + skipped
                                + " skipped or stopped · " + FolderBatchRun.SUMMARY);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        message("Batch interrupted. Open the results folder for available exports.");
                    } catch (ExecutionException e) {
                        message("Batch stopped. " + FolderBatchImages.message(e.getCause()));
                    }
                    updateControls();
                }
            }.execute();
        }

        private <T> void task(String label, Callable<T> work, Consumer<T> use) {
            busy = true;
            progress.setIndeterminate(true);
            progress.setString("");
            message(label);
            updateControls();
            new SwingWorker<T, Void>() {
                @Override protected T doInBackground() throws Exception { return work.call(); }

                @Override protected void done() {
                    busy = false;
                    progress.setIndeterminate(false);
                    try {
                        use.accept(get());
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        message("Operation interrupted.");
                    } catch (ExecutionException e) {
                        String error = FolderBatchImages.message(e.getCause());
                        if (previews.getSelectedIndex() == 1) detection.setText(error);
                        message(error);
                    }
                    updateControls();
                }
            }.execute();
        }

        private void invalidatePreview() {
            previewAccepted = false;
            detection.setIcon(null);
            detection.setText("Run a preview to see the detections.");
        }

        private void message(String text) {
            state.setText(text);
            state.setToolTipText(text);
        }

        private void updateControls() {
            choose.setEnabled(!busy);
            advanced.setEnabled(!busy);
            files.setEnabled(!busy);
            for (Component card : channelCards.getComponents()) card.setEnabled(!busy);
            preview.setEnabled(!busy && channel > 0);
            run.setEnabled(!busy && previewAccepted);
            openOutput.setEnabled(output != null && !running);
            stop.setEnabled(running && !stopRequested);
            stop.setVisible(running);
        }

        private final class FileTable extends AbstractTableModel {
            private final String[] headings = {"File", "Status", "Count", "Details"};

            @Override public int getRowCount() { return entries == null ? 0 : entries.size(); }
            @Override public int getColumnCount() { return headings.length; }
            @Override public String getColumnName(int column) { return headings[column]; }

            @Override public Object getValueAt(int row, int column) {
                FolderBatchImages.Entry entry = entries.get(row);
                if (column == 0) return entry.name();
                FolderBatchRun.Row outcome = outcomes.get(row);
                if (outcome != null) {
                    if (column == 1) return outcome.status;
                    if (column == 2) return outcome.count;
                    return outcome.detail;
                }
                String problem = representative == null ? entry.problem : entry.incompatibility(representative);
                if (column == 1) return problem == null ? "Ready" : "Skipped";
                if (column == 2) return null;
                return problem != null ? problem : representative == null ? "" : entry.note(representative);
            }
        }
    }
}
