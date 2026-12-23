package com.limitedunderground.meshinbox;

import static org.junit.Assert.assertEquals;

import android.app.NotificationManager;

import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

/** I-387: the radio service follows a language switch without being recreated. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class LanguageSwitchServiceTest {
    @After public void english() {
        RuntimeEnvironment.setQualifiers("en");
    }

    @Test public void notificationCategoriesAreRenamedWhenTheLanguageChanges() {
        RuntimeEnvironment.setQualifiers("en");
        MeshService service = Robolectric.setupService(MeshService.class);
        NotificationManager notifications = service.getSystemService(NotificationManager.class);
        assertEquals("Radio connections", notifications.getNotificationChannel("connected_radios").getName().toString());

        RuntimeEnvironment.setQualifiers("de");
        service.onConfigurationChanged(service.getApplication().getResources().getConfiguration());
        assertEquals("Funkverbindungen", notifications.getNotificationChannel("connected_radios").getName().toString());
    }

    /** I-451: a notice shown on the Radios card follows a later language switch. */
    @Test public void radioNoticeFollowsTheLanguage() {
        RuntimeEnvironment.setQualifiers("en");
        MeshService service = Robolectric.setupService(MeshService.class);
        // Without the Nearby devices permission, connecting leaves a notice and touches no radio.
        service.connect(MeshService.Network.MESHTASTIC, null);
        assertEquals("Allow Nearby devices to connect to this radio.", service.notice(MeshService.Network.MESHTASTIC));

        RuntimeEnvironment.setQualifiers("de");
        service.onConfigurationChanged(service.getApplication().getResources().getConfiguration());
        assertEquals("Erlaube „Geräte in der Nähe“, um dich mit diesem Funkgerät zu verbinden.",
                service.notice(MeshService.Network.MESHTASTIC));
    }
}
