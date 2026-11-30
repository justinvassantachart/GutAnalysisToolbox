package Features.Macros;

import ij.ImagePlus;
import ij.ImageStack;
import ij.measure.Calibration;
import ij.io.Opener;
import ij.plugin.ZProjector;
import ij.process.ByteProcessor;
import ij.process.ImageProcessor;
import ij.process.ShortProcessor;
import loci.formats.FormatTools;
import loci.formats.MetadataTools;
import loci.formats.in.ZeissLSMReader;
import loci.formats.meta.IMetadata;
import ome.units.UNITS;
import ome.units.quantity.Length;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

final class FolderBatchImages {
    static final class Channel {
        final String name;
        final String dye;

        Channel(String name, String dye) {
            this.name = name == null ? "" : name.trim();
            this.dye = dye == null ? "" : dye.trim();
        }

        String label(int index) {
            String label = "C" + (index + 1);
            if (!dye.isEmpty()) label += " · " + dye;
            if (!name.isEmpty() && !name.equalsIgnoreCase(dye)) label += " · " + name;
            return label;
        }
    }

    static final class Entry {
        final Path path;
        final List<Channel> channels;
        final double pixelWidth;
        final double pixelHeight;
        final int z;
        final String problem;
        final BasicFileAttributes identity;

        Entry(Path path, String problem) {
            this(path, List.of(), 0, 0, 0, problem, null);
        }

        Entry(Path path, List<Channel> channels, double pixelWidth, double pixelHeight, int z,
              String problem, BasicFileAttributes identity) {
            this.path = path;
            this.channels = channels;
            this.pixelWidth = pixelWidth;
            this.pixelHeight = pixelHeight;
            this.z = z;
            this.problem = problem;
            this.identity = identity;
        }

        String name() {
            return path.getFileName().toString();
        }

        String incompatibility(Entry reference) {
            if (problem != null) return problem;
            if (channels.size() != reference.channels.size()) return "Channel count differs from preview";
            for (int i = 0; i < channels.size(); i++) {
                Channel actual = channels.get(i), expected = reference.channels.get(i);
                if (differs(actual.dye, expected.dye)
                        || (actual.dye.isEmpty() && expected.dye.isEmpty() && differs(actual.name, expected.name))) {
                    return "Channel " + (i + 1) + " metadata differs from preview";
                }
            }
            return null;
        }

        String note(Entry reference) {
            if (Math.abs(pixelWidth / reference.pixelWidth - 1) > 0.01
                    || Math.abs(pixelHeight / reference.pixelHeight - 1) > 0.01) {
                return "Different pixel size · rescaled per image";
            }
            if (Math.abs(pixelWidth / pixelHeight - 1) > 0.01) {
                return "Different X/Y pixel sizes · legacy scaling uses X";
            }
            if (channels.stream().allMatch(c -> c.dye.isEmpty() && c.name.isEmpty())
                    && reference.channels.stream().anyMatch(c -> !c.dye.isEmpty() || !c.name.isEmpty())) {
                return "Channel labels unavailable · verify channel order";
            }
            return z > 1 ? "Ready · max projection of " + z + " slices" : "Ready";
        }
    }

    static List<Entry> inspect(Path folder) throws IOException {
        List<Entry> entries = new ArrayList<>();
        try (var files = Files.list(folder)) {
            for (Path path : (Iterable<Path>) files.filter(Files::isRegularFile)
                    .filter(path -> !path.getFileName().toString().startsWith("."))
                    .sorted(Comparator.comparing(path -> path.getFileName().toString()))::iterator) {
                entries.add(inspectFile(path));
            }
        }
        return entries;
    }

    private static Entry inspectFile(Path path) {
        try {
            BasicFileAttributes identity = Files.readAttributes(path, BasicFileAttributes.class);
            switch (extension(path)) {
                case ".lsm":
                    try (ZeissLSMReader reader = new ZeissLSMReader()) {
                        IMetadata metadata = openLsm(reader, path);
                        List<Channel> channels = lsmChannels(reader, metadata);
                        return new Entry(path, channels, microns(metadata.getPixelsPhysicalSizeX(0)),
                                microns(metadata.getPixelsPhysicalSizeY(0)), reader.getSizeZ(), null, identity);
                    }
                case ".tif":
                case ".tiff":
                    ImagePlus image = openTiff(path);
                    try {
                        Calibration c = image.getCalibration();
                        List<Channel> channels = new ArrayList<>();
                        for (int i = 1; i <= image.getNChannels(); i++) {
                            String label = image.getStack().getShortSliceLabel(image.getStackIndex(i, 1, 1));
                            channels.add(new Channel(label, null));
                        }
                        return new Entry(path, channels, c.pixelWidth, c.pixelHeight, image.getNSlices(), null, identity);
                    } finally {
                        image.flush();
                    }
                default:
                    return new Entry(path, "Unsupported file type");
            }
        } catch (Exception e) {
            return new Entry(path, message(e));
        }
    }

