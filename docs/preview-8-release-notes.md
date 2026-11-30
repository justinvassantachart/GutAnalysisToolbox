# Apple Silicon Preview 8 · MacroFork folder batch

Preview 8 adds **Batch from Folder [MacroFork]** under **Plugins → GAT MacroFork
→ Analyse Neurons**. Choose a folder, review its file and calibration checks,
select the neuron channel from labeled thumbnails, and verify detections on
one field before applying those settings to the batch.

- Imports single-series Zeiss LSM through Fiji’s Bio-Formats and accepts
  calibrated ImageJ TIFFs. The channel chooser shows available acquisition
  metadata and lets the researcher select the marker channel.
- Runs the existing MacroFork neuron segmentation and exports in isolated
  Fiji processes. Results include a summary CSV, per-image counts and
  overlays, ROI ZIPs, label images and status for skipped or failed inputs.
- Makes five display-only fields optional for Fiji macro dispatch. The
  generated MacroFork additions handle verified zero detections separately
  from inference failures. Interactive single-image analysis keeps its
  existing menu, review and settings.

See [installation and usage](https://github.com/justinvassantachart/GutAnalysisToolbox/blob/apple-silicon-preview-8/docs/preview-8-setup.md) and the release page for the
exact package hash and validation results. The
[Preview 7 design and compatibility evidence](https://github.com/justinvassantachart/GutAnalysisToolbox/blob/apple-silicon-preview-7/docs/preview-7-release-notes.md)
describes the inherited inference and alignment limits. Full-resolution,
unrescaled 2048×2048 inference remains outside that validated scope.
