package com.limitedunderground.meshinbox;

import com.google.zxing.LuminanceSource;

/**
 * A camera frame at half size, each pixel the average of a 2x2 block (I-226). Averaging four pixels halves
 * the sensor noise. ZXing's HybridBinarizer treats an 8x8 block as flat only when its brightness range is
 * at most 24 levels; at about 5 levels of noise, flat areas inside large modules break into speckle and the
 * finder patterns are lost. The half-size copy keeps them clean. It is also a quarter of the work.
 */
final class HalfLuminanceSource extends LuminanceSource {
    private final byte[] pixels;

    private HalfLuminanceSource(byte[] pixels, int width, int height) {
        super(width, height);
        this.pixels = pixels;
    }

    /** The half-size copy of {@code source}; its width and height are rounded down. */
    static HalfLuminanceSource of(LuminanceSource source) {
        int sourceWidth = source.getWidth();
        int width = sourceWidth / 2, height = source.getHeight() / 2;
        byte[] in = source.getMatrix();
        byte[] out = new byte[width * height];
        for (int y = 0; y < height; y++) {
            int row = 2 * y * sourceWidth;
            for (int x = 0; x < width; x++) {
                int i = row + 2 * x;
                int sum = (in[i] & 0xff) + (in[i + 1] & 0xff) + (in[i + sourceWidth] & 0xff) + (in[i + sourceWidth + 1] & 0xff);
                out[y * width + x] = (byte) ((sum + 2) >> 2);
            }
        }
        return new HalfLuminanceSource(out, width, height);
    }

    @Override public byte[] getRow(int y, byte[] row) {
        if (y < 0 || y >= getHeight()) throw new IllegalArgumentException("Requested row is outside the image: " + y);
        int width = getWidth();
        if (row == null || row.length < width) row = new byte[width];
        System.arraycopy(pixels, y * width, row, 0, width);
        return row;
    }

    @Override public byte[] getMatrix() {
        return pixels;
    }
}
