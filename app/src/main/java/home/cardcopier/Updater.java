package home.cardcopier;

import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Keeps Card Copier itself up to date from its releases on GitHub. This is the only code in the app that uses the
 * internet. It works on its own thread and nothing waits for it, so copying and checking cards are the same without a
 * connection: a check just ends, and the next one happens when the app is next opened. It sends nothing about the
 * phone or the cards.
 *
 * <p>A new version goes in once the app has been left (Android 12 and newer), or when someone presses Update now.
 * Installing closes the app, so it never starts while a card is being used, and once it has started, new taps are
 * turned away (see {@link #cardStarts}). No card can be cut off part way by an update.
 *
 * <p>Everything here runs on the main thread, except the methods marked otherwise.
 */
final class Updater {
    /** The only address the app ever contacts. GitHub passes each download on to its own file servers. */
    static final String RELEASES = "https://github.com/justindoone/card-copier/releases";

    private static final long CHECK_EVERY_MS = 60 * 60 * 1000L;
    private static final String TAG = "CardCopier";
    private static final int MAX_INFO = 64 * 1024;
    /**
     * How Android's check of an app's developer went, in its answer about an install since Android 16 QPR2: 0 when it
     * couldn't finish, 1 when it needed the internet, 2 when it blocked the developer.
     */
    private static final String DEVELOPER_CHECK = "android.content.pm.extra.DEVELOPER_VERIFICATION_FAILURE_REASON";
    /** Getting the signing certificate needs both flags on Android 9, which ignores the newer one for a file. */
    @SuppressWarnings("deprecation")
    private static final int SIGNERS = Build.VERSION.SDK_INT >= 28
            ? PackageManager.GET_SIGNING_CERTIFICATES | PackageManager.GET_SIGNATURES : PackageManager.GET_SIGNATURES;

    enum Doing { NOTHING, CHECKING, DOWNLOADING, INSTALLING }

    /** How the last thing went, when it's worth telling. */
    enum Said { NOTHING, UP_TO_DATE, NO_CONNECTION, UNCLEAR, REFUSED, NOT_INSTALLED }

    /** What kept a new version out when the phone itself turned it down. */
    enum Block {
        /** Android said why: the app's developer isn't registered with Google. */
        DEVELOPER,
        /** The phone's app check said no. That can be the same thing: older versions of Android don't pass on why. */
        APP_CHECK
    }

    /** The part of the screen that shows updates. */
    interface Screen {
        void updatesChanged();

        /** Android wants to ask before it installs: open its question. */
        void askAndroid(Intent question);
    }

    static Updater instance;

    private final Context app;
    private final String releases;
    private final SharedPreferences prefs;
    private final Release.Apk installed;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "updates");
        t.setDaemon(true);
        return t;
    });

    private final AtomicInteger working = new AtomicInteger();

    private Screen screen;
    /** The app is open, or it opened another screen that comes straight back to it. */
    private boolean inUse;
    private Doing doing = Doing.NOTHING;
    private Said said = Said.NOTHING;
    /** The version being downloaded, or the one that was refused. */
    private String about = "";
    private Release.Refusal refusal;
    private String problem = "";
    /** Downloaded, checked, and waiting to be installed. */
    private Release ready;
    /** Going in while the app is closed, so there's nobody to ask anything. */
    private boolean quiet;
    /** Android's own question has been opened for this install. */
    private boolean questionOpened;
    /** The phone has just blocked an update someone asked for, and they haven't been told what to do yet. */
    private boolean tellBlocked;
    /** The install that's under way: answers about any other one are old news. */
    private volatile int session = -1;

    // ---- shared with the NFC thread
    private volatile boolean installing;
    private final AtomicInteger cards = new AtomicInteger();

    static Updater get(Context c) {
        Context app = c.getApplicationContext();
        if (instance == null || instance.app != app) {
            instance = new Updater(app, RELEASES);
        }
        return instance;
    }

    Updater(Context app, String releases) {
        this.app = app;
        this.releases = releases;
        prefs = app.getSharedPreferences("updates", Context.MODE_PRIVATE);
        installed = installedApp();
        long before = prefs.getLong("ran", 0);
        if (before != installed.versionCode) {
            // The first start of this version. What was remembered about older ones no longer matters.
            prefs.edit().clear().putLong("ran", installed.versionCode)
                    .putBoolean("news", before != 0 && before < installed.versionCode)
                    .putBoolean("introduced", prefs.getBoolean("introduced", false)).commit();
            deleteDownloads();
        }
        String saved = prefs.getString("ready", null);
        if (saved != null) {
            try {
                Release r = Release.parse(saved);
                if (r.versionCode > installed.versionCode && file(r).length() == r.size) {
                    ready = r;
                }
            } catch (IOException e) {
                prefs.edit().remove("ready").apply();
            }
        }
    }

    private void work(Runnable r) {
        working.incrementAndGet();
        worker.execute(() -> {
            try {
                r.run();
            } finally {
                working.decrementAndGet();
            }
        });
    }

    /** For the tests: everything handed to the worker thread has been done. */
    boolean workerIdle() {
        return working.get() == 0;
    }

    // ================================================================== what the screen shows

    Doing doing() {
        return doing;
    }

    Said said() {
        return said;
    }

    /** The checked download that's waiting to be installed, or null. */
    Release ready() {
        return ready;
    }

    /** The version {@link #doing} or {@link #said} is about. */
    String about() {
        return about;
    }

    Release.Refusal refusal() {
        return refusal;
    }

    /** Why Android didn't install it, in words. */
    String problem() {
        return problem;
    }

    /** What kept the waiting version out when it was last tried, if that was the phone itself. Otherwise null. */
    Block blocked() {
        return ready != null && prefs.getLong("blocked version", 0) == ready.versionCode
                ? Block.valueOf(prefs.getString("blocked", Block.APP_CHECK.name())) : null;
    }

    /** True once after the phone blocked an update that someone asked for, when they're looking at the app again. */
    boolean takeBlocked() {
        boolean tell = tellBlocked && screen != null;
        tellBlocked &= !tell;
        return tell;
    }

    /** What's new in the version that's on the phone, once GitHub has said. */
    List<String> notes() {
        try {
            String saved = prefs.getString("current", null);
            return saved != null ? Release.parse(saved).notes : Collections.emptyList();
        } catch (IOException e) {
            return Collections.emptyList();
        }
    }

    /** True once after a new version was installed. */
    boolean takeNews() {
        boolean news = prefs.getBoolean("news", false);
        if (news) {
            prefs.edit().remove("news").apply();
        }
        return news;
    }

    // ================================================================== Android's permission to install updates

    /** Android asks once per app whether it may install updates ("Allow from this source"). */
    boolean allowed() {
        return Build.VERSION.SDK_INT < 26 || app.getPackageManager().canRequestPackageInstalls();
    }

    /** Whether the one-time question should be put to the person now: once, the first time the app is opened. */
    boolean shouldIntroduce() {
        return !allowed() && !prefs.getBoolean("introduced", false);
    }

    void introduced() {
        prefs.edit().putBoolean("introduced", true).apply();
    }

    /** Off to Android's settings to allow updates. Android 11 restarts the app on the way back, so it's saved. */
    void goingToAllow(boolean thenInstall) {
        prefs.edit().putBoolean("allowing", true).putBoolean("then install", thenInstall).commit();
    }

    /** Back from Android's settings: true when updates have just been allowed. Installs if that's what was wanted. */
    boolean backFromAllowing() {
        if (!prefs.getBoolean("allowing", false)) {
            return false;
        }
        boolean install = prefs.getBoolean("then install", false);
        prefs.edit().remove("allowing").remove("then install").apply();
        if (!allowed()) {
            return false;
        }
        if (install) {
            installNow();
        }
        return true;
    }

    /**
     * Whether a new version can go in with nothing to press: Android 12 and newer, once updates are allowed. If Android
     * wanted to ask anyway, or it didn't work, that version waits for Update now instead.
     */
    boolean installsItself() {
        return Build.VERSION.SDK_INT >= 31 && allowed()
                && (ready == null || prefs.getLong("needs a person", 0) != ready.versionCode);
    }

    // ================================================================== the app opens and closes

    void opened(Screen s) {
        screen = s;
        inUse = true;
    }

    /** The app is in front again. After Android's question, its answer normally closes the app or arrives at once. */
    void inFront() {
        if (doing == Doing.INSTALLING && questionOpened) {
            watch(20_000);
        }
    }

    /** {@code backSoon}: the app itself opened another screen (NFC settings, say) that leads straight back here. */
    void closed(boolean backSoon) {
        screen = null;
        inUse = backSoon;
        installWhileAway();
    }

    private void changed() {
        if (screen != null) {
            screen.updatesChanged();
        }
    }

    // ================================================================== cards come first

    /**
     * NFC thread: a card is about to be used. False when an install has already started, because the app is about to
     * close: the card mustn't be touched. Always pair a true with {@link #cardDone}.
     */
    boolean cardStarts() {
        cards.incrementAndGet(); // before looking at "installing"; install() does it the other way round
        if (installing) {
            cards.decrementAndGet();
            return false;
        }
        return true;
    }

    /** NFC thread. */
    void cardDone() {
        cards.decrementAndGet();
    }

    // ================================================================== looking for a new version

    /** Looks for a new version. {@code asked}: someone pressed the button, so say how it went either way. */
    void check(boolean asked) {
        if (doing != Doing.NOTHING) {
            return;
        }
        long ago = System.currentTimeMillis() - prefs.getLong("checked", 0);
        if (!asked && ago >= 0 && ago < CHECK_EVERY_MS) {
            return;
        }
        doing = Doing.CHECKING;
        if (asked) {
            said = Said.NOTHING;
        }
        changed();
        work(() -> look(asked));
    }

    /** Worker thread: asks GitHub for the newest version, downloads it if it's newer, and checks the download. */
    private void look(boolean asked) {
        Release newest = null;
        Release.Refusal no = null;
        Said how;
        try {
            newest = Release.parse(text(releases + "/latest/download/latest.json"));
            if (newest.versionCode <= installed.versionCode) {
                how = Said.UP_TO_DATE;
            } else if (!asked && newest.sha256.equals(prefs.getString("refused", null))) {
                how = Said.REFUSED; // the same file as before: no need to download it again
                no = Release.Refusal.valueOf(prefs.getString("refused why", Release.Refusal.UNREADABLE.name()));
            } else {
                File f = file(newest);
                if (!isWhole(f, newest)) {
                    String name = newest.versionName;
                    main.post(() -> {
                        doing = Doing.DOWNLOADING;
                        about = name;
                        changed();
                    });
                    download(newest, f);
                }
                no = newest.refuse(read(f), installed);
                how = no != null ? Said.REFUSED : Said.NOTHING;
            }
        } catch (Release.Unusable e) {
            Log.w(TAG, "GitHub's answer can't be used", e);
            how = Said.UNCLEAR;
        } catch (IOException e) {
            Log.w(TAG, "Couldn't reach GitHub", e);
            how = Said.NO_CONNECTION;
        } catch (RuntimeException | Error e) { // whatever goes wrong with an update must never close the app on someone
            Log.w(TAG, "Looking for a new version went wrong", e);
            how = Said.UNCLEAR;
        }
        Release found = newest;
        Release.Refusal why = no;
        Said result = how;
        main.post(() -> looked(asked, found, result, why));
    }

    private void looked(boolean asked, Release newest, Said how, Release.Refusal why) {
        doing = Doing.NOTHING;
        switch (how) {
            case NOTHING: // a new version, downloaded and checked
                said = Said.NOTHING;
                ready = newest;
                prefs.edit().putString("ready", newest.toJson()).putLong("checked", System.currentTimeMillis())
                        .remove("refused").remove("refused why").apply();
                break;
            case UP_TO_DATE:
                // Also when a version that was ready has been taken down from GitHub: then it isn't installed.
                said = Said.UP_TO_DATE;
                ready = null;
                prefs.edit().remove("ready").putLong("checked", System.currentTimeMillis()).apply();
                if (newest.versionCode == installed.versionCode) {
                    prefs.edit().putString("current", newest.toJson()).apply();
                }
                work(this::deleteDownloads);
                break;
            case REFUSED:
                said = Said.REFUSED;
                about = newest.versionName;
                refusal = why;
                ready = null;
                prefs.edit().remove("ready").putString("refused", newest.sha256).putString("refused why", why.name())
                        .putLong("checked", System.currentTimeMillis()).apply();
                work(this::deleteDownloads);
                break;
            default: // no connection, or nothing usable: only worth a word when someone asked
                if (asked) {
                    said = how;
                }
                break;
        }
        changed();
        installWhileAway();
    }

    // ================================================================== installing

    /** Someone pressed Update now. */
    void installNow() {
        install(false);
    }

    /** The app has been left, so a new version can go in without anyone having to wait for it. */
    private void installWhileAway() {
        if (!inUse && ready != null && installsItself()) {
            install(true);
        }
    }

    private void install(boolean whileAway) {
        if (ready == null || doing != Doing.NOTHING) {
            return;
        }
        installing = true; // from here on, taps are turned away (cardStarts)
        if (cards.get() > 0) { // a card is being used right now: it goes first
            installing = false;
            main.postDelayed(() -> {
                if (whileAway) {
                    installWhileAway();
                } else {
                    install(false);
                }
            }, 400);
            return;
        }
        quiet = whileAway;
        questionOpened = false;
        session = -1;
        doing = Doing.INSTALLING;
        said = Said.NOTHING;
        about = ready.versionName;
        Release r = ready;
        changed();
        watch(90_000);
        work(() -> {
            try {
                File f = file(r);
                if (!isWhole(f, r) || r.refuse(read(f), installed) != null) {
                    main.post(this::downloadGone);
                    return;
                }
                hand(f);
                // Android closes the app when it's done, or answers in UpdateReceiver.
            } catch (IOException | RuntimeException | Error e) {
                Log.w(TAG, "Couldn't hand version " + r.versionName + " to Android", e);
                main.post(() -> failed("Android wouldn't take the file"));
            }
        });
    }

    /** Worker thread: hands the checked file to Android. */
    private void hand(File f) throws IOException {
        PackageInstaller installer = app.getPackageManager().getPackageInstaller();
        forgetSessions(installer);
        PackageInstaller.SessionParams p = new PackageInstaller.SessionParams(
                PackageInstaller.SessionParams.MODE_FULL_INSTALL);
        p.setAppPackageName(app.getPackageName());
        p.setSize(f.length());
        if (Build.VERSION.SDK_INT >= 31) {
            p.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED);
        }
        int id = installer.createSession(p);
        try (PackageInstaller.Session s = installer.openSession(id)) {
            try (InputStream in = new FileInputStream(f);
                 OutputStream out = s.openWrite("CardCopier.apk", 0, f.length())) {
                copy(in, out);
                s.fsync(out);
            }
            session = id;
            Intent answer = new Intent(app, UpdateReceiver.class).putExtra("session", id);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT
                    | (Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0); // Android adds its answer to it
            s.commit(PendingIntent.getBroadcast(app, id, answer, flags).getIntentSender());
        }
    }

    /** Android's answer about an install (UpdateReceiver). When it worked, this is already the new version. */
    @SuppressWarnings("deprecation")
    void answer(Intent i) {
        int status = i.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
        if (status == PackageInstaller.STATUS_SUCCESS) {
            return;
        }
        String message = String.valueOf(i.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE));
        int developer = i.getIntExtra(DEVELOPER_CHECK, -1);
        Log.i(TAG, "Android's answer about an install: " + status + " " + message + ", developer check " + developer);
        Block by = developer == 2 ? Block.DEVELOPER
                : developer < 0 && message.contains("INSTALL_FAILED_VERIFICATION_FAILURE") ? Block.APP_CHECK : null;
        if (i.getIntExtra("session", -2) != session) { // about an earlier try
            if (doing != Doing.INSTALLING) {
                needsAPerson(); // the app was closed while it waited: don't try the same thing again by itself
                if (by != null) {
                    remember(by);
                }
                changed();
            }
            return;
        }
        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            Intent question = i.getParcelableExtra(Intent.EXTRA_INTENT);
            if (!quiet && screen != null && question != null) {
                questionOpened = true;
                main.removeCallbacks(giveUp); // it can wait on the screen for as long as it takes
                screen.askAndroid(question);
            } else {
                // Nobody is looking, so don't ask: Update now is there the next time the app is open.
                needsAPerson();
                stopInstalling();
                work(() -> forgetSessions(app.getPackageManager().getPackageInstaller()));
            }
        } else if (by != null) {
            tellBlocked = !quiet;
            remember(by);
            needsAPerson();
            stopInstalling();
        } else if (developer == 1) {
            failed("Android has to check it first, and that needs the internet");
        } else if (developer == 0 || message.contains("INSTALL_FAILED_VERIFICATION_TIMEOUT")) {
            failed("Android couldn't finish checking it, so try again later");
        } else if (status == PackageInstaller.STATUS_FAILURE_ABORTED && questionOpened) {
            stopInstalling(); // someone said no to Android's question
        } else {
            failed(words(status));
        }
    }

    private static String words(int status) {
        switch (status) {
            case PackageInstaller.STATUS_FAILURE_STORAGE:
                return "there isn't enough space on the phone";
            case PackageInstaller.STATUS_FAILURE_CONFLICT:
            case PackageInstaller.STATUS_FAILURE_INCOMPATIBLE:
            case PackageInstaller.STATUS_FAILURE_INVALID:
                return "Android says it doesn't fit the version on this phone";
            case PackageInstaller.STATUS_FAILURE_BLOCKED:
            case PackageInstaller.STATUS_FAILURE_ABORTED: // without a question: Play Protect, usually
                return "this phone blocked it, so check for a message from Play Protect";
            default:
                return "Android didn't say why";
        }
    }

    private void failed(String why) {
        said = Said.NOT_INSTALLED;
        problem = why;
        prefs.edit().remove("blocked version").apply(); // it's something else this time
        needsAPerson();
        stopInstalling();
    }

    /** Kept until the version is in: the way past Android's block takes a day, and the app won't stay open for that. */
    private void remember(Block by) {
        if (ready != null) {
            prefs.edit().putString("blocked", by.name()).putLong("blocked version", ready.versionCode).apply();
        }
    }

    private void needsAPerson() {
        if (ready != null) {
            prefs.edit().putLong("needs a person", ready.versionCode).apply();
        }
    }

    /** The file that was ready has gone or changed (Android may clear the cache). Get it again. */
    private void downloadGone() {
        ready = null;
        prefs.edit().remove("ready").remove("checked").apply();
        stopInstalling();
        if (inUse) {
            check(false);
        }
    }

    private void stopInstalling() {
        main.removeCallbacks(giveUp);
        session = -1;
        installing = false;
        doing = Doing.NOTHING;
        changed();
    }

    private final Runnable giveUp = this::noAnswer;

    private void noAnswer() {
        if (doing == Doing.INSTALLING) {
            work(() -> forgetSessions(app.getPackageManager().getPackageInstaller()));
            failed("Android didn't answer");
        }
    }

    /** Installing has to end within this time, or taps would be turned away for good. */
    private void watch(long ms) {
        main.removeCallbacks(giveUp);
        main.postDelayed(giveUp, ms);
    }

    /** Worker thread: drops earlier tries that Android is still holding on to. */
    private static void forgetSessions(PackageInstaller installer) {
        for (PackageInstaller.SessionInfo s : installer.getMySessions()) {
            try {
                installer.abandonSession(s.getSessionId());
            } catch (RuntimeException ignored) {
                // it ended by itself
            }
        }
    }

    // ================================================================== files, checks and the network (worker thread)

    private File dir() {
        return new File(app.getCacheDir(), "update");
    }

    private File file(Release r) {
        return new File(dir(), r.fileName());
    }

    private void deleteDownloads() {
        File[] files = dir().listFiles();
        for (int i = 0; files != null && i < files.length; i++) {
            files[i].delete();
        }
    }

    private void download(Release r, File f) throws IOException {
        deleteDownloads(); // only one version is ever kept
        dir().mkdirs();
        File part = new File(dir(), "part");
        MessageDigest sha = sha256();
        HttpURLConnection c = open(releases + "/download/v" + r.versionName + "/" + r.fileName());
        try (InputStream in = c.getInputStream(); OutputStream out = new FileOutputStream(part)) {
            byte[] b = new byte[16 * 1024];
            long got = 0;
            for (int n = in.read(b); n != -1; n = in.read(b)) {
                got += n;
                if (got > r.size) {
                    throw new Release.Unusable("longer than latest.json says");
                }
                sha.update(b, 0, n);
                out.write(b, 0, n);
            }
        } finally {
            c.disconnect();
        }
        if (part.length() != r.size || !hex(sha.digest()).equals(r.sha256)) {
            part.delete();
            throw new Release.Unusable("not the file latest.json describes");
        }
        if (!part.renameTo(f)) {
            throw new IOException("couldn't save the download");
        }
    }

    private static boolean isWhole(File f, Release r) throws IOException {
        if (f.length() != r.size) {
            return false; // also when there's no file
        }
        MessageDigest sha = sha256();
        try (InputStream in = new FileInputStream(f)) {
            byte[] b = new byte[16 * 1024];
            for (int n = in.read(b); n != -1; n = in.read(b)) {
                sha.update(b, 0, n);
            }
        }
        return hex(sha.digest()).equals(r.sha256);
    }

    private static String text(String url) throws IOException {
        HttpURLConnection c = open(url);
        try (InputStream in = c.getInputStream()) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] b = new byte[4096];
            for (int n = in.read(b); n != -1; n = in.read(b)) {
                out.write(b, 0, n);
                if (out.size() > MAX_INFO) {
                    throw new Release.Unusable("far too long for latest.json");
                }
            }
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        } finally {
            c.disconnect();
        }
    }

    private static HttpURLConnection open(String url) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(10_000);
        c.setReadTimeout(15_000);
        c.setUseCaches(false);
        c.setRequestProperty("User-Agent", "CardCopier"); // Android would otherwise send the phone's model
        int status = c.getResponseCode(); // follows GitHub's redirects
        if (status != HttpURLConnection.HTTP_OK) {
            c.disconnect();
            throw new Release.Unusable("GitHub answered " + status);
        }
        return c;
    }

    /** What an app file is, once Android has checked its signature; null when it isn't a properly signed app. */
    private Release.Apk read(File f) {
        PackageInfo p = app.getPackageManager().getPackageArchiveInfo(f.getPath(), SIGNERS);
        return p != null ? facts(p) : null;
    }

    private Release.Apk installedApp() {
        try {
            return facts(app.getPackageManager().getPackageInfo(app.getPackageName(), SIGNERS));
        } catch (PackageManager.NameNotFoundException e) {
            throw new IllegalStateException(e); // this very app is installed
        }
    }

    @SuppressWarnings("deprecation")
    private static Release.Apk facts(PackageInfo p) {
        Signature[] certificates = Build.VERSION.SDK_INT < 28 ? p.signatures
                : p.signingInfo != null ? p.signingInfo.getApkContentsSigners() : null;
        Set<String> signers = new HashSet<>();
        for (int i = 0; certificates != null && i < certificates.length; i++) {
            signers.add(hex(sha256().digest(certificates[i].toByteArray())));
        }
        return new Release.Apk(p.packageName, Build.VERSION.SDK_INT >= 28 ? p.getLongVersionCode() : p.versionCode,
                signers);
    }

    private static void copy(InputStream in, OutputStream out) throws IOException {
        byte[] b = new byte[16 * 1024];
        for (int n = in.read(b); n != -1; n = in.read(b)) {
            out.write(b, 0, n);
        }
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e); // every Android has it
        }
    }

    private static String hex(byte[] b) {
        StringBuilder s = new StringBuilder(b.length * 2);
        for (byte x : b) {
            s.append(String.format(Locale.ROOT, "%02x", x));
        }
        return s.toString();
    }
}
