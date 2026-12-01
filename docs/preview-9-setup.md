# Apple Silicon Preview 9 · Batch from Folder

Use native arm64 Fiji on macOS 14 or newer. Use Fiji’s bundled Java 21 and the
matching GAT models and update sites, including Bio-Formats. This download is an
overlay for an existing Fiji installation.

## Install

1. Download the ZIP and matching SHA-256 file. Verify the ZIP with
   `shasum -a 256 -c GAT-2.0.1-apple-silicon.9-macos-arm64-preview.zip.sha256`.
2. Quit Fiji. Back up the existing GAT plugin, native worker directories, and
   saved MacroFork settings outside Fiji.
3. Extract the ZIP into a staging folder. In the Fiji data root that contains
   `plugins/`, `scripts/`, and `models/`, replace the old GAT plugin JAR with
   the packaged JAR. Replace both complete `gat-native-inference/` and
   `gat-native-alignment/` directories alongside `plugins/`.
4. Replace `scripts/GAT MacroFork/` with the packaged directory. Copy your
   backed-up `gat_settings [MacroFork].ijm` into its `Tools/commands/` folder.
   For a first MacroFork install, you can copy the original `gat_settings.ijm`
   there under the MacroFork filename.
5. Restart Fiji and initialize DeepImageJ if needed. The installation uses
   the existing Fiji models and plugins. The native worker library JARs stay
   inside their worker directories.

## Run a folder

1. Open **GAT MacroFork → Batch from Folder** from the top menu bar. It
   appears directly below **Analyse Neurons [MacroFork]**.
2. Choose a folder. Review the file list and select an image to represent the
   batch. Eligible files are calibrated grayscale TIFFs and single-series Zeiss
   LSM files. Multichannel data keep their acquisition channel order. For Z
   stacks, the workflow uses a maximum-intensity projection across all slices
   within each channel. Time series require an exported single time point.
3. Select the thumbnail for the channel containing Hu or HuC/D. Channel names
   and dye labels come from the file when available. Confirm the antibody from
   your staining records. Check channel order across files that lack labels.
4. Click **Preview Detections** and review the outlines and count. **Advanced**
   has probability and overlap controls, initially read from the installed
   MacroFork settings. Changes require a new preview.
5. Click **Run Batch**. Fiji processes eligible inputs in order and reports
   each result, skip or failure. Use **Stop After Current File** to retain
   completed work and mark the remaining eligible inputs as stopped.

**Open Results Folder** opens the run directory created inside the selected
folder. Use `batch_counts.csv` for per-file counts, settings, and status.
Each completed field has a folder in `Images/` with the count CSV, outlined
preview, label TIFF, projected image, ROI ZIP, and macro log. A successful
field with no detections has count zero. A model or export failure is reported
as failed with a blank count.

This workflow counts neurons automatically and uses the legacy MacroFork
preprocessing, StarDist, and export path. Fiji launches an isolated analysis
process for each preview or field, so startup contributes to the elapsed time.
The single-image MacroFork menu remains the workflow for manual ROI editing,
ganglia and spatial analysis.
