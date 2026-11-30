package Features.Macros;

import ij.IJ;
import ij.ImagePlus;
import ij.io.FileSaver;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Properties;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

final class FolderBatchRun {
    static final String SUMMARY = "batch_counts.csv";
    private static final Path SETTINGS = Path.of("scripts", "GAT MacroFork", "Tools", "commands",
            "gat_settings [MacroFork].ijm");
    private static final String OVERLAY = "segmentation_preview/Neuron_roi_overlay_composite.jpg";
    private static final String FOLDER = "Analysis/field_batch";

    static final class Settings {
        final double probability;
        final double overlap;

        Settings(double probability, double overlap) {
            this.probability = probability;
            this.overlap = overlap;
        }
    }

    static final class Preview {
        final int count;
        final BufferedImage overlay;

        Preview(int count, BufferedImage overlay) {
            this.count = count;
            this.overlay = overlay;
        }
    }

    static final class Row {
        final FolderBatchImages.Entry entry;
        final String status;
        final Integer count;
        final String detail;

        Row(FolderBatchImages.Entry entry, String status, Integer count, String detail) {
            this.entry = entry;
            this.status = status;
            this.count = count;
            this.detail = detail;
        }
    }

    static final class Update {
        final int index;
        final Row row;
        final boolean complete;

        Update(int index, Row row, boolean complete) {
            this.index = index;
            this.row = row;
            this.complete = complete;
        }
    }

    static Path imagejRoot() {
        return Path.of(IJ.getDirectory("imagej"));
    }

    static Settings installedSettings() throws IOException {
        List<String> lines = Files.readAllLines(imagejRoot().resolve(SETTINGS));
        double probability = setting(lines, "prob_neuron");
        double overlap = setting(lines, "overlap_neuron");
        return new Settings(probability, overlap);
    }

    private static double setting(List<String> lines, String key) throws IOException {
        for (String line : lines) {
            String[] fields = line.split("\t", -1);
            if (fields.length < 2 || !fields[0].trim().equals(key)) continue;
            try {
                double value = Double.parseDouble(fields[1].trim());
                if (Double.isFinite(value) && value >= 0 && value <= 1) return value;
            } catch (NumberFormatException ignored) {
                break;
            }
        }
        throw new IOException("Invalid " + key + " in MacroFork settings");
    }

    static String availability() {
        Path root = imagejRoot();
        if (launcher(root) == null) return "Install the preview into a current Fiji distribution with its launcher.";
        if (!Files.isRegularFile(root.resolve("scripts/GAT MacroFork/_Analyse Neurons [MacroFork].ijm"))) {
            return "Install the MacroFork scripts from the preview package.";
        }
        if (!Files.isDirectory(root.resolve("engines"))) {
            return "Initialize DeepImageJ in Fiji before running MacroFork.";
        }
        try {
            Class.forName("loci.formats.in.ZeissLSMReader", false, FolderBatchRun.class.getClassLoader());
            installedSettings();
        } catch (ClassNotFoundException | LinkageError e) {
            return "Enable Bio-Formats in Fiji before using Batch from Folder.";
        } catch (IOException e) {
            return "Cannot read MacroFork settings. " + FolderBatchImages.message(e);
        }
        return null;
    }

    private static Path launcher(Path root) {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        if (os.contains("windows")) {
            Path executable = root.resolve("fiji-windows-x64-console.exe");
            return Files.isRegularFile(executable) ? executable : null;
        }
        for (String relative : new String[]{"fiji", "Fiji.app/Contents/MacOS/fiji-macos-arm64",
                "Fiji.app/Contents/MacOS/fiji-macos-x64", "Contents/MacOS/fiji-macos"}) {
            Path candidate = root.resolve(relative);
            if (Files.isExecutable(candidate)) return candidate;
        }
        return null;
    }

    static Preview preview(FolderBatchImages.Entry entry, int channel, Settings settings) throws Exception {
        return analyze(entry, channel, settings, null);
    }

