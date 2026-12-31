package home.cardcopier;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.app.Application;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.nfc.NfcAdapter;
import android.provider.Settings;
import android.view.View;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowChoreographer;
import org.robolectric.shadows.ShadowNfcAdapter;

import java.time.Duration;

/** Updates as the person sees them, and above all that they stay out of the way of the cards. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35, qualifiers = "w411dp-h891dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class UpdateScreenTest {
    private Application app;
    private UpdaterTest.FakeGitHub github;
    private ActivityController<MainActivity> phone;

    @Before
    public void setUp() throws Exception {
        ShadowChoreographer.setPaused(true);
        ShadowChoreographer.setFrameDelay(Duration.ofMillis(16));
        app = RuntimeEnvironment.getApplication();
        ShadowNfcAdapter.setNfcHardwareExists(true);
        shadowOf(app.getPackageManager()).setSystemFeature(PackageManager.FEATURE_NFC, true);
        ((ShadowNfcAdapter) Shadow.extract(NfcAdapter.getDefaultAdapter(app))).setEnabled(true);
        shadowOf(app.getPackageManager()).setCanRequestPackageInstalls(true);
        UpdaterTest.installed(1);
        github = new UpdaterTest.FakeGitHub();
        Updater.instance = new Updater(app, github.releases());
    }

    @After
    public void tearDown() {
        github.stop();
        Updater.instance = null;
    }

    @Test
    public void copyingWorksWithoutAConnection() throws Exception {
        github.stop();
        MainActivity a = open();
        FakeTag blank = FakeTag.ev1Small(2);
        a.tap(CopierTest.yotoCard(CopierTest.FLUTE, 1));
        UiPreviewTest.idle(1500);
        a.tap(blank);
        UiPreviewTest.idle(800);
        assertNotNull(shows(a, "Copied playlist " + CardLogic.yotoId(CopierTest.FLUTE)));
        assertFalse(blank.log.isEmpty());
        assertNull("not a word about updates", shows(a, "Update now"));
    }

    @Test
    public void aCardTappedDuringAnUpdateIsNotTouched() throws Exception {
        MainActivity a = open();
        a.tap(CopierTest.yotoCard(CopierTest.FLUTE, 1));
        UiPreviewTest.idle(1500);
        newVersion(a);
        UiPreviewTest.click(root(a), "Update now");
        assertEquals(Updater.Doing.INSTALLING, Updater.instance.doing());
        FakeTag blank = FakeTag.ev1Small(2);
        a.tap(blank);
        UiPreviewTest.idle(500);
        assertTrue("nothing was written", blank.log.isEmpty());
        assertNotNull(shows(a, "Card Copier is updating"));
    }

    @Test
    public void aNewVersionIsOfferedAtTheTop() throws Exception {
        MainActivity a = open();
        assertNull(shows(a, "Version 2 is ready"));
        newVersion(a);
        assertNotNull(shows(a, "Version 2 is ready"));
        assertNotNull(shows(a, "It installs itself once you leave the app."));
        phone.pause().stop(); // leaving
        UpdaterTest.settle(Updater.instance);
        assertEquals(Updater.Doing.INSTALLING, Updater.instance.doing());
    }

    @Test
    public void theButtonSaysHowItWent() throws Exception {
        MainActivity a = open();
        github.publish(1, "1", new byte[]{1});
        UiPreviewTest.click(root(a), "Check for updates");
        UpdaterTest.settle(Updater.instance);
        UiPreviewTest.idle(500);
        assertNotNull(shows(a, "You have the newest version."));
        github.stop();
        UiPreviewTest.click(root(a), "Check for updates");
        UpdaterTest.settle(Updater.instance);
        UiPreviewTest.idle(500);
        assertNotNull(shows(a, "Couldn't reach GitHub. Only updates need the internet: copying works without it."));
    }

    @Test
    public void asksForAndroidsOkOnceAndATappedCardComesFirst() throws Exception {
        shadowOf(app.getPackageManager()).setCanRequestPackageInstalls(false);
        MainActivity a = open();
        assertTrue(UiPreviewTest.sheet().isShowing());
        a.tap(CopierTest.yotoCard(CopierTest.FLUTE, 1));
        UiPreviewTest.idle(300);
        assertFalse("the card comes first", UiPreviewTest.sheet().isShowing());

        phone.pause().stop();
        phone.restart().start().resume();
        UiPreviewTest.idle(1500);
        assertTrue("it wasn't answered, so it asks again", UiPreviewTest.sheet().isShowing());
        UiPreviewTest.click(UiPreviewTest.sheet().getWindow().getDecorView(), "Turn on updates");
        UiPreviewTest.idle(500);
        Intent i = shadowOf(a).getNextStartedActivity();
        assertEquals(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, i.getAction());
        assertEquals("package:" + app.getPackageName(), i.getDataString());

        phone.pause().stop();
        shadowOf(app.getPackageManager()).setCanRequestPackageInstalls(true);
        phone.restart().start().resume();
        UiPreviewTest.idle(1500);
        assertFalse(UiPreviewTest.sheet().isShowing());
        assertNotNull(shows(a, "Updates are on"));
        assertNull(shows(a, "Let it install updates…"));
    }

    // ------------------------------------------------------------------ helpers

    private MainActivity open() {
        phone = Robolectric.buildActivity(MainActivity.class).setup();
        UiPreviewTest.idle(1500);
        UpdaterTest.settle(Updater.instance);
        return phone.get();
    }

    private void newVersion(MainActivity a) throws Exception {
        UpdaterTest.publish(github, 2, "2", UpdaterTest.app(UpdaterTest.APP, 2, UpdaterTest.OUR_KEY));
        app.getSharedPreferences("updates", Context.MODE_PRIVATE).edit().remove("checked").commit();
        Updater.instance.check(false);
        UpdaterTest.settle(Updater.instance);
        UiPreviewTest.idle(500);
    }

    private static View root(MainActivity a) {
        return a.getWindow().getDecorView();
    }

    private static View shows(MainActivity a, String text) {
        return UiPreviewTest.find(root(a), text);
    }
}
