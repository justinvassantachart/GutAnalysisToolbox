// Run only in a separate Fiji instance. Drives production menus with public/synthetic inputs.
import groovy.json.JsonOutput
import ij.IJ
import ij.Menus
import ij.WindowManager
import java.awt.Component
import java.awt.Container
import java.awt.Dialog
import java.awt.Window
import java.awt.GraphicsEnvironment
import java.awt.Menu
import java.awt.image.BufferedImage
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.zip.ZipFile
import javax.imageio.ImageIO
import javax.swing.*

class FolderBatchUiDriver {
    static def edt(Closure action) {
        if (SwingUtilities.isEventDispatchThread()) return action()
        def result
        Throwable failure
        SwingUtilities.invokeAndWait {
            try {
                result = action()
            } catch (Throwable e) {
                failure = e
            }
        }
        if (failure != null) throw failure
        return result
    }

    static def waitFor(String name, int seconds, Closure predicate) {
        long deadline = System.nanoTime() + seconds * 1_000_000_000L
        while (System.nanoTime() < deadline) {
            def result = edt(predicate)
            if (result) return result
            Thread.sleep(180)
        }
        throw new IllegalStateException("Timed out waiting for " + name)
    }

    static List<Component> components(Component root) {
        List<Component> all = [root]
        if (root instanceof Container) root.components.each { all.addAll(components(it)) }
        return all
    }

    static def button(JDialog dialog, String text) {
        return components(dialog).find { it instanceof AbstractButton && it.text == text }
    }

    static List table(JDialog dialog) {
        def table = components(dialog).find { it instanceof JTable }
        return (0..<table.rowCount).collect { row ->
            (0..<table.columnCount).collect { col -> table.getValueAt(row, col) }
        }
    }

    static void screenshot(JDialog dialog, Path path) {
        edt {
            def image = new BufferedImage(dialog.width, dialog.height, BufferedImage.TYPE_INT_RGB)
            def graphics = image.createGraphics()
            try {
                dialog.printAll(graphics)
            } finally {
                graphics.dispose()
            }
            ImageIO.write(image, 'PNG', path.toFile())
        }
    }

    static int verifyField(Path path, int count) {
        Path imageDir = path
        String labelFile = 'Neuron_label_MAX_field_batch.tif'
        def label = IJ.openImage(imageDir.resolve(labelFile).toString())
        assert label != null && label.width == 175 && label.height == 175
        assert Math.abs(label.calibration.pixelWidth - 1.5144539484843345) < 0.00001
        def ids = new HashSet<Integer>()
        for (int i = 0; i < label.width * label.height; i++) {
            int id = label.getProcessor().get(i)
            if (id > 0) ids.add(id)
        }
        label.flush()
        assert ids.size() == count
        def overlay = ImageIO.read(imageDir.resolve('segmentation_preview/Neuron_roi_overlay_composite.jpg').toFile())
        assert overlay != null && overlay.width == 175 && overlay.height == 175
        new ZipFile(imageDir.resolve('Neuron_ROIs_field_batch.zip').toFile()).withCloseable { rois ->
            assert rois.size() == count && rois.stream().allMatch { it.name.endsWith('.roi') }
        }
        return ids.size()
    }

