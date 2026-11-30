#!/usr/bin/env python3
"""Build public/synthetic folder fixtures with a known C2 and calibration."""
import argparse
from pathlib import Path
import struct

import numpy as np
import tifffile


def write_lsm(path, planes, micron_size):
    """A minimal two-channel Zeiss LSM container for Bio-Formats import tests."""
    height, width = planes.shape[1:]
    header = np.zeros((), dtype=np.dtype(tifffile.TIFF.CZ_LSMINFO).newbyteorder('<'))
    values = {
        'MagicNumber': 0x0400494C, 'StructureSize': header.dtype.itemsize,
        'DimensionX': width, 'DimensionY': height, 'DimensionZ': 1,
        'DimensionChannels': len(planes), 'DimensionTime': 1, 'DataType': 1,
        'VoxelSizeX': micron_size * 1e-6, 'VoxelSizeY': micron_size * 1e-6,
        'VoxelSizeZ': 1e-6, 'DimensionP': 1, 'DimensionM': 1,
    }
    for key, value in values.items():
        header[key] = value
    with tifffile.TiffWriter(path, byteorder='<') as tiff:
        tiff.write(planes, photometric='minisblack', planarconfig='separate',
                   metadata=None, extratags=[(34412, 'B', header.dtype.itemsize, header.tobytes(), False)])
        # Zeiss alternates acquisition and thumbnail IFDs.
        tiff.write(np.zeros((16, 16), dtype=np.uint8), subfiletype=1, metadata=None)
    with path.open('rb') as image:
        image.seek(4)
        image.seek(struct.unpack('<I', image.read(4))[0])
        entries, = struct.unpack('<H', image.read(2))
        directory = [struct.unpack('<HHII', image.read(12)) for _ in range(entries)]
    tag, = (offset for ident, _, _, offset in directory if ident == 34412)

    def entry(record, kind=0, data=b''):
        return struct.pack('<III', record, kind, len(data)) + data

    def text(record, value):
        return entry(record, 2, value.encode('ascii') + b'\0')

    def integer(record, value):
        return entry(record, 4, struct.pack('<I', value))

    # Synthetic acquisition records with one detector per saved channel.
    scan = entry(0x10000000) + entry(0x20000000)
    for index, dye in enumerate(('Alexa Fluor 488', 'Alexa Fluor 647'), 1):
        scan += entry(0x40000000) + integer(0x40000006, 1)
        scan += entry(0x60000000) + entry(0x70000000) + integer(0x7000000B, 1)
        scan += text(0x70000014, f'Ch{index}') + text(0x70000026, dye)
        scan += entry(0xFFFFFFFF) * 3
    scan += entry(0xFFFFFFFF) * 2
    names = [b'Ch1-T1\0', b'Ch1-T2\0']
    colors = struct.pack('<6I2I', 32 + sum(4 + len(n) for n in names), 2, 2, 24, 32, 0,
                         0x0000FF00, 0x00FF0000)
    colors += b''.join(struct.pack('<I', len(name)) + name for name in names)

    with path.open('r+b') as output:
        output.seek(0, 2)
        header['OffsetScanInformation'] = output.tell()
        output.write(scan)
        header['OffsetChannelColors'] = output.tell()
        output.write(colors)
        output.seek(tag)
        output.write(header.tobytes())


def write_tiff(path, pixels, micron_size=None):
    axes = 'CYX' if pixels.ndim == 3 else 'YX'
    options = dict(imagej=True, photometric='minisblack', metadata={'axes': axes})
    if micron_size is not None:
        options['metadata']['unit'] = 'microns'
        options['resolution'] = (1 / micron_size, 1 / micron_size)
    tifffile.imwrite(path, pixels, **options)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('public_crop', type=Path)
    parser.add_argument('output', type=Path)
    args = parser.parse_args()
    args.output.mkdir()
    with tifffile.TiffFile(args.public_crop) as source:
        hu = source.asarray()
        numerator, denominator = source.pages[0].tags["XResolution"].value
    pixel_size = denominator / numerator
    assert hu.ndim == 2 and hu.dtype == np.uint8
    blank = np.zeros_like(hu)
    write_lsm(args.output / '01 synthetic Zeiss.lsm', np.stack((blank, hu)), pixel_size)
    write_tiff(args.output / '02 public Hu.tif', np.stack((blank, hu)), pixel_size)
    write_tiff(args.output / '03 blank.tif', np.stack((blank, blank)), pixel_size)
    write_tiff(args.output / '04 removed during run.tif', np.stack((blank, hu)), pixel_size)
    write_tiff(args.output / '05 missing calibration.tif', np.stack((blank, hu)))
    write_tiff(args.output / '06 channel mismatch.tif', hu, pixel_size)
    (args.output / '07 unsupported.txt').write_text('Synthetic folder batch fixture.\n')


if __name__ == '__main__':
    main()
