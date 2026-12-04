package com.limitedunderground.meshinbox;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.google.zxing.BarcodeFormat;
import com.google.zxing.DecodeHintType;
import com.google.zxing.EncodeHintType;
import com.google.zxing.LuminanceSource;
import com.google.zxing.PlanarYUVLuminanceSource;
import com.google.zxing.Result;
import com.google.zxing.ResultPoint;
import com.google.zxing.common.BitMatrix;
import com.google.zxing.qrcode.QRCodeWriter;
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel;
import com.journeyapps.barcodescanner.Decoder;
import com.journeyapps.barcodescanner.DefaultDecoderFactory;

import org.junit.Test;

import java.util.List;
import java.util.Map;
import java.util.Random;

/**
 * I-226: QR codes in noisy camera frames, on the JVM. The frames stand in for the Note20 looking at the
 * MPTest code on a PC screen from about 30 cm in a dim room: large modules (17 px), soft edges and sensor
 * noise above the 24-level flat-block limit of ZXing's HybridBinarizer.
 */
public class ScanDecoderTest {
    /** The MPTest channel link used in the 0.2.5 and 0.2.6 phone checks. */
    private static final String LINK = "https://meshtastic.org/e/?add=true#ChoSEL0LdrdAm7kGcM_M3RuROh0aBk1QVGVzdA";
    private static final int SIDE = 1080;

    @Test
    public void noisyFrameDefeatsTheZeroTwoSixDecoderButNotScanDecoder() {
        for (long seed = 1; seed <= 3; seed++) {
            byte[] frame = frame(17, 8, seed);
            LuminanceSource source = source(frame);
            // The 0.2.6 decoder: QR only with TRY_HARDER (PR #28).
            Decoder old = new DefaultDecoderFactory(List.of(BarcodeFormat.QR_CODE),
                    Map.of(DecodeHintType.TRY_HARDER, Boolean.TRUE), null, 0).createDecoder(Map.of());
            assertNull("seed " + seed, old.decode(source));

            ScanDecoder decoder = newDecoder();
            Result result = decoder.decode(source(frame));
            assertNotNull("seed " + seed, result);
            assertEquals(LINK, result.getText());
            assertEquals(1, decoder.halfReads());
        }
    }

    @Test
    public void cleanFrameReadsAtFullSizeFirst() {
        ScanDecoder decoder = newDecoder();
        Result result = decoder.decode(source(frame(9, 0, 7)));
        assertNotNull(result);
        assertEquals(LINK, result.getText());
        assertEquals(0, decoder.halfReads());
        assertTrue(decoder.summary(), decoder.summary().startsWith("frames=1 full=1 half=0 "));
    }

    @Test
    public void halfSizeReadReportsPointsInFullSizePixels() {
        byte[] frame = frame(17, 8, 1);
        ScanDecoder decoder = newDecoder();
        Result result = decoder.decode(source(frame));
        assertNotNull(result);
        // The code is centred, so its finder points lie well inside the full-size frame, not its top-left quarter.
        float maxX = 0, maxY = 0;
        for (ResultPoint point : result.getResultPoints()) {
            maxX = Math.max(maxX, point.getX());
            maxY = Math.max(maxY, point.getY());
        }
        assertTrue("x " + maxX, maxX > SIDE * 0.6f);
        assertTrue("y " + maxY, maxY > SIDE * 0.6f);
    }

    @Test
    public void emptyFrameReadsNothingAndCountsTheFrame() {
        ScanDecoder decoder = newDecoder();
        assertNull(decoder.decode(source(new byte[SIDE * SIDE])));
        assertEquals(1, decoder.frames());
    }

    @Test
    public void smallSourceIsNotHalved() {
        int side = 2 * ScanDecoder.MIN_HALF_SIDE - 2;
        ScanDecoder decoder = newDecoder();
        assertNull(decoder.decode(new PlanarYUVLuminanceSource(new byte[side * side], side, side, 0, 0, side, side, false)));
        assertEquals(0, decoder.halfReads());
    }

