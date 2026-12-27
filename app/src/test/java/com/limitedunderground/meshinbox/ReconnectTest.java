package com.limitedunderground.meshinbox;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.Manifest;
import android.app.Application;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothProfile;
import android.content.Context;
import android.content.Intent;
import android.os.Looper;
import android.os.PowerManager;

import com.limitedunderground.meshinbox.MeshService.Network;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.android.controller.ServiceController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowBluetoothDevice;
import org.robolectric.shadows.ShadowBluetoothGatt;
import org.robolectric.util.ReflectionHelpers;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Lost links: long dropouts (I-450), the phone's Bluetooth switch (I-560) and rebuilt screens (I-561). */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35, shadows = {ReconnectTest.Device.class, ReconnectTest.Gatt.class})
public class ReconnectTest {
    private record Attempt(boolean whenAvailable, BluetoothGattCallback callback, BluetoothGatt gatt) {}

    private static final List<Attempt> ATTEMPTS = new ArrayList<>();

    @Implements(BluetoothDevice.class)
    public static class Device extends ShadowBluetoothDevice {
        @Implementation
        protected BluetoothGatt connectGatt(Context context, boolean autoConnect, BluetoothGattCallback callback,
                                            int transport) {
            BluetoothGatt gatt = Shadow.newInstanceOf(BluetoothGatt.class);
            ATTEMPTS.add(new Attempt(autoConnect, callback, gatt));
            return gatt;
        }
    }

    /** A link that comes up and then stays silent. */
    @Implements(BluetoothGatt.class)
    public static class Gatt extends ShadowBluetoothGatt {
        @Implementation
        protected boolean requestMtu(int mtu) {
            return true;
        }
    }

    private Application app;
    private ServiceController<MeshService> controller;
    private MeshService service;

