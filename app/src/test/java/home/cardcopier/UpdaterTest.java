package home.cardcopier;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.app.Application;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.content.pm.Signature;
import android.content.pm.SigningInfo;
import android.os.Build;
import android.os.Looper;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowSigningInfo;
import org.robolectric.util.ReflectionHelpers;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * Updates from finding a new version to handing it to Android, against a stand-in for GitHub on this machine. What
 * Android says about an app file (its name, version and signing key) is simulated here: only a phone can check a real
 * signature.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class UpdaterTest {
    static final String APP = "home.cardcopier";
    static final Signature OUR_KEY = new Signature(new byte[]{1, 2, 3});
    static final Signature OTHER_KEY = new Signature(new byte[]{9, 9, 9});
    private static final int SDK = Build.VERSION.SDK_INT;

    /** Stands in for the app's screen. */
    static final class FakeScreen implements Updater.Screen {
        int changes;
        Intent question;

        @Override
        public void updatesChanged() {
            changes++;
        }

        @Override
        public void askAndroid(Intent q) {
            question = q;
        }
    }

    /** The release page: latest.json and one app file, behind the same two redirects GitHub uses. */
    static final class FakeGitHub {
        final List<String> requests = Collections.synchronizedList(new ArrayList<>());
        final List<String> agents = Collections.synchronizedList(new ArrayList<>());
        volatile String info;
        volatile byte[] file;
        private final ServerSocket door = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));

        FakeGitHub() throws IOException {
            Thread t = new Thread(() -> {
                while (!door.isClosed()) {
                    try (Socket s = door.accept()) {
                        s.setSoTimeout(5000);
                        serve(s);
                    } catch (IOException e) {
                        // stopped, or the other side hung up
                    }
                }
            });
            t.setDaemon(true);
            t.start();
        }

        void stop() {
            try {
                door.close();
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
        }

        String releases() {
            return "http://127.0.0.1:" + door.getLocalPort() + "/releases";
        }

        /** Publishes a version, listed correctly. */
        void publish(long code, String name, byte[] apk) throws Exception {
            file = apk;
            info = new JSONObject().put("app", APP).put("versionCode", code).put("versionName", name)
                    .put("size", apk.length).put("sha256", sha(apk))
                    .put("notes", new JSONArray(Arrays.asList("First thing", "Second thing"))).toString();
        }

        private void serve(Socket s) throws IOException {
            BufferedReader in = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.US_ASCII));
            String first = in.readLine();
            if (first == null) {
                return;
            }
            String path = first.split(" ")[1];
            requests.add(path);
            for (String line = in.readLine(); line != null && !line.isEmpty(); line = in.readLine()) {
                if (line.toLowerCase(Locale.ROOT).startsWith("user-agent: ")) {
                    agents.add(line.substring(12));
                }
            }
            String last = path.substring(path.lastIndexOf('/') + 1);
            byte[] body = !last.equals("latest.json") ? file
                    : info != null ? info.getBytes(StandardCharsets.UTF_8) : null;
            if (body == null) {
                send(s, "404 Not Found", "", new byte[0]);
            } else if (path.startsWith("/files/")) {
                send(s, "200 OK", "", body);
            } else {
                String to = path.contains("/latest/") ? "/releases/download/v0/" + last : "/files/" + last;
                send(s, "302 Found", "Location: " + to + "\r\n", new byte[0]);
            }
        }

        private static void send(Socket s, String status, String header, byte[] body) throws IOException {
            OutputStream out = s.getOutputStream();
            out.write(("HTTP/1.1 " + status + "\r\n" + header + "Content-Length: " + body.length
                    + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            out.write(body);
            out.flush();
        }

        long downloads() {
            return requests.stream().filter(r -> r.startsWith("/files/") && r.endsWith(".apk")).count();
        }
    }

    private Application app;
    private FakeGitHub github;
    private final FakeScreen screen = new FakeScreen();
    private Updater updater;

    @Before
    public void setUp() throws Exception {
        app = RuntimeEnvironment.getApplication();
        installed(1);
        shadowOf(app.getPackageManager()).setCanRequestPackageInstalls(true);
        // Android makes this the first time it's asked for, without a lock. Two threads asking at once each get their
        // own: the same thing on a phone, but here each has its own list of installs, and installs() needs the right one.
        app.getPackageManager().getPackageInstaller();
        github = new FakeGitHub();
        updater = start();
        updater.opened(screen);
    }

    @After
    public void tearDown() {
        github.stop();
        ReflectionHelpers.setStaticField(Build.VERSION.class, "SDK_INT", SDK);
    }

    // ================================================================== finding a new version

    @Test
    public void onlyEverLooksAtItsOwnReleases() {
        assertEquals("https://github.com/justindoone/card-copier/releases", Updater.RELEASES);
    }

    @Test
    public void aNewVersionIsDownloadedCheckedAndReady() throws Exception {
        publish(2, "1.10", app(APP, 2, OUR_KEY));
        updater.check(false);
        settle();
        assertEquals("1.10", updater.ready().versionName);
        assertEquals(Arrays.asList("First thing", "Second thing"), updater.ready().notes);
        assertEquals(Updater.Said.NOTHING, updater.said());
        assertEquals(1, github.downloads());
        assertEquals("CardCopier", github.agents.get(0)); // not the phone's model
        assertEquals("nothing goes in while the app is open", 0, installs());
        assertTrue(screen.changes > 0);
    }

    @Test
    public void aDownloadIsRememberedAndNotFetchedAgain() throws Exception {
        publish(2, "2", app(APP, 2, OUR_KEY));
        updater.check(false);
        settle();
        updater = start(); // the app was closed and opened again
        updater.opened(screen);
        assertEquals("2", updater.ready().versionName);
        updater.check(true);
        settle();
        assertEquals("2", updater.ready().versionName);
        assertEquals(1, github.downloads());
    }

    @Test
    public void theNewestVersionSaysSo() throws Exception {
        github.publish(1, "1.0", new byte[]{1});
        updater.check(true);
        settle();
        assertNull(updater.ready());
        assertEquals(Updater.Said.UP_TO_DATE, updater.said());
        assertEquals("what's new in the installed version", 2, updater.notes().size());
        assertEquals(0, github.downloads());
    }

    @Test
    public void looksAtMostOnceAnHourByItself() throws Exception {
        github.publish(1, "1.0", new byte[]{1});
        updater.check(false);
        settle();
        int asked = github.requests.size();
        updater.check(false);
        settle();
        assertEquals(asked, github.requests.size());
        updater.check(true); // the button always looks
        settle();
        assertTrue(github.requests.size() > asked);
    }

    @Test
    public void aVersionTakenDownFromGitHubIsNotInstalled() throws Exception {
        publish(2, "2", app(APP, 2, OUR_KEY));
        updater.check(false);
        settle();
        assertNotNull(updater.ready());
        github.publish(1, "1.0", new byte[]{1}); // the bad release was deleted, so this is the latest again
        updater.check(true);
        settle();
        assertNull(updater.ready());
        updater.closed(false);
        settle();
        assertEquals(0, installs());
    }

    // ================================================================== without a connection

    @Test
    public void noConnectionIsSilentUnlessSomeoneAsked() {
        github.stop();
        updater.check(false);
        settle();
        assertEquals(Updater.Said.NOTHING, updater.said());
        assertEquals(Updater.Doing.NOTHING, updater.doing());
        updater.check(true);
        settle();
        assertEquals(Updater.Said.NO_CONNECTION, updater.said());
        assertTrue("cards work the same", updater.cardStarts());
        updater.cardDone();
    }

    @Test
    public void aReadyVersionStaysReadyWithoutAConnection() throws Exception {
        publish(2, "2", app(APP, 2, OUR_KEY));
        updater.check(false);
        settle();
        github.stop();
        updater.check(true);
        settle();
        assertEquals("2", updater.ready().versionName);
    }

    // ================================================================== downloads that must not be installed

    @Test
    public void anotherKeyIsRefusedAndDeleted() throws Exception {
        publish(2, "2", app(APP, 2, OTHER_KEY));
        updater.check(false);
        settle();
        refused(Release.Refusal.WRONG_KEY);
        updater.check(true); // asking looks again
        settle();
        refused(Release.Refusal.WRONG_KEY);
        assertEquals(2, github.downloads());
        updater = start(); // but the same file isn't downloaded over and over
        updater.opened(screen);
        app.getSharedPreferences("updates", 0).edit().remove("checked").commit();
        updater.check(false);
        settle();
        refused(Release.Refusal.WRONG_KEY);
        assertEquals(2, github.downloads());
    }

    @Test
    public void ourKeyPlusAnotherIsRefused() throws Exception {
        publish(2, "2", app(APP, 2, OUR_KEY, OTHER_KEY));
        updater.check(false);
        settle();
        refused(Release.Refusal.WRONG_KEY);
    }

    @Test
    public void aFileAndroidCantReadAsASignedAppIsRefused() throws Exception {
        publish(2, "2", null); // not an app, or changed after it was signed
        updater.check(false);
        settle();
        refused(Release.Refusal.UNREADABLE);
    }

    @Test
    public void anotherAppIsRefused() throws Exception {
        publish(2, "2", app("home.elsewhere", 2, OUR_KEY));
        updater.check(false);
        settle();
        refused(Release.Refusal.OTHER_APP);
    }

    @Test
    public void anOldVersionLabelledAsNewIsRefused() throws Exception {
        publish(5, "5", app(APP, 1, OUR_KEY));
        updater.check(false);
        settle();
        refused(Release.Refusal.WRONG_VERSION);
    }

    @Test
    public void aDamagedDownloadIsThrownAway() throws Exception {
        byte[] whole = publish(2, "2", app(APP, 2, OUR_KEY));
        byte[] damaged = whole.clone();
        damaged[10] ^= 1;
        github.file = damaged;
        updater.check(true);
        settle();
        assertNull(updater.ready());
        assertEquals(Updater.Said.UNCLEAR, updater.said());
        github.file = Arrays.copyOf(whole, whole.length + 1); // longer than it should be
        updater.check(true);
        settle();
        assertNull(updater.ready());
        assertEquals(Updater.Said.UNCLEAR, updater.said());
        github.file = whole; // the next try is fine
        updater.check(true);
        settle();
        assertNotNull(updater.ready());
    }

    @Test
    public void strangeInformationIsIgnored() throws Exception {
        String good = "{'app':'home.cardcopier','versionCode':2,'versionName':'2','size':5,'sha256':'"
                + sha(new byte[0]) + "'}";
        assertEquals("2", Release.parse(good.replace('\'', '"')).versionName);
        StringBuilder deep = new StringBuilder();
        for (int i = 0; i < 30_000; i++) {
            deep.append('[');
        }
        for (String bad : new String[]{"", "<html>", "{}", good.replace("home.cardcopier", "home.elsewhere"),
                good.replace("'versionName':'2'", "'versionName':'../../2'"),
                good.replace("'versionName':'2'", "'versionName':'2/x'"),
                good.replace("'versionCode':2", "'versionCode':-2"), good.replace("'size':5", "'size':0"),
                good.replace("'size':5", "'size':99999999999"), good.replace("'sha256':'", "'sha256':'zz"),
                deep.toString()}) {
            github.info = bad.replace('\'', '"');
            updater.check(true);
            settle();
            assertNull(updater.ready());
            assertEquals(bad.length() > 200 ? "deep" : bad, Updater.Said.UNCLEAR, updater.said());
        }
    }

    // ================================================================== when it goes in

    @Test
    public void goesInOnceTheAppIsLeft() throws Exception {
        ready();
        assertTrue(updater.installsItself());
        updater.closed(true); // only gone to the NFC settings
        settle();
        assertEquals(0, installs());
        updater.opened(screen);
        updater.closed(false);
        waitForInstall();
        assertEquals(Updater.Doing.INSTALLING, updater.doing());
    }

    @Test
    public void goesInWhenTheDownloadFinishesAfterTheAppWasLeft() throws Exception {
        publish(2, "2", app(APP, 2, OUR_KEY));
        updater.check(false);
        updater.closed(false);
        waitForInstall();
    }

    @Test
    public void neverGoesInByItselfWithoutPermission() throws Exception {
        shadowOf(app.getPackageManager()).setCanRequestPackageInstalls(false);
        ready();
        assertFalse(updater.installsItself());
        updater.closed(false);
        settle();
        assertEquals(0, installs());
        assertNotNull("still there for Update now", updater.ready());
    }

    @Test
    public void waitsForUpdateNowBeforeAndroid12() throws Exception {
        ReflectionHelpers.setStaticField(Build.VERSION.class, "SDK_INT", 30);
        ready();
        assertFalse(updater.installsItself());
        updater.closed(false);
        settle();
        assertEquals(0, installs());
        updater.opened(screen);
        updater.installNow();
        waitForInstall();
    }

    @Test
    public void aCardInUseGoesFirst() throws Exception {
        ready();
        assertTrue(updater.cardStarts());
        updater.closed(false);
        settle();
        idle(3000);
        assertEquals("not while a card is being used", 0, installs());
        assertEquals(Updater.Doing.NOTHING, updater.doing());
        updater.cardDone();
        idle(500);
        assertEquals(Updater.Doing.INSTALLING, updater.doing());
        assertFalse("taps are turned away once it has started", updater.cardStarts());
        waitForInstall();
    }

    @Test
    public void whenAndroidWantsToAskWhileNobodyLooksItWaitsForUpdateNow() throws Exception {
        ready();
        updater.closed(false);
        waitForInstall();
        answer(PackageInstaller.STATUS_PENDING_USER_ACTION, new Intent("question"));
        assertEquals(Updater.Doing.NOTHING, updater.doing());
        assertNull(screen.question);
        assertTrue("cards can be used again", updater.cardStarts());
        updater.cardDone();

        updater.opened(screen);
        assertFalse(updater.installsItself());
        updater.closed(false);
        settle();
        assertEquals("doesn't keep trying by itself", 1, installs());

        updater.opened(screen);
        updater.installNow();
        waitForInstall(2);
        answer(PackageInstaller.STATUS_PENDING_USER_ACTION, new Intent("question"));
        assertEquals("question", screen.question.getAction());
    }

    @Test
    public void sayingNoToAndroidLeavesItReady() throws Exception {
        ready();
        updater.installNow();
        waitForInstall();
        answer(PackageInstaller.STATUS_PENDING_USER_ACTION, new Intent("question"));
        answer(PackageInstaller.STATUS_FAILURE_ABORTED, null);
        assertEquals(Updater.Doing.NOTHING, updater.doing());
        assertEquals(Updater.Said.NOTHING, updater.said());
        assertNotNull(updater.ready());
    }

    @Test
    public void aFailedInstallSaysWhy() throws Exception {
        ready();
        updater.installNow();
        waitForInstall();
        answer(PackageInstaller.STATUS_FAILURE_STORAGE, null);
        assertEquals(Updater.Said.NOT_INSTALLED, updater.said());
        assertTrue(updater.problem().contains("space"));
        assertTrue(updater.cardStarts());
        updater.cardDone();
    }

    // ================================================================== when the phone itself blocks it

    @Test
    public void aBlockedDeveloperIsToldApartFromSomeoneSayingNo() throws Exception {
        ready();
        updater.installNow();
        waitForInstall();
        // Android 16 QPR2: its own message first, and the reason once that has been closed.
        answer(PackageInstaller.STATUS_PENDING_USER_ACTION, new Intent("message"));
        assertNull(updater.blocked());
        answer(blocked(lastSession(), 2));
        assertEquals(Updater.Block.DEVELOPER, updater.blocked());
        assertEquals(Updater.Doing.NOTHING, updater.doing());
        assertEquals(Updater.Said.NOTHING, updater.said());
        assertTrue("cards can be used again", updater.cardStarts());
        updater.cardDone();
        assertTrue(updater.takeBlocked());
        assertFalse("only once", updater.takeBlocked());

        // The setting takes a day, so it's still known after the app was closed.
        updater = start();
        updater.opened(screen);
        assertEquals(Updater.Block.DEVELOPER, updater.blocked());
        assertFalse(updater.takeBlocked());
        assertFalse(updater.installsItself());
        updater.closed(false);
        settle();
        assertEquals("doesn't keep trying by itself", 1, installs());
        updater.opened(screen);
        updater.installNow();
        waitForInstall(2);
    }

    @Test
    public void onOlderPhonesTheAppChecksNoIsRecognised() throws Exception {
        ready();
        updater.installNow();
        waitForInstall();
        answer(PackageInstaller.STATUS_PENDING_USER_ACTION, new Intent("question"));
        answer(refusedByCheck(lastSession(), "FAILURE: Install not allowed"));
        assertEquals(Updater.Block.APP_CHECK, updater.blocked());
        assertTrue(updater.takeBlocked());
    }

    @Test
    public void aBlockWhileAwayIsRememberedWithoutPoppingUp() throws Exception {
        ready();
        updater.closed(false);
        waitForInstall();
        answer(refusedByCheck(lastSession(), "FAILURE"));
        updater.opened(screen);
        assertEquals(Updater.Block.APP_CHECK, updater.blocked());
        assertFalse(updater.takeBlocked());
        assertFalse(updater.installsItself());
    }

    @Test
    public void aBlockThatComesAfterTheAppWasClosedIsRemembered() throws Exception {
        ready();
        updater.closed(false);
        waitForInstall();
        updater = start(); // Android closed the app while it waited, and starts it again to answer
        answer(refusedByCheck(lastSession(), "FAILURE"));
        assertEquals(Updater.Block.APP_CHECK, updater.blocked());
        assertFalse(updater.installsItself());
    }

    @Test
    public void whatToDoWaitsUntilTheAppIsInFront() throws Exception {
        ready();
        updater.installNow();
        waitForInstall();
        updater.closed(true); // Android's message covers the app
        answer(blocked(lastSession(), 2));
        assertFalse(updater.takeBlocked());
        updater.opened(screen);
        assertTrue(updater.takeBlocked());
    }

    @Test
    public void aCheckThatCouldntFinishIsNotABlock() throws Exception {
        ready();
        updater.installNow();
        waitForInstall();
        answer(blocked(lastSession(), 2));
        assertNotNull(updater.blocked());
        updater.installNow();
        waitForInstall(2);
        answer(blocked(lastSession(), 1));
        assertNull("it's something else now", updater.blocked());
        assertEquals(Updater.Said.NOT_INSTALLED, updater.said());
        assertTrue(updater.problem(), updater.problem().contains("internet"));
        updater.installNow();
        waitForInstall(3);
        answer(blocked(lastSession(), 0));
        assertNull(updater.blocked());
        assertTrue(updater.problem(), updater.problem().contains("later"));
        updater.installNow();
        waitForInstall(4);
        answer(refusedByCheck(lastSession(), "TIMEOUT"));
        assertNull(updater.blocked());
        assertTrue(updater.problem(), updater.problem().contains("later"));
    }

    @Test
    public void aNewerVersionGetsItsOwnTry() throws Exception {
        ready();
        updater.installNow();
        waitForInstall();
        answer(blocked(lastSession(), 2));
        publish(3, "3", app(APP, 3, OUR_KEY));
        updater.check(true);
        settle();
        assertEquals("3", updater.ready().versionName);
        assertNull(updater.blocked());
        assertTrue(updater.installsItself());
    }

    // ================================================================== answers that don't come, or come late

    @Test
    public void anAnswerAboutAnEarlierTryIsIgnored() throws Exception {
        ready();
        updater.installNow();
        waitForInstall();
        updater.answer(new Intent().putExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE_ABORTED)
                .putExtra("session", lastSession() + 1000));
        assertEquals("the real one is still going", Updater.Doing.INSTALLING, updater.doing());
        assertFalse(updater.cardStarts());
    }

    @Test
    public void tapsAreNeverTurnedAwayForGood() throws Exception {
        ready();
        updater.installNow();
        waitForInstall();
        assertFalse(updater.cardStarts());
        idle(100_000); // Android never answers
        assertEquals(Updater.Said.NOT_INSTALLED, updater.said());
        assertTrue(updater.cardStarts());
        updater.cardDone();
    }

    @Test
    public void aDownloadThatWentMissingIsFetchedAgain() throws Exception {
        ready();
        for (File f : new File(app.getCacheDir(), "update").listFiles()) {
            assertTrue(f.delete()); // Android cleared the app's cache
        }
        updater.installNow();
        settle();
        assertEquals(0, installs());
        assertEquals("fetched again", 2, github.downloads());
        assertNotNull(updater.ready());
    }

    @Test
    public void afterAnUpdateItSaysSoOnceAndTidiesUp() throws Exception {
        assertFalse(updater.takeNews());
        ready();
        installed(2);
        updater = start(); // the new version's first start
        assertNull(updater.ready());
        assertEquals(0, new File(app.getCacheDir(), "update").listFiles().length);
        updater = start(); // Android's answer had started it; this is the person opening it
        assertTrue(updater.takeNews());
        assertFalse(updater.takeNews());
    }

    // ================================================================== Android's one-time OK

    @Test
    public void asksForPermissionOnceByItself() {
        assertFalse("already allowed", updater.shouldIntroduce());
        shadowOf(app.getPackageManager()).setCanRequestPackageInstalls(false);
        assertTrue(updater.shouldIntroduce());
        updater.introduced();
        assertFalse(updater.shouldIntroduce());
        assertFalse(start().shouldIntroduce());
    }

    @Test
    public void allowingUpdatesCarriesOnWithTheInstall() throws Exception {
        shadowOf(app.getPackageManager()).setCanRequestPackageInstalls(false);
        ready();
        updater.goingToAllow(true);
        updater.closed(true);
        shadowOf(app.getPackageManager()).setCanRequestPackageInstalls(true);
        updater = start(); // Android 11 restarts the app when it's allowed
        updater.opened(screen);
        assertTrue(updater.backFromAllowing());
        waitForInstall();
        assertFalse("only once", updater.backFromAllowing());
    }

    @Test
    public void comingBackWithoutAllowingChangesNothing() throws Exception {
        shadowOf(app.getPackageManager()).setCanRequestPackageInstalls(false);
        ready();
        updater.goingToAllow(true);
        assertFalse(updater.backFromAllowing());
        settle();
        assertEquals(0, installs());
    }

    // ================================================================== helpers

    private Updater start() {
        return new Updater(app, github.releases());
    }

    /** Which version of Card Copier the phone has. */
    static void installed(long code) {
        Application app = RuntimeEnvironment.getApplication();
        PackageInfo me = shadowOf(app.getPackageManager()).getInternalMutablePackageInfo(app.getPackageName());
        me.setLongVersionCode(code);
        me.signingInfo = signedBy(OUR_KEY);
    }

    private static SigningInfo signedBy(Signature... keys) {
        SigningInfo s = Shadow.newInstanceOf(SigningInfo.class);
        ((ShadowSigningInfo) Shadow.extract(s)).setSignatures(keys);
        return s;
    }

    /** What Android would say about an app file. */
    static PackageInfo app(String name, long code, Signature... keys) {
        PackageInfo p = new PackageInfo();
        p.packageName = name;
        p.setLongVersionCode(code);
        p.signingInfo = signedBy(keys);
        return p;
    }

    /** Publishes a version whose file Android will describe as {@code says} (null: not a properly signed app). */
    private byte[] publish(long code, String name, PackageInfo says) throws Exception {
        return publish(github, code, name, says);
    }

    static byte[] publish(FakeGitHub github, long code, String name, PackageInfo says) throws Exception {
        byte[] file = ("the app file of version " + name).getBytes(StandardCharsets.UTF_8);
        github.publish(code, name, file);
        Application app = RuntimeEnvironment.getApplication();
        if (says != null) {
            shadowOf(app.getPackageManager()).setPackageArchiveInfo(
                    new File(app.getCacheDir(), "update/CardCopier-" + name + ".apk").getPath(), says);
        }
        return file;
    }

    private void ready() throws Exception {
        publish(2, "2", app(APP, 2, OUR_KEY));
        updater.check(false);
        settle();
        assertNotNull(updater.ready());
    }

    private void refused(Release.Refusal why) {
        assertEquals(Updater.Said.REFUSED, updater.said());
        assertEquals(why, updater.refusal());
        assertNull(updater.ready());
        settle();
        assertEquals("deleted", 0, new File(app.getCacheDir(), "update").listFiles().length);
        assertEquals(0, installs());
    }

    private void answer(int status, Intent question) {
        updater.answer(new Intent().putExtra(PackageInstaller.EXTRA_STATUS, status).putExtra("session", lastSession())
                .putExtra(Intent.EXTRA_INTENT, question));
        settle();
    }

    private void answer(Intent i) {
        updater.answer(i);
        settle();
    }

    /** The answer when Android's own check of the developer didn't work out (Android 16 QPR2 and newer). */
    static Intent blocked(int session, int why) {
        return refusedByCheck(session, "FAILURE: User denied proceeding with the pending verification.")
                .putExtra("android.content.pm.extra.DEVELOPER_VERIFICATION_FAILURE_REASON", why);
    }

    /** The answer when the phone's app check said no. */
    static Intent refusedByCheck(int session, String how) {
        return new Intent().putExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE_ABORTED)
                .putExtra(PackageInstaller.EXTRA_STATUS_MESSAGE, "INSTALL_FAILED_VERIFICATION_" + how)
                .putExtra("session", session);
    }

    private int seen;
    private int lastId = -1;

    /** How many times something was handed to Android to install. */
    private int installs() {
        for (PackageInstaller.SessionInfo s : app.getPackageManager().getPackageInstaller().getMySessions()) {
            if (s.getSessionId() > lastId) {
                lastId = s.getSessionId();
                seen++;
            }
        }
        return seen;
    }

    private int lastSession() {
        installs();
        return lastId;
    }

    private void waitForInstall() {
        waitForInstall(1);
    }

    private void waitForInstall(int count) {
        long end = System.nanoTime() + 10_000_000_000L;
        while (installs() < count && System.nanoTime() < end) {
            idle(20);
            sleep();
        }
        settle();
        assertEquals(count, installs());
    }

    /** Lets the downloading thread and the main thread finish what they're doing. */
    private void settle() {
        settle(updater);
    }

    static void settle(Updater u) {
        long end = System.nanoTime() + 10_000_000_000L;
        do {
            sleep();
            shadowOf(Looper.getMainLooper()).idle(); // may well start the next step
        } while (busy(u) && System.nanoTime() < end);
    }

    private static boolean busy(Updater u) {
        return u.doing() == Updater.Doing.CHECKING || u.doing() == Updater.Doing.DOWNLOADING || !u.workerIdle()
                || !shadowOf(Looper.getMainLooper()).isIdle();
    }

    static void idle(long ms) {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms));
    }

    private static void sleep() {
        try {
            Thread.sleep(5);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    static String sha(byte[] b) throws Exception {
        StringBuilder s = new StringBuilder();
        for (byte x : MessageDigest.getInstance("SHA-256").digest(b)) {
            s.append(String.format("%02x", x));
        }
        return s.toString();
    }
}