    static Map run(Path fixtures, Path report) {
        assert !GraphicsEnvironment.isHeadless()
        assert System.getProperty('os.arch') == 'aarch64'
        assert Menus.getCommands().containsKey(' Analyse Neurons [MacroFork]')
        assert Menus.getCommands().get('Batch from Folder [MacroFork]').contains('FolderBatchPlugin')
        assert Menus.getCommands().containsKey('GATV2')
        def launcher = edt {
            def bar = Menus.getMenuBar()
            def macroFork = (0..<bar.menuCount).collect { bar.getMenu(it) }.find { it.label == 'GAT MacroFork' }
            assert macroFork != null
            def items = (0..<macroFork.itemCount).collect { macroFork.getItem(it) }
            def singleImage = items.find { it.label.trim() == 'Analyse Neurons [MacroFork]' }
            assert singleImage != null && !(singleImage instanceof Menu)
            def batch = items.find { it.label.trim() == 'Batch from Folder' }
            assert batch != null && !(batch instanceof Menu)
            return batch
        }
        assert Menus.getCommands().containsKey(launcher.actionCommand)
        IJ.doCommand(launcher.actionCommand)
        JDialog dialog = waitFor('production folder dialog', 30) {
            Window.windows.find { it instanceof JDialog && it.showing && it.title.contains('Batch from Folder [MacroFork]') }
        }
        edt {
            assert !button(dialog, 'Run Batch').enabled
            SwingUtilities.invokeLater { button(dialog, 'Choose Folder…').doClick() }
        }
        JFileChooser chooser = waitFor('real folder chooser', 20) {
            Window.windows.findResult { window ->
                window.showing ? components(window).find { it instanceof JFileChooser && it.showing } : null
            }
        }
        edt {
            chooser.selectedFile = fixtures.toFile()
            chooser.approveSelection()
        }
        def c2 = waitFor('Bio-Formats C2 thumbnail', 40) {
            components(dialog).find {
                it instanceof JToggleButton && it.enabled && it.text.startsWith('C2 ·') && it.icon?.iconWidth > 10
            }
        }
        def scanned = edt { table(dialog) }
        assert scanned.find { it[0] == '05 missing calibration.tif' }[3].contains('calibration')
        assert scanned.find { it[0] == '06 channel mismatch.tif' }[3].contains('Channel count')
        assert scanned.find { it[0] == '07 unsupported.txt' }[3].contains('Unsupported file')
        assert c2.text.contains('Alexa Fluor 647')
        assert !c2.selected && !edt { button(dialog, 'Run Batch').enabled }
        screenshot(dialog, report.resolve('channels.png'))
        edt { c2.doClick() }
        SwingUtilities.invokeLater { button(dialog, 'Advanced…').doClick() }
        def advanced = waitFor('advanced settings', 20) {
            Window.windows.find { it instanceof JDialog && it.showing && it.title == 'Detection Settings' }
        }
        edt {
            def controls = components(advanced).findAll { it instanceof JSpinner }
            controls[0].value = 0.3d
            controls[1].value = 0.7d
            button(advanced, 'OK').doClick()
        }
        edt { button(dialog, 'Preview Detections').doClick() }
        boolean accepted = waitFor('detection preview', 180) {
            def error = components(dialog).find { it instanceof JLabel && it.text?.startsWith('Fiji stopped') }
            if (error) throw new IllegalStateException(error.text)
            button(dialog, 'Run Batch').enabled
        }
        assert accepted
        def previewText = edt {
            components(dialog).find {
                it instanceof JLabel && it.text?.contains('detections') && it.icon?.iconWidth > 10
            }.text
        }
        int previewCount = (previewText =~ /([0-9]+) detections/)[0][1] as int
        assert previewCount == 59 && previewText.contains('01 synthetic Zeiss.lsm · C2')
        screenshot(dialog, report.resolve('detections.png'))
        // Simulate a real file disappearing after scan, with other inputs still available.
        Path removed = fixtures.resolve('04 removed during run.tif')
        byte[] saved = Files.readAllBytes(removed)
        Files.delete(removed)
        List result
        try {
            edt { button(dialog, 'Run Batch').doClick() }
            waitFor('batch progress', 24) {
                components(dialog).any { it instanceof JLabel && it.text?.startsWith('Analysing ') }
            }
            waitFor('batch completion', 420) { button(dialog, 'Open Results Folder').enabled }
            result = edt { table(dialog) }
        } finally {
            Files.write(removed, saved, StandardOpenOption.CREATE_NEW)
        }
        assert result.find { it[0] == '01 synthetic Zeiss.lsm' }[1..2] == ['Complete', previewCount]
        assert result.find { it[0] == '02 public Hu.tif' }[1..2] == ['Complete', previewCount]
        assert result.find { it[0] == '03 blank.tif' }[1..2] == ['Complete', 0]
        assert result.find { it[0] == '04 removed during run.tif' }[1] == 'Failed'
        assert result.findAll { it[1] == 'Skipped' }.size() == 3
        assert edt { components(dialog).find { it instanceof JProgressBar }.string } == '7 / 7'
        def output
        Files.list(fixtures).withCloseable { stream ->
            output = stream.filter { Files.isDirectory(it) && it.fileName.toString().startsWith('GAT Batch ') }
                    .sorted().reduce { previous, next -> next }.orElseThrow()
        }
        assert Files.exists(output.resolve('batch_counts.csv'))
        def verified = [:]
        result.findAll { it[1] == 'Complete' }.each { row ->
            verified[row[0]] = verifyField(output.resolve('Images').resolve(row[0]), row[2] as int)
        }
        screenshot(dialog, report.resolve('results.png'))
        edt { dialog.dispose() }
        // The existing command still opens its ordinary parameter interface.
        ij.IJ.doCommand(' Analyse Neurons [MacroFork]')
        Dialog single = waitFor('single-image command dialog', 30) {
            Window.windows.find { it instanceof java.awt.Dialog && it.showing && it.title.trim() == 'Analyse Neurons [MacroFork]' }
        }
        edt { single.dispose() }
        return [status:'PASS', architecture:System.getProperty('os.arch'), imagej:IJ.version,
                registeredMenu:'Batch from Folder [MacroFork]', menuPath:['GAT MacroFork', 'Batch from Folder'],
                selectedChannel:2, previewCount:previewCount,
                exportedLabelCounts:verified, singleImageParameterDialog:true,
                rows:result.collect { [file:it[0], status:it[1], count:it[2]] }]
    }
}

Path fixtures = Path.of(System.getProperty('gat.folder.probe.fixtures'))
Path report = Path.of(System.getProperty('gat.folder.probe.report'))
Files.createDirectories(report)
try {
    Map result = FolderBatchUiDriver.run(fixtures, report)
    Files.writeString(report.resolve('report.json'), JsonOutput.prettyPrint(JsonOutput.toJson(result)) + '\n')
    println(result)
    System.exit(0)
} catch (Throwable error) {
    error.printStackTrace()
    System.exit(2)
}
