package Features.Macros;

import ij.ImagePlus;
import ij.ImageStack;
import ij.io.FileSaver;
import ij.measure.Calibration;
import ij.process.ShortProcessor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class FolderBatchImagesTest {
    @TempDir Path folder;

    @Test
    void tiffInspectionAndProjectionPreserveCalibrationAndChannelOrder() throws Exception {
        writeStack(folder.resolve("calibrated.TIF"), true, 2, 2);
        FolderBatchImages.Entry entry = FolderBatchImages.inspect(folder).get(0);
        assertNull(entry.problem);
        assertEquals(2, entry.channels.size());
        assertEquals(2, entry.z);
        assertEquals(0.625, entry.pixelWidth, 1e-6);
        assertEquals(0.5, entry.pixelHeight, 1e-6);

        ImagePlus image = FolderBatchImages.openProjection(entry);
        try {
            assertArrayEquals(new int[]{8, 8, 2, 1, 1}, image.getDimensions());
            assertEquals(21, image.getStack().getProcessor(1).get(0));
            assertEquals(22, image.getStack().getProcessor(2).get(0));
            assertEquals(0.625, image.getCalibration().pixelWidth, 1e-6);
            assertEquals(0.5, image.getCalibration().pixelHeight, 1e-6);
        } finally {
            image.flush();
        }
    }

    @Test
    void folderFlagsInvalidFilesAndMismatchedChannels() throws Exception {
        writeStack(folder.resolve("a.tif"), true, 2, 1);
        writeStack(folder.resolve("b.tif"), true, 1, 1);
        writeStack(folder.resolve("c.tif"), false, 2, 1);
        Files.writeString(folder.resolve("d.txt"), "not an image");
        List<FolderBatchImages.Entry> entries = FolderBatchImages.inspect(folder);
        assertEquals(4, entries.size());
        assertNull(entries.get(0).problem);
        assertEquals("Channel count differs from preview", entries.get(1).incompatibility(entries.get(0)));
        assertTrue(entries.get(2).problem.contains("calibration"));
        assertEquals("Unsupported file type", entries.get(3).problem);
        Files.writeString(entries.get(0).path, "changed");
        IOException error = assertThrows(IOException.class, () -> FolderBatchImages.openProjection(entries.get(0)));
        assertTrue(error.getMessage().contains("changed since folder scan"));
    }

    private static void writeStack(Path path, boolean calibrated, int channels, int slices) {
        ImageStack stack = new ImageStack(8, 8);
        for (int z = 1; z <= slices; z++) {
            for (int c = 1; c <= channels; c++) {
                ShortProcessor plane = new ShortProcessor(8, 8);
                plane.setValue(10 * z + c);
                plane.fill();
                stack.addSlice(plane);
            }
        }
        ImagePlus img = new ImagePlus(path.getFileName().toString(), stack);
        img.setDimensions(channels, slices, 1);
        img.setOpenAsHyperStack(true);
        if (calibrated) {
            Calibration calibration = new Calibration();
            calibration.setUnit("microns");
            calibration.pixelWidth = 0.625;
            calibration.pixelHeight = 0.5;
            img.setCalibration(calibration);
        }
        assertTrue(new FileSaver(img).saveAsTiff(path.toString()));
        img.flush();
    }
}