    @Test
    public void halfSourceAveragesEachTwoByTwoBlock() {
        byte[] pixels = {
                0, 4, (byte) 200, (byte) 255, 9,
                8, 1, (byte) 255, (byte) 250, 9,
                10, 10, 20, 21, 9,
        };
        HalfLuminanceSource half = HalfLuminanceSource.of(new PlanarYUVLuminanceSource(pixels, 5, 3, 0, 0, 5, 3, false));
        assertEquals(2, half.getWidth());
        assertEquals(1, half.getHeight());
        // (0+4+8+1+2)/4 = 3 and (200+255+255+250+2)/4 = 240, rounded to nearest.
        assertArrayEquals(new byte[]{3, (byte) 240}, half.getMatrix());
        assertArrayEquals(new byte[]{3, (byte) 240}, half.getRow(0, null));
    }

    @Test
    public void halfSourceUsesOnlyTheCropOfItsSource() {
        byte[] pixels = new byte[6 * 6];
        for (int i = 0; i < pixels.length; i++) pixels[i] = (byte) 250;
        for (int y = 2; y < 4; y++) for (int x = 2; x < 4; x++) pixels[y * 6 + x] = 10;
        HalfLuminanceSource half = HalfLuminanceSource.of(new PlanarYUVLuminanceSource(pixels, 6, 6, 2, 2, 2, 2, false));
        assertArrayEquals(new byte[]{10}, half.getMatrix());
    }

    private static ScanDecoder newDecoder() {
        return (ScanDecoder) ScanDecoder.factory().createDecoder(Map.of());
    }

    private static LuminanceSource source(byte[] frame) {
        return new PlanarYUVLuminanceSource(frame, SIDE, SIDE, 0, 0, SIDE, SIDE, false);
    }

    /** A square frame with the code centred: module size in pixels, Gaussian noise (levels), seed. */
    private static byte[] frame(int modulePx, double noise, long seed) {
        BitMatrix code;
        try {
            code = new QRCodeWriter().encode(LINK, BarcodeFormat.QR_CODE, 0, 0,
                    Map.of(EncodeHintType.ERROR_CORRECTION, ErrorCorrectionLevel.M, EncodeHintType.MARGIN, 4));
        } catch (Exception e) {
            throw new AssertionError(e);
        }
        int size = code.getWidth() * modulePx, offset = (SIDE - size) / 2;
        double[] image = new double[SIDE * SIDE];
        for (int y = 0; y < SIDE; y++) {
            for (int x = 0; x < SIDE; x++) {
                int u = x - offset, v = y - offset;
                boolean inside = u >= 0 && v >= 0 && u < size && v < size;
                image[y * SIDE + x] = inside ? (code.get(u / modulePx, v / modulePx) ? 40 : 190) : 170;
            }
        }
        image = boxBlur(boxBlur(image));
        Random random = new Random(seed);
        byte[] out = new byte[SIDE * SIDE];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) Math.max(0, Math.min(255, Math.round(image[i] + random.nextGaussian() * noise)));
        }
        return out;
    }

    /** A 3x3 box blur, for the soft edges of a real lens. */
    private static double[] boxBlur(double[] in) {
        double[] out = new double[in.length];
        for (int y = 0; y < SIDE; y++) {
            for (int x = 0; x < SIDE; x++) {
                double sum = 0;
                for (int dy = -1; dy <= 1; dy++) {
                    for (int dx = -1; dx <= 1; dx++) {
                        int yy = Math.max(0, Math.min(SIDE - 1, y + dy)), xx = Math.max(0, Math.min(SIDE - 1, x + dx));
                        sum += in[yy * SIDE + xx];
                    }
                }
                out[y * SIDE + x] = sum / 9;
            }
        }
        return out;
    }
}
