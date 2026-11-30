package Features.Macros;

import ij.IJ;
import ij.ImagePlus;
import ij.io.FileSaver;
import ij.process.ShortProcessor;

import javax.swing.Timer;
import java.awt.Component;
import java.awt.Container;
import java.awt.Dialog;
import java.awt.Label;
import java.awt.TextComponent;
import java.awt.Window;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/** Runs one invocation of the installed legacy macro in a separate Fiji process. */
public final class FolderMacroWorker {
    private static final String COMMAND = " Analyse Neurons [MacroFork]";
    private static final String OUTPUT = "field_batch";
    private static volatile boolean active;
    private static volatile boolean inferenceSucceeded;
    private static volatile String inferenceError;
    private static volatile boolean stoppedWithoutDetections;

    private FolderMacroWorker() {}

    // Called from the child Fiji launcher's ImageJ macro.
    public static String launch(String jobPath) {
        Thread worker = new Thread(() -> run(Path.of(jobPath)), "GAT folder analysis");
        worker.start();
        return "started";
    }

    public static String active() {
        return active ? "true" : "false";
    }

    // A successful empty prediction and a failed model invocation are different results.
    public static String stopWithoutDetections() {
        if (!active) return "false";
        stoppedWithoutDetections = true;
        return "true";
    }

    static void inferenceCompleted() {
        if (active) inferenceSucceeded = true;
    }

    static void inferenceFailed(Throwable error) {
        if (active) {
            Throwable cause = error;
            while (cause.getCause() != null && cause.getCause() != cause) cause = cause.getCause();
            inferenceError = FolderBatchImages.message(cause);
        }
    }

    private static void run(Path job) {
        Path stage = job.getParent();
        Timer dialogs = new Timer(300, event -> {
            for (Window window : Window.getWindows()) {
                if (window instanceof Dialog && window.isShowing()) {
                    Dialog dialog = (Dialog) window;
                    String title = dialog.getTitle();
                    String details = dialogText(dialog).trim().replaceAll("\\s+", " ");
                    String failure = "Fiji reported " + title + (details.isEmpty() ? "" : " · " + details);
                    finish(stage, inferenceError == null ? failure : inferenceError, 2);
                }
            }
        });
        try {
            Properties config = new Properties();
            try (var input = Files.newInputStream(job)) {
                config.load(input);
            }
            int channel = Integer.parseInt(config.getProperty("channel"));
            double probability = Double.parseDouble(config.getProperty("probability"));
            double overlap = Double.parseDouble(config.getProperty("overlap"));
            if (!ij.Menus.getCommands().containsKey(COMMAND)) {
                throw new IOException("Analyse Neurons [MacroFork] is missing from Fiji. Check the preview installation.");
            }
            IJ.setExceptionHandler(FolderMacroWorker::inferenceFailed);
            active = true;
            dialogs.start();
            Path image = stage.resolve("field.tif");
            String options = "path=[" + image + "] image_already_open=false cell_channel=" + channel
                    + " cell_counts_per_ganglia=false ganglia_detection=[DeepImageJ] ganglia_channel=NA"
                    + " perform_spatial_analysis=false finetune_detection_parameters=true contribute_to_gat=false"
                    + " batch_parameters=[NA,6.5,false,1," + probability + "," + overlap + ",NA,12]";
            IJ.runMacro("run(\"" + COMMAND + "\", \"" + quote(options) + "\");");
            dialogs.stop();
            if (!inferenceSucceeded || inferenceError != null) {
                throw new IOException(inferenceError == null ? "StarDist did not complete" : inferenceError);
            }
            Path outputs = stage.resolve("Analysis").resolve(OUTPUT);
            if (stoppedWithoutDetections) writeEmpty(outputs, image, channel);
            if (!stoppedWithoutDetections && (IJ.getLog() == null || !IJ.getLog().contains("Neuron analysis complete"))) {
                throw new IOException("The legacy macro stopped before finishing its exports");
            }
            finish(stage, Integer.toString(verifyExports(outputs)), 0);
        } catch (Exception e) {
            dialogs.stop();
            e.printStackTrace();
            finish(stage, FolderBatchImages.message(e), 2);
        }
    }