    static ImagePlus openProjection(Entry entry) throws Exception {
        BasicFileAttributes current;
        try {
            current = Files.readAttributes(entry.path, BasicFileAttributes.class);
        } catch (java.nio.file.NoSuchFileException e) {
            throw new IOException("Input file is missing since folder scan.", e);
        }
        if (current.size() != entry.identity.size() || !current.lastModifiedTime().equals(entry.identity.lastModifiedTime())
                || !java.util.Objects.equals(current.fileKey(), entry.identity.fileKey())) {
            throw new IOException("File changed since folder scan. Choose the folder again.");
        }
        ImagePlus input = extension(entry.path).equals(".lsm") ? readLsm(entry.path) : openTiff(entry.path);
        if (input.getNSlices() == 1) return input;
        try {
            ImageStack projection = new ImageStack(input.getWidth(), input.getHeight());
            for (int channel = 1; channel <= input.getNChannels(); channel++) {
                ImageStack stack = new ImageStack(input.getWidth(), input.getHeight());
                for (int z = 1; z <= input.getNSlices(); z++) {
                    stack.addSlice(input.getStack().getProcessor(input.getStackIndex(channel, z, 1)));
                }
                ZProjector projector = new ZProjector(new ImagePlus("channel", stack));
                projector.setMethod(ZProjector.MAX_METHOD);
                projector.doProjection();
                projection.addSlice(projector.getProjection().getProcessor());
            }
            ImagePlus max = new ImagePlus(input.getTitle(), projection);
            max.setDimensions(input.getNChannels(), 1, 1);
            max.setOpenAsHyperStack(input.getNChannels() > 1);
            if (input instanceof ij.CompositeImage) {
                max = new ij.CompositeImage(max, ij.CompositeImage.COMPOSITE);
                ((ij.CompositeImage) max).setLuts(((ij.CompositeImage) input).getLuts());
            }
            max.setIgnoreGlobalCalibration(true);
            max.setCalibration(input.getCalibration());
            return max;
        } finally {
            input.flush();
        }
    }

    static List<BufferedImage> thumbnails(Entry entry) throws Exception {
        ImagePlus image = openProjection(entry);
        try {
            List<BufferedImage> images = new ArrayList<>();
            for (int i = 1; i <= image.getNChannels(); i++) {
                ImageProcessor plane = image.getStack().getProcessor(image.getStackIndex(i, 1, 1)).duplicate();
                plane.resetMinAndMax();
                plane.setColorModel(null);
                images.add(resize(plane.convertToByte(true), 128));
            }
            return images;
        } finally {
            image.flush();
        }
    }

    static BufferedImage resize(ImageProcessor processor, int maxSize) {
        double scale = Math.min(1, maxSize / (double) Math.max(processor.getWidth(), processor.getHeight()));
        processor.setInterpolationMethod(ImageProcessor.BILINEAR);
        return processor.resize(Math.max(1, (int) Math.round(processor.getWidth() * scale)),
                Math.max(1, (int) Math.round(processor.getHeight() * scale)), true).getBufferedImage();
    }

    private static ImagePlus openTiff(Path path) throws IOException {
        Opener opener = new Opener();
        opener.setSilentMode(true);
        ImagePlus image = opener.openImage(path.toString());
        if (image == null) throw new IOException("Cannot read TIFF");
        try {
            image.setIgnoreGlobalCalibration(true);
            Calibration c = image.getCalibration();
            if (!Features.Core.PluginCalls.isMicronUnit(c.getUnit())) {
                throw new IOException("Missing XY calibration in microns");
            }
            dimensions(image.getNFrames(), image.getBitDepth() == 24, c.pixelWidth, c.pixelHeight);
            return image;
        } catch (IOException e) {
            image.flush();
            throw e;
        }
    }

    private static IMetadata openLsm(ZeissLSMReader reader, Path path) throws Exception {
        IMetadata metadata = MetadataTools.createOMEXMLMetadata();
        reader.setMetadataStore(metadata);
        reader.setId(path.toString());
        if (reader.getSeriesCount() != 1) throw new IOException("Multiple LSM series. Export one series per TIFF.");
        if (reader.getPixelType() != FormatTools.UINT8 && reader.getPixelType() != FormatTools.UINT16) {
            throw new IOException("Unsupported LSM pixel type");
        }
        dimensions(reader.getSizeT(), reader.isRGB(), microns(metadata.getPixelsPhysicalSizeX(0)),
                microns(metadata.getPixelsPhysicalSizeY(0)));
        return metadata;
    }