    static Path createOutput(Path input) throws IOException {
        String stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("uuuu-MM-dd HHmmss"));
        Path output = Files.createTempDirectory(input, "GAT Batch " + stamp + " ");
        Files.createDirectory(output.resolve("Images"));
        return output;
    }

    static List<Row> run(Path output, List<FolderBatchImages.Entry> entries, FolderBatchImages.Entry reference,
                         int channel, Settings settings, Consumer<Update> update, BooleanSupplier stop) throws IOException {
        List<Row> rows = new ArrayList<>();
        for (FolderBatchImages.Entry entry : entries) {
            String issue = entry.incompatibility(reference);
            rows.add(new Row(entry, issue == null ? "Pending" : "Skipped", null, issue == null ? "" : issue));
        }
        writeSummary(output, rows, channel, settings);
        for (int i = 0; i < rows.size(); i++) {
            Row row = rows.get(i);
            if ("Pending".equals(row.status)) {
                if (stop.getAsBoolean()) {
                    row = new Row(row.entry, "Stopped", null, "Batch stopped before analysis");
                } else {
                    update.accept(new Update(i, new Row(row.entry, "Running", null, ""), false));
                    try {
                        Preview result = analyze(row.entry, channel, settings, output.resolve("Images").resolve(row.entry.name()));
                        row = new Row(row.entry, "Complete", result.count, row.entry.note(reference));
                    } catch (Exception e) {
                        row = new Row(row.entry, "Failed", null, FolderBatchImages.message(e));
                    }
                }
                rows.set(i, row);
                writeSummary(output, rows, channel, settings);
            }
            update.accept(new Update(i, row, true));
        }
        return rows;
    }

    private static Preview analyze(FolderBatchImages.Entry entry, int channel, Settings settings, Path destination)
            throws Exception {
        if (channel < 1 || channel > entry.channels.size()) throw new IOException("Select an available neuron channel");
        Path stage = Files.createTempDirectory("gat-folder-");
        try {
            ImagePlus projection = FolderBatchImages.openProjection(entry);
            try {
                var calibration = projection.getCalibration();
                calibration.setUnit("microns");
                projection.deleteRoi();
                projection.setOverlay(null);
                if (projection.getStackSize() > 1) projection.setPosition(1, 1, 1);
                if (!new FileSaver(projection).saveAsTiff(stage.resolve("field.tif").toString())) {
                    throw new IOException("Cannot stage calibrated image");
                }
            } finally {
                projection.flush();
            }
            int count = runFiji(stage, channel, settings);
            Path source = stage.resolve(FOLDER);
            BufferedImage overlay = ImageIO.read(source.resolve(OVERLAY).toFile());
            if (overlay == null) throw new IOException("Cannot read saved detection overlay");
            if (destination != null) {
                copyExports(source, destination, entry.name(), count);
                return new Preview(count, null);
            }
            ImagePlus image = new ImagePlus("Preview", overlay);
            try {
                return new Preview(count, FolderBatchImages.resize(image.getProcessor(), 640));
            } finally {
                image.flush();
            }
        } finally {
            deleteTree(stage);
        }
    }

    private static int runFiji(Path stage, int channel, Settings settings) throws Exception {
        Path root = imagejRoot();
        Path launch = launcher(root);
        if (launch == null) throw new IOException("Cannot find the Fiji launcher");
        Path script = stage.resolve("run.ijm");
        Files.writeString(script, "call(\"Features.Macros.FolderMacroWorker.launch\", getArgument());\n");
        Properties params = new Properties();
        params.setProperty("channel", Integer.toString(channel));
        params.setProperty("probability", Double.toString(settings.probability));
        params.setProperty("overlap", Double.toString(settings.overlap));
        Path config = stage.resolve("job.properties");
        try (var writer = Files.newOutputStream(config)) {
            params.store(writer, null);
        }
        Path profile = stage.resolve("profile");
        Files.createDirectories(profile.resolve("Library/Preferences"));
        long memoryMb = Math.min(4096, Runtime.getRuntime().maxMemory() / (1024 * 1024));
        ProcessBuilder builder = new ProcessBuilder(launch.toString(), "--allow-multiple", "--no-splash",
                "--heap", memoryMb + "m", "-Duser.home=" + profile, "-Dapple.awt.UIElement=true",
                "-Djava.util.prefs.userRoot=" + profile.resolve(".java"),
                "--", "-macro", script.toString(), config.toString());
        builder.directory(root.toFile());
        builder.redirectErrorStream(true);
        builder.redirectOutput(stage.resolve("fiji.log").toFile());
        Process worker = builder.start();
        try {
            if (!worker.waitFor(18, TimeUnit.MINUTES)) throw new IOException("Fiji timed out while analysing this image");
            Path status = stage.resolve("result.txt");
            if (!Files.isRegularFile(status)) {
                try (var lines = Files.lines(stage.resolve("fiji.log"))) {
                    String diagnostic = lines.filter(line -> line.contains("Exception") || line.contains("Error"))
                            .filter(line -> !line.contains("plugin discovery")).findFirst().orElse("");
                    throw new IOException("Fiji stopped before reporting a result"
                            + (diagnostic.isBlank() ? "" : " · " + diagnostic));
                }
            }
            String value = Files.readString(status).trim();
            if (worker.exitValue() != 0) throw new IOException(value);
            return Integer.parseInt(value);
        } finally {
            if (worker.isAlive()) {
                worker.descendants().forEach(ProcessHandle::destroyForcibly);
                worker.destroyForcibly();
                worker.waitFor(5, TimeUnit.SECONDS);
            }
        }
    }

    private static void copyExports(Path source, Path destination, String name, int count) throws IOException {
        Path staging = Files.createTempDirectory(destination.getParent(), ".gat-");
        try (var paths = Files.walk(source)) {
            for (Path path : (Iterable<Path>) paths::iterator) {
                Path target = staging.resolve(source.relativize(path));
                if (path.equals(source)) continue;
                if (Files.isDirectory(path)) Files.createDirectory(target);
                else Files.copy(path, target);
            }
            Files.writeString(staging.resolve("Analysis_Neuron_field_batch_cell_counts.csv"),
                    "File name,Total Neuron\n" + csv(name) + "," + count + "\n");
            Files.move(staging, destination);
        } finally {
            deleteTree(staging);
        }
    }

    private static void writeSummary(Path output, List<Row> rows, int channel, Settings settings) throws IOException {
        StringBuilder csv = new StringBuilder("File,Status,Total Neuron,Channel,Probability,Overlap,Output,Detail\n");
        for (Row row : rows) {
            csv.append(csv(row.entry.name())).append(',').append(row.status).append(',')
                    .append(row.count == null ? "" : row.count).append(',').append(channel).append(',')
                    .append(settings.probability).append(',').append(settings.overlap).append(',')
                    .append(row.count == null ? "" : csv("Images/" + row.entry.name())).append(',')
                    .append(csv(row.detail)).append('\n');
        }
        Path temporary = Files.createTempFile(output, ".counts-", ".csv");
        try {
            Files.writeString(temporary, csv);
            try {
                Files.move(temporary, output.resolve(SUMMARY), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temporary, output.resolve(SUMMARY), StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private static String csv(String text) {
        if (!text.isEmpty() && "=+-@\t\r\n".indexOf(text.charAt(0)) >= 0) text = "'" + text;
        return "\"" + text.replace("\"", "\"\"") + "\"";
    }

    private static void deleteTree(Path root) {
        try (var paths = Files.walk(root)) {
            for (Path path : (Iterable<Path>) paths.sorted(Comparator.reverseOrder())::iterator) {
                Files.deleteIfExists(path);
            }
        } catch (IOException e) {
            if (Files.exists(root)) IJ.log("GAT batch could not remove temporary files: " + root);
        }
    }
}