    private static void writeEmpty(Path out, Path source, int channel) throws IOException {
        Files.createDirectories(out);
        ImagePlus base = IJ.openImage(source.toString());
        if (base == null) throw new IOException("Cannot reopen the projection for zero-detection exports");
        ImagePlus labels = new ImagePlus("Neuron labels", new ShortProcessor(base.getWidth(), base.getHeight()));
        try {
            base.setIgnoreGlobalCalibration(true);
            labels.setCalibration(base.getCalibration());
            saveTiff(labels, out.resolve("Neuron_label_MAX_" + OUTPUT + ".tif"));
            saveTiff(base, out.resolve("MAX_" + OUTPUT + ".tif"));
            Path preview = out.resolve("segmentation_preview");
            Files.createDirectories(preview);
            var selected = base.getStack().getProcessor(base.getStackIndex(channel, 1, 1)).duplicate();
            selected.resetMinAndMax();
            selected.setColorModel(null);
            ImagePlus qc = new ImagePlus("No detections", selected.convertToRGB());
            try {
                if (!new FileSaver(qc).saveAsJpeg(preview.resolve("Neuron_roi_overlay_composite.jpg").toString())) {
                    throw new IOException("Cannot write zero-detection preview");
                }
            } finally {
                qc.flush();
            }
            try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(out.resolve("Neuron_ROIs_" + OUTPUT + ".zip")))) {
                zip.finish();
            }
            Files.writeString(out.resolve("Analysis_Neuron_" + OUTPUT + "_cell_counts.csv"), "File name,Total Neuron\nfield,0\n");
            Files.writeString(out.resolve("Log.txt"), (IJ.getLog() == null ? "" : IJ.getLog()) + "\nNo cells detected.\n");
        } finally {
            base.flush();
            labels.flush();
        }
    }

    private static void saveTiff(ImagePlus image, Path path) throws IOException {
        if (!new FileSaver(image).saveAsTiff(path.toString())) throw new IOException("Cannot write " + path.getFileName());
    }

    static int verifyExports(Path out) throws IOException {
        var counts = Files.readAllLines(out.resolve("Analysis_Neuron_" + OUTPUT + "_cell_counts.csv"));
        if (counts.size() != 2 || !counts.get(0).equals("File name,Total Neuron")) {
            throw new IOException("Missing or invalid neuron count CSV");
        }
        String[] row = counts.get(1).split(",", -1);
        if (row.length != 2) throw new IOException("Invalid neuron count row");
        int count = Integer.parseInt(row[1].trim());
        try (ZipFile rois = new ZipFile(out.resolve("Neuron_ROIs_" + OUTPUT + ".zip").toFile())) {
            if (count < 0 || rois.size() != count || rois.stream().anyMatch(roi -> !roi.getName().endsWith(".roi"))) {
                throw new IOException("Exported ROIs do not match the neuron count");
            }
        }
        for (String required : new String[]{"Log.txt", "MAX_" + OUTPUT + ".tif", "Neuron_label_MAX_" + OUTPUT + ".tif",
                "segmentation_preview/Neuron_roi_overlay_composite.jpg"}) {
            if (Files.size(out.resolve(required)) == 0) throw new IOException("Empty export " + required);
        }
        return count;
    }

    private static String quote(String value) {
        return value.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private static String dialogText(Component component) {
        if (component instanceof Label) return ((Label) component).getText();
        if (component instanceof javax.swing.JLabel) return ((javax.swing.JLabel) component).getText();
        if (component instanceof TextComponent) return ((TextComponent) component).getText();
        if (component instanceof Container) {
            StringBuilder text = new StringBuilder();
            for (Component child : ((Container) component).getComponents()) text.append(' ').append(dialogText(child));
            return text.toString();
        }
        return "";
    }

    private static synchronized void finish(Path stage, String result, int status) {
        try {
            Files.writeString(stage.resolve("result.txt"), result);
        } catch (IOException e) {
            e.printStackTrace();
            status = 3;
        }
        System.exit(status);
    }
}
