package com.limitedunderground.meshinbox;

import com.google.zxing.BarcodeFormat;
import com.google.zxing.DecodeHintType;
import com.google.zxing.LuminanceSource;
import com.google.zxing.MultiFormatReader;
import com.google.zxing.Reader;
import com.google.zxing.Result;
import com.google.zxing.ResultPoint;
import com.journeyapps.barcodescanner.Decoder;
import com.journeyapps.barcodescanner.DecoderFactory;

import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/**
 * Reads QR codes from camera frames (I-226). Each frame is tried as it is, as ZXing's own decoder does, and
 * if that finds nothing, again at half size ({@link HalfLuminanceSource}), which survives the sensor noise of
 * a dim room. Counts what it does, so the scan screen can log one line when it closes.
 */
final class ScanDecoder extends Decoder {
    /** Below this many pixels a side, a half-size copy is too small to hold a code. */
    static final int MIN_HALF_SIDE = 160;

    private volatile boolean half;
    private volatile int frames;
    private volatile int fullReads;
    private volatile int halfReads;
    private volatile long nanos;

    ScanDecoder(Reader reader) {
        super(reader);
    }

    /** Decoders for the scan screen: QR codes only, ZXing's default effort (no TRY_HARDER). */
    static DecoderFactory factory() {
        return baseHints -> {
            Map<DecodeHintType, Object> hints = new EnumMap<>(DecodeHintType.class);
            hints.putAll(baseHints);
            hints.put(DecodeHintType.POSSIBLE_FORMATS, List.of(BarcodeFormat.QR_CODE));
            MultiFormatReader reader = new MultiFormatReader();
            reader.setHints(hints);
            return new ScanDecoder(reader);
        };
    }

    @Override public Result decode(LuminanceSource source) {
        long start = System.nanoTime();
        try {
            half = false;
            Result result = super.decode(source);
            if (result != null) {
                fullReads++;
                return result;
            }
            if (source.getWidth() < 2 * MIN_HALF_SIDE || source.getHeight() < 2 * MIN_HALF_SIDE) return null;
            half = true;
            result = super.decode(HalfLuminanceSource.of(source));
            if (result == null) return null;
            halfReads++;
            return doubled(result);
        } finally {
            half = false;
            frames++;
            nanos += System.nanoTime() - start;
        }
    }

    /** Finder points seen in the half-size copy are drawn on the full-size preview. */
    @Override public void foundPossibleResultPoint(ResultPoint point) {
        super.foundPossibleResultPoint(half ? new ResultPoint(point.getX() * 2, point.getY() * 2) : point);
    }

    /** One line for the log: frames tried, reads at full and half size, average time per frame. */
    String summary() {
        int tried = frames;
        long averageMs = tried == 0 ? 0 : nanos / tried / 1_000_000;
        return "frames=" + tried + " full=" + fullReads + " half=" + halfReads + " avgMs=" + averageMs;
    }

    int frames() {
        return frames;
    }

    int halfReads() {
        return halfReads;
    }

    private static Result doubled(Result result) {
        ResultPoint[] points = result.getResultPoints();
        ResultPoint[] scaled = null;
        if (points != null) {
            scaled = new ResultPoint[points.length];
            for (int i = 0; i < points.length; i++) {
                scaled[i] = points[i] == null ? null : new ResultPoint(points[i].getX() * 2, points[i].getY() * 2);
            }
        }
        Result copy = new Result(result.getText(), result.getRawBytes(), result.getNumBits(), scaled,
                result.getBarcodeFormat(), result.getTimestamp());
        copy.putAllMetadata(result.getResultMetadata());
        return copy;
    }
}