    private static ImagePlus readLsm(Path path) throws Exception {
        try (ZeissLSMReader reader = new ZeissLSMReader()) {
            IMetadata metadata = openLsm(reader, path);
            int w = reader.getSizeX(), h = reader.getSizeY();
            long planePixels = (long) w * h;
            if (planePixels > Integer.MAX_VALUE / 2 || planePixels * reader.getImageCount() * 2 > Runtime.getRuntime().maxMemory() / 3) {
                throw new IOException("LSM exceeds available memory for import");
            }
            ImageStack stack = new ImageStack(w, h);
            List<Channel> channels = lsmChannels(reader, metadata);
            for (int z = 0; z < reader.getSizeZ(); z++) {
                for (int c = 0; c < reader.getSizeC(); c++) {
                    byte[] bytes = reader.openBytes(reader.getIndex(z, c, 0));
                    ImageProcessor processor;
                    if (reader.getPixelType() == FormatTools.UINT8) {
                        processor = new ByteProcessor(w, h, bytes, null);
                    } else {
                        short[] values = new short[(int) planePixels];
                        ByteBuffer.wrap(bytes).order(reader.isLittleEndian() ? ByteOrder.LITTLE_ENDIAN : ByteOrder.BIG_ENDIAN)
                                .asShortBuffer().get(values);
                        processor = new ShortProcessor(w, h, values, null);
                    }
                    stack.addSlice(channels.get(c).label(c), processor);
                }
            }
            ImagePlus image = new ImagePlus(path.getFileName().toString(), stack);
            image.setDimensions(reader.getSizeC(), reader.getSizeZ(), 1);
            image.setOpenAsHyperStack(reader.getSizeC() > 1);
            if (reader.getSizeC() > 1) image = new ij.CompositeImage(image, ij.CompositeImage.COMPOSITE);
            Calibration calibration = new Calibration();
            calibration.setUnit("microns");
            calibration.pixelWidth = microns(metadata.getPixelsPhysicalSizeX(0));
            calibration.pixelHeight = microns(metadata.getPixelsPhysicalSizeY(0));
            double z = microns(metadata.getPixelsPhysicalSizeZ(0));
            if (Double.isFinite(z) && z > 0) calibration.pixelDepth = z;
            image.setIgnoreGlobalCalibration(true);
            image.setCalibration(calibration);
            return image;
        }
    }

    private static List<Channel> lsmChannels(ZeissLSMReader reader, IMetadata metadata) {
        Map<String, Object> raw = reader.getSeriesMetadata();
        List<Channel> channels = new ArrayList<>();
        for (int c = 0; c < reader.getSizeC(); c++) {
            String dye = metadata.getChannelFluor(0, c);
            if (dye == null || dye.isBlank()) {
                // Bio-Formats flattens the acquired detector records in acquisition order.
                // Use this fallback only where there is exactly one labeled detector per channel.
                dye = detectorDye(reader, raw, c).orElse(null);
            }
            channels.add(new Channel(metadata.getChannelName(0, c), dye));
        }
        return channels;
    }

    private static Optional<String> detectorDye(ZeissLSMReader reader, Map<String, Object> raw, int channel) {
        String dyeKey = "DetectionChannel Dye Name";
        Map<String, Object> global = reader.getGlobalMetadata();
        if (reader.getSizeC() == 1 && Boolean.TRUE.equals(global.get("DetectionChannel Acquire"))) {
            return Optional.ofNullable(raw.get(dyeKey)).map(Object::toString);
        }
        for (int i = 1; i <= reader.getSizeC(); i++) {
            int detector = i;
            if (!global.entrySet().stream().anyMatch(e -> indexed(e.getKey(), "DetectionChannel Acquire", detector)
                    && Boolean.TRUE.equals(e.getValue()))) return Optional.empty();
        }
        long dyes = raw.keySet().stream().filter(key -> key.startsWith(dyeKey + " #")).count();
        long detectors = global.keySet().stream().filter(key -> key.startsWith("DetectionChannel Acquire #")).count();
        if (dyes != reader.getSizeC() || detectors != reader.getSizeC()) return Optional.empty();
        return raw.entrySet().stream().filter(e -> indexed(e.getKey(), dyeKey, channel + 1))
                .map(entry -> entry.getValue().toString()).findFirst();
    }

    private static boolean indexed(String key, String prefix, int index) {
        return key.matches(java.util.regex.Pattern.quote(prefix) + " #0*" + index);
    }

    private static void dimensions(int frames, boolean rgb, double x, double y) throws IOException {
        if (!Double.isFinite(x) || !Double.isFinite(y) || x <= 0 || y <= 0) {
            throw new IOException("Missing or invalid XY calibration in microns");
        }
        if (frames != 1) throw new IOException("Time series require a single time point");
        if (rgb) throw new IOException("RGB image. Export separate grayscale channels.");
    }

    private static double microns(Length size) {
        return size == null ? Double.NaN : size.value(UNITS.MICROMETER).doubleValue();
    }

    private static boolean differs(String a, String b) {
        return !a.isEmpty() && !b.isEmpty() && !a.equalsIgnoreCase(b);
    }

    private static String extension(Path path) {
        String name = path.getFileName().toString().toLowerCase(Locale.ROOT);
        int dot = name.lastIndexOf('.');
        return dot < 0 ? "" : name.substring(dot);
    }

    static String message(Throwable error) {
        String result = error.getMessage();
        return result == null || result.isBlank() ? error.getClass().getSimpleName() : result;
    }
}