    @Before public void connected() {
        ATTEMPTS.clear();
        app = RuntimeEnvironment.getApplication();
        shadowOf(app).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT);
        controller = Robolectric.buildService(MeshService.class).create();
        service = controller.get();
        service.connect(Network.MESHTASTIC, BluetoothAdapter.getDefaultAdapter().getRemoteDevice("AA:BB:CC:DD:EE:01"));
        controller.withIntent(shadowOf(app).getNextStartedService()).startCommand(0, 1);
        assertEquals(1, ATTEMPTS.size());
        session("previouslyReady", true);
    }

    @After public void clean() {
        app.getSharedPreferences("settings", Context.MODE_PRIVATE).edit().clear().commit();
        ReflectionHelpers.setStaticField(MeshService.class, "keptCards", Map.of());
    }

    @Test public void waitsForTheRadioAfterTheQuickTries() {
        useUpQuickTries();
        assertEquals(7, ATTEMPTS.size());
        for (Attempt quick : ATTEMPTS.subList(0, 6)) assertFalse(quick.whenAvailable());
        assertTrue(last().whenAvailable());
        assertEquals("Waiting for radio…", status());
        // Hours later it still waits, on the same attempt.
        pass(6 * 3600);
        assertEquals(7, ATTEMPTS.size());
        assertEquals("Waiting for radio…", status());
        assertTrue(service.state(Network.MESHTASTIC).active());
    }

    /** Android may stay silent about a radio that is off, so the app's own timeout ends each try. */
    @Test public void waitsForARadioThatNeverAnswers() {
        drop();
        for (int seconds : new int[]{1, 2, 4, 8, 16, 1}) {
            pass(seconds);
            if (!last().whenAvailable()) pass(30);
        }
        assertEquals(7, ATTEMPTS.size());
        assertTrue(last().whenAvailable());
        assertEquals("Waiting for radio…", status());
    }

    @Test public void waitsAgainWhenWaitingEndsWithAnError() {
        useUpQuickTries();
        for (int i = 0; i < 20; i++) {
            drop();
            assertEquals("Reconnecting in 60 s", status());
            pass(60);
        }
        assertEquals(27, ATTEMPTS.size());
        assertTrue(last().whenAvailable());
    }

    @Test public void aLinkLostAtTheEdgeOfItsRangeNeverGivesUp() {
        useUpQuickTries();
        for (int i = 0; i < 20; i++) {
            answer();
            drop();
            assertTrue(service.state(Network.MESHTASTIC).active());
            pass(60);
        }
        assertEquals("Waiting for radio…", status());
    }

    @Test public void givesUpOnARadioThatAnswersButCannotStartASession() {
        useUpQuickTries();
        for (int i = 0; i < 5; i++) {
            assertTrue(service.state(Network.MESHTASTIC).active());
            answer();
            // The radio stays silent, so the first step times out.
            pass(12);
            pass(60);
        }
        assertFalse(service.state(Network.MESHTASTIC).active());
        assertEquals("Offline", status());
        int attempts = ATTEMPTS.size();
        pass(3600);
        assertEquals(attempts, ATTEMPTS.size());
    }

    @Test public void givesUpWhenThePairingWasRemoved() {
        session("paired", true); // the simulated radio is not paired any more
        for (int i = 0; i < 5; i++) {
            assertTrue(service.state(Network.MESHTASTIC).active());
            drop();
            pass(16);
        }
        assertFalse(service.state(Network.MESHTASTIC).active());
        assertEquals(5, ATTEMPTS.size());
    }

    @Test public void waitsStraightAwayWhenTheScreenIsOff() {
        shadowOf(app.getSystemService(PowerManager.class)).setIsInteractive(false);
        drop();
        assertEquals(2, ATTEMPTS.size());
        assertTrue(last().whenAvailable());
        assertEquals("Waiting for radio…", status());
    }

    @Test public void theSettingDoesNotCutAConnectionThatIsComingUp() {
        useUpQuickTries();
        answer();
        app.getSharedPreferences("settings", Context.MODE_PRIVATE).edit().putBoolean("reconnect", false).commit();
        idle();
        assertTrue(service.state(Network.MESHTASTIC).active());
    }

    @Test public void turningReconnectOffEndsTheWaiting() {
        useUpQuickTries();
        app.getSharedPreferences("settings", Context.MODE_PRIVATE).edit().putBoolean("reconnect", false).commit();
        idle();
        assertFalse(service.state(Network.MESHTASTIC).active());
        assertEquals("Offline", status());
        assertClosed(last());
        pass(3600);
        assertEquals(7, ATTEMPTS.size());
    }

    @Test public void disconnectEndsTheWaiting() {
        useUpQuickTries();
        service.disconnect(Network.MESHTASTIC);
        assertClosed(last());
        pass(3600);
        assertEquals(7, ATTEMPTS.size());
        assertEquals("Offline", status());
    }

    @Test public void bluetoothOffShowsAtOnceAndReconnectsWhenOn() {
        session("ready", true);
        bluetooth(BluetoothAdapter.STATE_TURNING_OFF);
        assertFalse(service.isConnected(Network.MESHTASTIC));
        assertClosed(last());
        assertEquals("Bluetooth is off", status());
        assertEquals("MeshParty reconnects when Bluetooth is on again.", service.notice(Network.MESHTASTIC));
        bluetooth(BluetoothAdapter.STATE_OFF);
        pass(3600);
        assertEquals(1, ATTEMPTS.size());

        bluetooth(BluetoothAdapter.STATE_TURNING_ON);
        assertEquals("Bluetooth is off", status());
        bluetooth(BluetoothAdapter.STATE_ON);
        assertEquals("", service.notice(Network.MESHTASTIC));
        pass(1);
        assertEquals(2, ATTEMPTS.size());
        assertFalse(last().whenAvailable());
        assertEquals("Reconnecting…", status());
    }

    @Test public void bluetoothOffStopsAPendingRetry() {
        drop();
        bluetooth(BluetoothAdapter.STATE_OFF);
        pass(3600);
        assertEquals(1, ATTEMPTS.size());
        assertEquals("Bluetooth is off", status());
    }

    @Test public void bluetoothOffEndsTheConnectionWhenReconnectIsOff() {
        app.getSharedPreferences("settings", Context.MODE_PRIVATE).edit().putBoolean("reconnect", false).commit();
        idle();
        bluetooth(BluetoothAdapter.STATE_OFF);
        assertEquals("Offline", status());
        assertEquals("Bluetooth was turned off on this phone.", service.notice(Network.MESHTASTIC));
        bluetooth(BluetoothAdapter.STATE_ON);
        pass(60);
        assertEquals(1, ATTEMPTS.size());
    }

    @Test public void turningReconnectOffWhileBluetoothIsOffEndsTheWaiting() {
        bluetooth(BluetoothAdapter.STATE_OFF);
        app.getSharedPreferences("settings", Context.MODE_PRIVATE).edit().putBoolean("reconnect", false).commit();
        idle();
        assertEquals("Offline", status());
        bluetooth(BluetoothAdapter.STATE_ON);
        pass(60);
        assertEquals(1, ATTEMPTS.size());
    }

    @Test public void aRebuiltScreenKeepsTheRadioCard() {
        session("previouslyReady", false);
        drop();
        String name = service.state(Network.MESHTASTIC).name();
        String notice = service.notice(Network.MESHTASTIC);
        assertEquals("The Bluetooth connection ended (Bluetooth status 147).", notice);
        service.screenRebuilding();
        controller.destroy();

        // A second rebuild before the screen reached the service must not lose the card either.
        Robolectric.buildService(MeshService.class).create().destroy();
        ServiceController<MeshService> next = Robolectric.buildService(MeshService.class).create();
        assertEquals(name, next.get().state(Network.MESHTASTIC).name());
        assertEquals("Offline", next.get().state(Network.MESHTASTIC).status());
        assertEquals(notice, next.get().notice(Network.MESHTASTIC));
        // Handed over once: closing the app afterwards clears it as before.
        next.get().screenAttached();
        next.destroy();
        MeshService later = Robolectric.buildService(MeshService.class).create().get();
        assertEquals("", later.state(Network.MESHTASTIC).name());
        assertEquals("", later.notice(Network.MESHTASTIC));
    }

    private void useUpQuickTries() {
        drop();
        for (int seconds : new int[]{1, 2, 4, 8, 16, 1}) {
            assertEquals("Reconnecting in " + seconds + " s", status());
            pass(seconds);
            if (!last().whenAvailable()) drop();
        }
    }

    private void answer() {
        Attempt attempt = last();
        attempt.callback().onConnectionStateChange(attempt.gatt(), BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_CONNECTED);
        idle();
    }

    private static void assertClosed(Attempt attempt) {
        assertTrue(shadowOf(attempt.gatt()).isClosed());
    }

    private void drop() {
        Attempt attempt = last();
        attempt.callback().onConnectionStateChange(attempt.gatt(), 147, BluetoothProfile.STATE_DISCONNECTED);
        idle();
    }

    private void bluetooth(int state) {
        app.sendBroadcast(new Intent(BluetoothAdapter.ACTION_STATE_CHANGED).putExtra(BluetoothAdapter.EXTRA_STATE, state));
        idle();
    }

    private String status() {
        return service.state(Network.MESHTASTIC).status();
    }

    private void session(String field, boolean value) {
        Map<?, ?> sessions = ReflectionHelpers.getField(service, "sessions");
        ReflectionHelpers.setField(sessions.get(Network.MESHTASTIC), field, value);
    }

    private static Attempt last() {
        return ATTEMPTS.get(ATTEMPTS.size() - 1);
    }

    private static void pass(long seconds) {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(seconds));
    }

    private static void idle() {
        shadowOf(Looper.getMainLooper()).idle();
    }
}
