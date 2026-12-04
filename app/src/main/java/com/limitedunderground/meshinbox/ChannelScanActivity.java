package com.limitedunderground.meshinbox;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Insets;
import android.os.Bundle;
import android.util.Log;
import android.view.WindowInsets;
import android.widget.Toast;

import com.journeyapps.barcodescanner.DecoratedBarcodeView;
import com.journeyapps.barcodescanner.DecoderFactory;
import com.journeyapps.barcodescanner.camera.CameraSettings;

/**
 * Scans one channel or contact QR code with the camera and returns its text (0.2.5, 0.2.6). The camera runs only
 * while this screen is open, and images stay on the phone. ZXing's own capture screen needs
 * AndroidX, which MeshParty does not use, so this screen asks for the camera itself.
 */
public final class ChannelScanActivity extends Activity {
    static final String EXTRA_LINK = "link";
    /** True when scanning a contact code (0.2.6); the prompts then name contacts. */
    static final String EXTRA_CONTACT = "contact";
    private static final int CAMERA_PERMISSION = 1;
    private static final String TAG = "ChannelScan";

    private DecoratedBarcodeView scanner;
    /** The decoder in use, for one log line when the screen closes (frame counts only, no content). */
    private volatile ScanDecoder active;
    private boolean done;
    private boolean contact;

    @Override protected void attachBaseContext(Context base) {
        super.attachBaseContext(AppLanguage.wrap(base));
    }

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        scanner = new DecoratedBarcodeView(this);
        // I-187 (2026-12-02): with ZXing's single "auto" focus a code on a PC screen took about
        // 12 s on a Note20. Continuous focus settles and follows the distance (Note20 log
        // 2026-12-04: lens position agreed with the laser distance every time).
        // I-226 (2026-12-04): the Note20 then never read the code at 28-42 cm in a dim room
        // (sensor gain about 10x). Metering on the centre exposes for the screen, not the
        // room; the decode area is the full preview width, not ZXing's default 80% box, so
        // a large code fits; and every frame is also read at half size, which survives the
        // noise (ScanDecoder). CameraSettings' other defaults are ZXing's own, as in 0.2.5.
        CameraSettings camera = new CameraSettings();
        camera.setFocusMode(CameraSettings.FocusMode.CONTINUOUS);
        camera.setMeteringEnabled(true);
        scanner.getBarcodeView().setCameraSettings(camera);
        scanner.getBarcodeView().setMarginFraction(0.0);
        DecoderFactory decoders = ScanDecoder.factory();
        scanner.getBarcodeView().setDecoderFactory(baseHints -> active = (ScanDecoder) decoders.createDecoder(baseHints));
        contact = getIntent().getBooleanExtra(EXTRA_CONTACT, false);
        scanner.setStatusText(getString(contact ? R.string.contact_scan_prompt : R.string.channel_scan_prompt));
        scanner.setOnApplyWindowInsetsListener((view, insets) -> {
            Insets safe = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            scanner.getStatusView().setPadding(safe.left, 0, safe.right, safe.bottom + 48);
            return insets;
        });
        setContentView(scanner);
        scanner.decodeSingle(result -> {
            if (done || result == null || result.getText() == null) return;
            done = true;
            setResult(RESULT_OK, new Intent().putExtra(EXTRA_LINK, result.getText()));
            finish();
        });
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.CAMERA}, CAMERA_PERMISSION);
        }
    }

    @Override protected void onResume() {
        super.onResume();
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) scanner.resume();
    }

    @Override protected void onPause() {
        ScanDecoder used = active;
        if (used != null && used.frames() > 0) Log.i(TAG, "Scan " + used.summary() + " read=" + done);
        scanner.pause();
        super.onPause();
    }

    @Override public void onRequestPermissionsResult(int request, String[] permissions, int[] grants) {
        super.onRequestPermissionsResult(request, permissions, grants);
        if (request != CAMERA_PERMISSION) return;
        if (grants.length > 0 && grants[0] == PackageManager.PERMISSION_GRANTED) {
            scanner.resume();
        } else {
            Toast.makeText(this, contact ? R.string.contact_scan_no_camera : R.string.channel_scan_no_camera, Toast.LENGTH_LONG).show();
            setResult(RESULT_CANCELED);
            finish();
        }
    }
}
