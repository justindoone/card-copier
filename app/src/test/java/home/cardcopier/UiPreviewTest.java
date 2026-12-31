package home.cardcopier;

import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.app.Application;
import android.app.Dialog;
import android.content.Intent;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.nfc.NfcAdapter;
import android.os.Looper;
import android.provider.Settings;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ScrollView;
import android.widget.TextView;

import org.junit.After;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.annotation.LooperMode;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowChoreographer;
import org.robolectric.shadows.ShadowDialog;
import org.robolectric.shadows.ShadowNfcAdapter;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.time.Duration;

/**
 * Renders the screen in its main states to PNG files, to check the design by eye. Taps go to simulated cards
 * (FakeTag) through the same code a real tap uses. Runs only when CC_PREVIEW_DIR names a folder for the pictures.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35, qualifiers = "w411dp-h891dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
public class UiPreviewTest {
    private static final String DIR = System.getenv("CC_PREVIEW_DIR");

    @Before
    public void onlyWhenAsked() {
        Assume.assumeTrue("set CC_PREVIEW_DIR to render the previews", DIR != null);
        // The screen animates all the time (the card floats, rings pulse), so frames must only come when the test
        // moves the clock on; otherwise Robolectric's idle() never finishes.
        ShadowChoreographer.setPaused(true);
        ShadowChoreographer.setFrameDelay(Duration.ofMillis(16));
        ShadowNfcAdapter.setNfcHardwareExists(true);
        shadowOf(RuntimeEnvironment.getApplication().getPackageManager())
                .setSystemFeature(PackageManager.FEATURE_NFC, true);
        // The test playlists, named as someone would name them in the app.
        RuntimeEnvironment.getApplication().getSharedPreferences("cardcopier", android.content.Context.MODE_PRIVATE)
                .edit().putString("name.Fl8te", "Flute").putString("name.Kz0oo", "Kazoo").commit();
        // Updates are allowed, and there's no connection, unless a test says otherwise.
        shadowOf(RuntimeEnvironment.getApplication().getPackageManager()).setCanRequestPackageInstalls(true);
        Updater.instance = new Updater(RuntimeEnvironment.getApplication(), "http://127.0.0.1:1/releases");
    }

    @After
    public void tearDown() {
        Updater.instance = null;
    }

    @Test
    public void copyFlow() throws IOException {
        nfc(true);
        ActivityController<MainActivity> c = Robolectric.buildActivity(MainActivity.class).setup();
        MainActivity a = c.get();
        idle(1500);
        shot(a, "01-tap-source");

        FakeTag fluteMaster = CopierTest.yotoCard(CopierTest.FLUTE, 1);
        a.tap(fluteMaster);
        idle(430);
        shot(a, "02-source-read");
        idle(1500);
        shot(a, "03-tap-destination");

        FakeTag blank = FakeTag.ev1Small(2);
        a.tap(blank);
        idle(640);
        shot(a, "04-copied");
        idle(1600);

        FakeTag kazooMaster = CopierTest.yotoCard(CopierTest.KAZOO, 3);
        a.tap(kazooMaster);
        idle(900);
        shot(a, "05-refused-yoto-card");
        whole(a, "05b-refused-whole-page");

        click(a.getWindow().getDecorView(), "Check a card");
        idle(800);
        shot(a, "06-check-mode");
        a.tap(kazooMaster);
        idle(1000);
        shot(a, "07-checked-yoto-card");
        whole(a, "07b-checked-whole-page");

        click(a.getWindow().getDecorView(), "It's a plain card, not a Yoto card…");
        idle(700);
        shot(a, "08-sheet-is-it-a-yoto-card");
        click(sheet().getWindow().getDecorView(), "It's a Yoto card: protect it");
        idle(900);
        shot(a, "09-protected");

        click(a.getWindow().getDecorView(), "Done checking");
        idle(500);
        click(a.getWindow().getDecorView(), "Start over");
        idle(500);
        a.tap(kazooMaster); // now the source
        idle(1800);
        a.tap(blank); // has Flute on it, made by Card Copier: asks first
        idle(800);
        shot(a, "10-ask-replace");
        c.pause().stop().destroy();
    }

    @Test
    public void rewriteAndCompare() throws IOException {
        nfc(true);
        ActivityController<MainActivity> c = Robolectric.buildActivity(MainActivity.class).setup();
        MainActivity a = c.get();
        idle(1200);
        FakeTag master = CopierTest.yotoCard(CopierTest.FLUTE, 1);
        FakeTag copy = FakeTag.ev1Small(2);
        FakeTag oldCopy = CopierTest.yotoCard(CopierTest.FLUTE_OLD, 3); // made with NFC Tools before a relink

        a.tap(master);
        idle(1800);
        a.tap(copy);
        idle(1600);
        a.tap(copy); // again: it already matches
        idle(900);
        shot(a, "12-already-exact-copy");
        click(a.getWindow().getDecorView(), "Rewrite it anyway…");
        idle(700);
        shot(a, "13-sheet-rewrite");
        click(sheet().getWindow().getDecorView(), "Rewrite it");
        idle(600);
        a.tap(copy);
        idle(900);
        shot(a, "14-rewrote");
        idle(1200);

        a.tap(oldCopy);
        idle(900);
        shot(a, "15-sheet-is-this-your-copy");
        click(sheet().getWindow().getDecorView(), "Cancel");
        idle(600);

        click(a.getWindow().getDecorView(), "Check a card");
        idle(600);
        a.tap(master);
        idle(1000);
        a.tap(copy);
        idle(1000);
        shot(a, "16-compare-identical");
        whole(a, "16b-compare-identical-whole");
        a.tap(oldCopy);
        idle(1000);
        shot(a, "17-compare-new-code");
        whole(a, "17b-compare-new-code-whole");
        c.pause().stop().destroy();
    }

    @Test
    public void namingAPlaylist() throws IOException {
        nfc(true);
        RuntimeEnvironment.getApplication().getSharedPreferences("cardcopier", android.content.Context.MODE_PRIVATE)
                .edit().clear().commit();
        ActivityController<MainActivity> c = Robolectric.buildActivity(MainActivity.class).setup();
        MainActivity a = c.get();
        idle(1200);
        a.tap(CopierTest.yotoCard(CopierTest.FLUTE, 1));
        idle(1900);
        click(a.getWindow().getDecorView(), "Name this playlist");
        idle(700);
        shot(a, "18-sheet-name-the-playlist");
        c.pause().stop().destroy();
    }

    @Test
    public void nfcOff() throws IOException {
        nfc(false);
        ActivityController<MainActivity> c = Robolectric.buildActivity(MainActivity.class).setup();
        idle(1200);
        shot(c.get(), "11-nfc-off");
        c.pause().stop().destroy();
    }

    @Test
    public void updates() throws Exception {
        nfc(true);
        Application app = RuntimeEnvironment.getApplication();
        UpdaterTest.installed(4);
        shadowOf(app.getPackageManager()).setCanRequestPackageInstalls(false);
        app.getPackageManager().getPackageInstaller(); // see UpdaterTest.setUp
        UpdaterTest.FakeGitHub github = new UpdaterTest.FakeGitHub();
        Updater.instance = new Updater(app, github.releases());
        github.publish(4, "1.3", new byte[]{1});
        ActivityController<MainActivity> c = Robolectric.buildActivity(MainActivity.class).setup();
        MainActivity a = c.get();
        idle(1800);
        shot(a, "20-updates-first-open");
        click(sheet().getWindow().getDecorView(), "Not now");
        idle(600);
        whole(a, "21-updates-panel-not-allowed");

        shadowOf(app.getPackageManager()).setCanRequestPackageInstalls(true);
        UpdaterTest.publish(github, 5, "1.4", UpdaterTest.app(UpdaterTest.APP, 5, UpdaterTest.OUR_KEY));
        Updater.instance.check(true);
        UpdaterTest.settle(Updater.instance);
        idle(900);
        shot(a, "22-new-version-ready");
        whole(a, "22b-new-version-whole-page");
        a.findViewById(R.id.update_bar).performClick();
        idle(700);
        shot(a, "23-sheet-whats-new");
        click(sheet().getWindow().getDecorView(), "Update now");
        idle(700);
        shot(a, "24-installing");
        FakeTag blank = FakeTag.ev1Small(2);
        a.tap(blank);
        idle(700);
        shot(a, "25-card-tapped-while-updating");

        // The phone blocks it.
        blocked(UpdaterTest.blocked(session(app), 2));
        shot(a, "26-sheet-android-blocked-it");
        click(sheet().getWindow().getDecorView(), "Not now");
        idle(900);
        shot(a, "27-blocked");
        whole(a, "27b-blocked-whole-page");
        Settings.Global.putInt(app.getContentResolver(), Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 1);
        click(a.getWindow().getDecorView(), "How to allow it…");
        idle(700);
        shot(a, "28-sheet-blocked-developer-options-on");
        click(sheet().getWindow().getDecorView(), "Not now");
        idle(300);
        Settings.Global.putInt(app.getContentResolver(), Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 0);
        click(a.getWindow().getDecorView(), "Update now");
        UpdaterTest.settle(Updater.instance);
        blocked(UpdaterTest.refusedByCheck(session(app), "FAILURE"));
        shot(a, "29-sheet-blocked-older-phone");
        c.pause().stop().destroy();
        github.stop();
    }

    /** On a small phone with the largest text: the longest sheet has to scroll, with its buttons still in reach. */
    @Test
    @Config(qualifiers = "w320dp-h568dp-xhdpi", fontScale = 1.5f)
    public void blockedOnASmallPhoneWithLargeText() throws Exception {
        nfc(true);
        Application app = RuntimeEnvironment.getApplication();
        UpdaterTest.installed(4);
        shadowOf(app.getPackageManager()).setCanRequestPackageInstalls(true);
        app.getPackageManager().getPackageInstaller(); // see UpdaterTest.setUp
        UpdaterTest.FakeGitHub github = new UpdaterTest.FakeGitHub();
        Updater.instance = new Updater(app, github.releases());
        UpdaterTest.publish(github, 5, "1.4", UpdaterTest.app(UpdaterTest.APP, 5, UpdaterTest.OUR_KEY));
        ActivityController<MainActivity> c = Robolectric.buildActivity(MainActivity.class).setup();
        MainActivity a = c.get();
        UpdaterTest.settle(Updater.instance);
        idle(900);
        click(a.getWindow().getDecorView(), "Update now");
        UpdaterTest.settle(Updater.instance);
        blocked(UpdaterTest.refusedByCheck(session(app), "FAILURE"));
        shot(a, "30-sheet-blocked-small-phone-large-text");
        View root = sheet().getWindow().getDecorView();
        View last = find(root, "Not now");
        int[] at = new int[2];
        last.getLocationInWindow(at);
        assertTrue("the last button is on the screen", at[1] + last.getHeight() <= root.getHeight());
        assertTrue("and not squeezed", last.getHeight() >= Ui.dpi(a, 48));
        ScrollView words = findScroll(root);
        assertTrue("the words scroll", words.canScrollVertically(1));
        c.pause().stop().destroy();
        github.stop();
    }

    private static void blocked(Intent answer) {
        Updater.instance.answer(answer);
        idle(900);
    }

    private static int session(Application app) {
        return app.getPackageManager().getPackageInstaller().getMySessions().stream()
                .mapToInt(PackageInstaller.SessionInfo::getSessionId).max().orElse(-1);
    }

    // ------------------------------------------------------------------ helpers

    static void nfc(boolean on) {
        NfcAdapter adapter = NfcAdapter.getDefaultAdapter(RuntimeEnvironment.getApplication());
        assertNotNull(adapter);
        ShadowNfcAdapter s = Shadow.extract(adapter);
        s.setEnabled(on);
    }

    static void idle(long ms) {
        // small steps, so animation frames are drawn as time passes
        for (long t = 0; t < ms; t += 16) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16));
        }
    }

    static Dialog sheet() {
        Dialog d = ShadowDialog.getLatestDialog();
        assertNotNull("no sheet open", d);
        return d;
    }

    static void click(View root, String label) {
        View v = find(root, label);
        assertNotNull("no button \"" + label + "\"", v);
        v.performClick();
    }

    static View find(View v, String label) {
        if (v instanceof TextView && label.contentEquals(((TextView) v).getText()) && v.isShown()) {
            return v;
        }
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                View f = find(g.getChildAt(i), label);
                if (f != null) {
                    return f;
                }
            }
        }
        return null;
    }

    /** The phone screen as it would look, with an open sheet on top. */
    static void shot(MainActivity a, String name) throws IOException {
        View root = a.getWindow().getDecorView();
        Bitmap b = Bitmap.createBitmap(root.getWidth(), root.getHeight(), Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(b);
        root.draw(c);
        Dialog d = ShadowDialog.getLatestDialog();
        if (d != null && d.isShowing()) {
            c.drawColor(Color.argb(153, 0, 0, 0)); // the dim behind a sheet
            View dv = d.getWindow().getDecorView();
            if (dv.getWidth() == 0) {
                dv.measure(View.MeasureSpec.makeMeasureSpec(root.getWidth(), View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(root.getHeight(), View.MeasureSpec.AT_MOST));
                dv.layout(0, 0, dv.getMeasuredWidth(), dv.getMeasuredHeight());
            }
            c.save();
            c.translate(0, root.getHeight() - dv.getHeight());
            dv.draw(c);
            c.restore();
        }
        save(b, name);
    }

    /** Everything in the scrolling column, top to bottom (more than fits on the screen). */
    static void whole(MainActivity a, String name) throws IOException {
        ScrollView s = findScroll(a.getWindow().getDecorView());
        assertNotNull(s);
        View col = s.getChildAt(0);
        Bitmap b = Bitmap.createBitmap(col.getWidth(), col.getHeight(), Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(b);
        c.drawColor(Ui.BG);
        col.draw(c);
        save(b, name);
    }

    private static ScrollView findScroll(View v) {
        if (v instanceof ScrollView) {
            return (ScrollView) v;
        }
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                ScrollView s = findScroll(g.getChildAt(i));
                if (s != null) {
                    return s;
                }
            }
        }
        return null;
    }

    private static void save(Bitmap b, String name) throws IOException {
        File dir = new File(DIR);
        dir.mkdirs();
        try (FileOutputStream out = new FileOutputStream(new File(dir, name + ".png"))) {
            b.compress(Bitmap.CompressFormat.PNG, 100, out);
        }
    }
}
