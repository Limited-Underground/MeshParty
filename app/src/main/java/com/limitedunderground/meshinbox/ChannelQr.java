package com.limitedunderground.meshinbox;

import android.graphics.Bitmap;
import android.graphics.Color;

import com.google.zxing.BarcodeFormat;
import com.google.zxing.EncodeHintType;
import com.google.zxing.WriterException;
import com.google.zxing.common.BitMatrix;
import com.google.zxing.qrcode.QRCodeWriter;
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel;

import java.nio.charset.StandardCharsets;
import java.util.EnumMap;
import java.util.Map;

/** Draws a channel link as a QR code (0.2.5), with ZXing and no network access. */
final class ChannelQr {
    private ChannelQr() {}

    /** The code's modules with a four-module quiet border, one entry per module. */
    static BitMatrix matrix(String text) throws WriterException {
        Map<EncodeHintType, Object> hints = new EnumMap<>(EncodeHintType.class);
        // Medium error correction still scans from a phone screen with some glare.
        hints.put(EncodeHintType.ERROR_CORRECTION, ErrorCorrectionLevel.M);
        hints.put(EncodeHintType.CHARACTER_SET, StandardCharsets.UTF_8.name());
        hints.put(EncodeHintType.MARGIN, 4);
        return new QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 0, 0, hints);
    }

    /** A black-on-white bitmap about {@code size} pixels wide, each module a whole number of pixels. */
    static Bitmap bitmap(String text, int size) throws WriterException {
        BitMatrix modules = matrix(text);
        int count = modules.getWidth();
        int scale = Math.max(1, size / count);
        int width = count * scale;
        int[] pixels = new int[width * width];
        for (int y = 0; y < width; y++) {
            for (int x = 0; x < width; x++) {
                pixels[y * width + x] = modules.get(x / scale, y / scale) ? Color.BLACK : Color.WHITE;
            }
        }
        return Bitmap.createBitmap(pixels, width, width, Bitmap.Config.ARGB_8888);
    }
}
