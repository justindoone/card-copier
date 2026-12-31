package home.cardcopier;

import android.animation.LayoutTransition;
import android.animation.ValueAnimator;
import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.nfc.NfcAdapter;
import android.nfc.Tag;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.text.InputType;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.IOException;
import java.text.DateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * One screen: "Copy a card" (tap the source, then the destination) and "Check a card" (read only).
 * The source link is held in memory only and forgotten whenever the app is left.
 */
public class MainActivity extends Activity implements NfcAdapter.ReaderCallback, Updater.Screen {

    private enum Mode { SOURCE, DESTINATION, CHECK }

    /** What a message means: sets the sound, the buzz and the dot in Recent. */
    private enum Kind { GOOD, BAD, INFO }

    private final Object lock = new Object();
    // ---- in memory only
    private Copier.Source source;
    private Mode mode = Mode.SOURCE;
    private final Map<String, EnumSet<Copier.Ask>> yes = new HashMap<>();
    private String lastCheckedUid;
    /** The last checked card has a Yoto link that Card Copier didn't write, so copying onto it is refused. */
    private boolean lastCheckedIsUnknownYoto;
    /** What the last checked card held, to redraw its details when it's protected or marked. */
    private Copier.Report lastReport;
    /** Check mode: the card checked before the last one, to compare them byte for byte. Holds its link. */
    private Compare.Snapshot prevSnap;
    private String prevName;
    /** Check mode: how the last checked card compares with the one before it (null: nothing to compare). */
    private Compare.Result lastCompare;
    private String lastCompareWith;
    /** The destination just tapped already holds exactly the source's link: it can be written again on request. */
    private String exactCopyUid;
    private String restoreArmedUid;
    private boolean nfcOff;
    /** Bumped by every tap and screen change, so a delayed step never overwrites something newer. */
    private final AtomicInteger seq = new AtomicInteger();

    private SharedPreferences prefs;
    private NfcAdapter nfc;
    private Chime chime;
    private Sheet openSheet;
    private boolean watchingNfc;
    private Updater updater;
    /** A sheet about updates. Nobody has to answer it, so a tapped card closes it. */
    private Sheet updateSheet;
    /** The app has opened a screen that leads straight back to it, so it isn't really being left. */
    private boolean backSoon;
    private boolean refusalLogged;
    /** The message to someone whose card was turned away during an update (what {@link #show} returned), or 0. */
    private volatile int turnedAway;
    /** Gone to turn on the phone's developer options, which is only the first step of {@link #howToAllow}. */
    private boolean moreSteps;

    // ---- views
    private Stage stage;
    private StepBar steps;
    private TextView titleView;
    private TextView bodyView;
    private TextView nfcPill;
    private Ui.Glyph nfcDot;
    private ValueAnimator nfcPulse;
    private LinearLayout sourceChip;
    private TextView sourceChipText;
    private Button copyButton;
    private Button checkButton;
    private Button nameButton;
    private Button protectButton;
    private Button plainButton;
    private Button unprotectButton;
    private Button putBackButton;
    private Button rewriteButton;
    private Button nfcButton;
    private LinearLayout details;
    private LinearLayout detailsRows;
    private String detailsFor;
    private LinearLayout recentList;
    private TextView recentEmpty;
    private LinearLayout updateBar;
    private TextView updateBarTitle;
    private TextView updateBarText;
    private Button updateBarButton;
    private TextView updateStatus;
    private TextView updateNotes;
    private Button updateButton;
    private Button allowUpdatesButton;
    private Button howToAllowButton;

    /** The app's lists, as the copy logic sees them. */
    private final Copier.Cards cards = new Copier.Cards() {
        @Override
        public boolean isProtected(String uid) {
            return protectedCards().contains(uid);
        }

        @Override
        public boolean isOurs(String uid) {
            return madeCards().contains(uid) || plainCards().contains(uid);
        }

        @Override
        public void claim(String uid) {
            markMade(uid); // saved for good (commit) before the first write
        }

        @Override
        public void keep(String uid, byte[] previous) {
            saveBackup(uid, previous, describe(previous)); // saved for good (commit) before the first write
        }
    };

    /** NFC switched on or off in the quick settings while the app is open. */
    private final BroadcastReceiver nfcState = new BroadcastReceiver() {
        @Override
        public void onReceive(Context c, Intent i) {
            refreshNfc(); // only re-reads the phone's NFC state
        }
    };

    // ================================================================== lifecycle

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        prefs = getSharedPreferences("cardcopier", MODE_PRIVATE);
        chime = new Chime();
        updater = Updater.get(this);
        setUpWindow();
        buildUi();
        updatesChanged();
        if (updater.takeNews()) {
            log(Kind.GOOD, "Updated to version " + versionName());
        }
    }

    @Override
    protected void onStart() {
        super.onStart();
        updater.opened(this);
    }

    @Override
    protected void onStop() {
        super.onStop();
        updater.closed(backSoon || isChangingConfigurations()); // a new version may go in now
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        chime.release();
    }

    @Override
    protected void onResume() {
        super.onResume();
        IntentFilter f = new IntentFilter(NfcAdapter.ACTION_ADAPTER_STATE_CHANGED);
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(nfcState, f, Context.RECEIVER_EXPORTED); // sent by the NFC service, not this app
        } else {
            registerReceiver(nfcState, f);
        }
        watchingNfc = true;
        refreshNfc();

        backSoon = false;
        updater.inFront();
        if (updater.backFromAllowing()) {
            log(Kind.GOOD, "Updates are on");
        }
        updater.check(false);
        updatesChanged();
        if (moreSteps) {
            moreSteps = false;
            if (updater.blocked() != null && developerOptionsOn()) {
                howToAllow();
            }
        }
        if (updater.shouldIntroduce()) {
            stage.postDelayed(() -> {
                boolean busy = openSheet != null && openSheet.isOpen();
                synchronized (lock) {
                    busy |= source != null;
                }
                if (watchingNfc && !busy && updater.shouldIntroduce()) {
                    askToAllowUpdates(false);
                }
            }, 900);
        }
    }

    private void refreshNfc() {
        nfc = NfcAdapter.getDefaultAdapter(this);
        if (nfc == null) {
            nfcOff = false;
            setNfcPill(Ui.SLATE, "No NFC", false);
            show(Stage.Scene.NO_NFC, "No NFC on this phone", "Card Copier needs NFC to read and write cards.",
                    Kind.INFO);
            return;
        }
        if (!nfc.isEnabled()) {
            nfcOff = true;
            setNfcPill(Ui.AMBER, "NFC off", false);
            show(Stage.Scene.NFC_OFF, "NFC is off", "Turn it on to copy cards.", Kind.INFO);
            return;
        }
        nfcOff = false;
        setNfcPill(Ui.GREEN, "NFC on", true);
        Bundle extras = new Bundle();
        extras.putInt(NfcAdapter.EXTRA_READER_PRESENCE_CHECK_DELAY, 300);
        nfc.enableReaderMode(this, this, NfcAdapter.FLAG_READER_NFC_A | NfcAdapter.FLAG_READER_SKIP_NDEF_CHECK
                | NfcAdapter.FLAG_READER_NO_PLATFORM_SOUNDS, extras);
        showPrompt();
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (watchingNfc) {
            unregisterReceiver(nfcState);
            watchingNfc = false;
        }
        if (nfc != null) {
            nfc.disableReaderMode(this);
        }
        if (nfcPulse != null) {
            nfcPulse.cancel();
            nfcPulse = null;
        }
        if (openSheet != null) {
            openSheet.dismissQuietly();
            openSheet = null;
        }
        // Forget the source whenever the app is left (say, to link the master card to the next playlist in the
        // Yoto app), so an old playlist can never be copied by mistake.
        synchronized (lock) {
            source = null;
            if (mode == Mode.DESTINATION) {
                mode = Mode.SOURCE;
            }
            yes.clear();
            restoreArmedUid = null;
            exactCopyUid = null;
            forgetComparison(); // it holds a link too
        }
        updateChrome();
    }

    // ================================================================== taps

    @Override
    public void onTagDiscovered(Tag tag) {
        AndroidTagIo io = null;
        try {
            io = AndroidTagIo.open(tag);
            if (io == null) {
                show(Stage.Scene.CANT_USE, "Can't use this card", "Card Copier works with MIFARE Ultralight and NTAG "
                        + "cards, like Yoto's own.", Kind.BAD);
                return;
            }
            tap(io);
        } catch (IOException e) {
            lost();
        } finally {
            if (io != null) {
                io.close();
            }
        }
    }

    /** Everything a tap does once the card is open. Package-private so the screen previews can tap fake cards. */
    void tap(TagIo io) {
        if (!updater.cardStarts()) { // installing a new version closes the app, maybe halfway through a card
            turnedAway = show(Stage.Scene.NOTE, "Card Copier is updating", "This card wasn't touched. The app closes in "
                    + "a moment: open it again, then tap the card.", Kind.INFO);
            runOnUiThread(this::updateOver); // it may have ended just now
            return;
        }
        try {
            use(io);
        } finally {
            updater.cardDone();
        }
    }

    /** An update that turned a card away has ended without closing the app: ask for the card again. */
    private void updateOver() {
        if (turnedAway != 0 && updater.doing() != Updater.Doing.INSTALLING) {
            if (seq.get() == turnedAway) {
                showPrompt();
            }
            turnedAway = 0;
        }
    }

    private void use(TagIo io) {
        seq.incrementAndGet();
        runOnUiThread(() -> {
            if (updateSheet != null) {
                updateSheet.dismissQuietly();
                updateSheet = null;
            }
            stage.setScene(Stage.Scene.WORKING);
            chime.tick();
        });
        synchronized (lock) {
            exactCopyUid = null; // the "Rewrite it anyway" offer is for the card just tapped only
            try {
                switch (mode) {
                    case CHECK:
                        onCheck(io);
                        break;
                    case SOURCE:
                        onSource(Copier.readOnly(io)); // no write command at all
                        break;
                    default:
                        if (source == null) {
                            mode = Mode.SOURCE;
                            showPrompt();
                        } else {
                            onDestination(io);
                        }
                        break;
                }
            } catch (IOException e) {
                lost();
            } catch (RuntimeException e) {
                show(Stage.Scene.PROBLEM, "Something went wrong", String.valueOf(e.getMessage()), Kind.BAD);
            }
        }
    }

    private void lost() {
        show(Stage.Scene.PROBLEM, "Lost the card part way", "Hold it flat on the back of the phone and tap again. "
                + "A card being copied is left empty, never half-written.", Kind.BAD);
    }

    private void onSource(TagReader card) throws IOException {
        Copier.SourceRead r = Copier.readSource(card);
        if (r.source == null) {
            switch (r.problem) {
                case SHOP_CARD:
                    show(Stage.Scene.CANT_USE, "That's a shop-bought card", "It's locked. Card Copier only copies "
                            + "your own Make Your Own cards.", Kind.BAD);
                    break;
                case NOT_YOTO:
                    show(Stage.Scene.CANT_USE, "No Yoto link on this card", "It has something on it, but not a Yoto "
                            + "playlist link. Tap your Yoto card that's linked to the playlist.", Kind.BAD);
                    break;
                case DAMAGED:
                    show(Stage.Scene.PROBLEM, "Couldn't read that card", "Couldn't make sense of what's on it. Tap it "
                            + "again.", Kind.BAD);
                    break;
                default:
                    show(Stage.Scene.CANT_USE, "No playlist link on this card", "Tap your Yoto card after linking it "
                            + "to a playlist in the Yoto app.", Kind.BAD);
                    break;
            }
            return;
        }
        String uid = CardLogic.hex(r.source.uid);
        boolean wasProtected = protectedCards().contains(uid);
        protect(uid); // the backstop: a source card is never written, ever
        source = r.source;
        mode = Mode.DESTINATION;
        yes.clear();
        String name = nameOf(source.id);
        log(Kind.INFO, "Source: " + name + (wasProtected ? "" : " (now protected)"));
        int mine = show(Stage.Scene.GOOD, "Source: " + name, "Now tap the DESTINATION card: a blank, or a copy you "
                + "want to change.", Kind.GOOD, Boolean.FALSE);
        later(mine, 760, () -> {
            stage.setPair(true, initial(name));
            stage.setScene(Stage.Scene.DESTINATION);
        });
    }

    private void onDestination(TagIo io) throws IOException {
        String uid = CardLogic.hex(io.uid());
        EnumSet<Copier.Ask> allowed = yes.containsKey(uid) ? yes.get(uid) : EnumSet.noneOf(Copier.Ask.class);
        Copier.Result r = Copier.copy(source, io, allowed, cards);
        String name = nameOf(source.id);
        switch (r.outcome) {
            case IS_SOURCE: {
                Copier.SourceRead again = Copier.readSource(Copier.readOnly(io));
                if (again.source != null && !Arrays.equals(again.source.message, source.message)) {
                    source = again.source;
                    String now = nameOf(source.id);
                    log(Kind.INFO, "Source re-read: " + now);
                    show(Stage.Scene.GOOD, "Source updated: " + now, "Your source card now holds " + now + ". Tap the "
                            + "DESTINATION card.", Kind.GOOD);
                } else {
                    show(Stage.Scene.NOTE, "That's your source card", name + " is protected and only ever read. Tap "
                            + "the DESTINATION card.", Kind.INFO);
                }
                break;
            }
            case COPIED: {
                yes.remove(uid);
                markMade(uid);
                // What was replaced was saved before the first write (Cards.keep), so it can be put back.
                String what = r.previous != null ? describe(r.previous) : null;
                String replaced = what != null ? " Replaced " + what + " (saved: Check a card → Put back)." : "";
                // Every copy is written like a brand-new card: wiped, advanced value, link, read back.
                String steps = r.setUp ? "New card: wiped, advanced value written, link copied and read back."
                        : r.setupWritten ? "Wiped like a new card, advanced value written, link copied and read back."
                        : "Wiped like a new card, link copied and read back. Its advanced value is a different valid "
                        + "one, so it was checked and left as it is.";
                String done = r.rewritten ? steps + " It matches your Yoto card's link exactly." : steps;
                log(Kind.GOOD, (r.rewritten ? "Rewrote " : "Copied ") + name + (r.setUp ? " to a new card" : "")
                        + (what != null ? ", replacing " + what : ""));
                // A copy downloads for itself, and only while the Yoto card it came from still holds this link.
                show(Stage.Scene.COPIED, (r.rewritten ? "Rewrote " : "Copied ") + name, done + replaced
                        + "\nBefore you relink your Yoto card, put this copy in your player on Wi-Fi and let it "
                        + "finish downloading.", Kind.GOOD);
                break;
            }
            case ALREADY_COPY: {
                exactCopyUid = uid;
                String note = r.chip != null && r.chip.fit != CardLogic.Fit.GOOD ? " Note: it's a " + r.chip.name
                        + ", not the kind Yoto uses, so it may not play." : "";
                log(Kind.INFO, "Already an exact copy of " + name);
                show(Stage.Scene.GOOD, "Already an exact copy", sameLinkWords(r.compare) + note, Kind.GOOD);
                break;
            }
            case ASK:
                ask(uid, r, name);
                break;
            case REFUSED:
                if (r.why == Copier.Why.YOTO_CARD) {
                    String what = r.otherId != null ? nameOf(r.otherId) : "a Yoto link";
                    log(Kind.BAD, "Not written: a card with " + what + " that Card Copier didn't make");
                    show(Stage.Scene.REFUSED, "Not written: Yoto card", "It has " + what + " on it and Card Copier "
                            + "didn't make it, so it could be one of your Yoto cards.\nTo copy from it instead, press "
                            + "Start over. A plain card from NFC Tools? Check it and mark it as plain.", Kind.BAD);
                    break;
                }
                // fall through
            case FAILED:
            default: {
                String[] w = why(r.why);
                log(Kind.BAD, "Not copied: " + w[0]);
                Stage.Scene scene = r.outcome == Copier.Outcome.FAILED ? Stage.Scene.PROBLEM
                        : r.why == Copier.Why.PROTECTED ? Stage.Scene.REFUSED : Stage.Scene.CANT_USE;
                show(scene, w[0], w[1], Kind.BAD);
                break;
            }
        }
    }

    private void ask(String uid, Copier.Result r, String name) {
        if (r.ask == Copier.Ask.IS_A_COPY) {
            boolean rewrite = r.why == Copier.Why.SAME_LINK;
            show(Stage.Scene.ASK, "Is this card your copy?", "Waiting for your answer…", Kind.INFO);
            runOnUiThread(() -> askIsACopy(uid, name, rewrite, r.compare));
            return;
        }
        final String title;
        final String message;
        final String okLabel;
        switch (r.why) {
            case OTHER_PLAYLIST:
                title = "Replace " + nameOf(r.otherId) + "?";
                message = "This is one of your copies (" + (madeCards().contains(uid) ? "Card Copier made it"
                        : "you marked it as a plain card") + "). It has " + nameOf(r.otherId) + " on it.\n\n"
                        + "Replace it with " + name + "? What's on it now is saved first, so it can be put back.";
                okLabel = "Replace with " + name;
                break;
            case OLD_LINK:
                title = "Update this copy of " + name + "?";
                message = "It has " + name + " on it, but not the same link as your Yoto card: " + codeWords(r.compare)
                        + ". (" + (madeCards().contains(uid) ? "Card Copier made it." : "You marked it as a plain card.")
                        + ")\n\nA copy with an old link can't download anything new. Replace it with the link on your "
                        + "Yoto card now? What's on it is saved first, so it can be put back.";
                okLabel = "Update it";
                break;
            case OTHER_DATA:
                title = "Replace what's on this card?";
                message = "It has other data on it (not a Yoto link).\n\nReplace it with " + name + "? What's on it "
                        + "now is saved first, so it can be put back.";
                okLabel = "Replace with " + name;
                break;
            case UNTESTED_CARD:
                title = "Different kind of card";
                message = "This is an " + r.chip.name + ", not the MIFARE Ultralight EV1 (48-byte) kind Yoto uses. "
                        + "Copies on it may not play on your Yoto.";
                okLabel = "Try anyway";
                break;
            default:
                title = "Card set up with the wrong size";
                message = "Its setup says it's bigger than it really is (probably a wrong advanced value). Copies on "
                        + "it may not play.";
                okLabel = "Try anyway";
                break;
        }
        final EnumSet<Copier.Ask> what = EnumSet.of(r.ask);
        final String doing = r.why == Copier.Why.OLD_LINK ? "to update it." : "to copy " + name + " onto it.";
        show(Stage.Scene.ASK, title, "Waiting for your answer…", Kind.INFO);
        runOnUiThread(() -> sheet(new Sheet(this, Ui.AMBER, Stage.Badge.QUESTION, title, message)
                .button(okLabel, Sheet.Style.FILLED, () -> allow(uid, what, doing))
                .button("Cancel", Sheet.Style.TONAL, this::cancelled)
                .onCancel(this::cancelled)));
    }

    /** The person said yes: note it for this card only, and ask them to tap it again. */
    private void allow(String uid, EnumSet<Copier.Ask> asks, String doing) {
        synchronized (lock) {
            if (source == null || mode != Mode.DESTINATION) {
                showPrompt(); // the app was left in between: start again
                return;
            }
            EnumSet<Copier.Ask> set = yes.get(uid);
            if (set == null) {
                set = EnumSet.noneOf(Copier.Ask.class);
                yes.put(uid, set);
            }
            set.addAll(asks);
            exactCopyUid = null;
        }
        show(Stage.Scene.DESTINATION, "Tap that card again", doing, Kind.INFO);
    }

    /**
     * A card Card Copier didn't make, holding the source's playlist: written only once the person has looked at it
     * and said it's their copy. The safe answer is the main button.
     */
    private void askIsACopy(String uid, String name, boolean rewrite, Compare.Result cmp) {
        String what = rewrite ? "Its link already matches your Yoto card's exactly."
                : "It has " + name + " on it, but not the same link as your Yoto card: " + codeWords(cmp) + ".";
        String then = rewrite ? "write the link into it again and check every byte."
                : "update it to the link on your Yoto card. What's on it is saved first, so it can be put back.";
        sheet(new Sheet(this, Ui.AMBER, Stage.Badge.SHIELD, "Is this card your copy?", what + " Card Copier didn't "
                + "make it.\n\nLook at the card. Yoto's own cards, including Make Your Own cards, have the Yoto logo or "
                + "artwork, and Card Copier must never write to those.\n\nIf it's your copy, Card Copier will " + then)
                .button("It's a Yoto card: protect it", Sheet.Style.FILLED, () -> protectDestination(uid))
                .button(rewrite ? "It's my copy: rewrite it" : "It's my copy: update it", Sheet.Style.TONAL,
                        () -> allow(uid, rewrite ? EnumSet.of(Copier.Ask.REWRITE, Copier.Ask.IS_A_COPY)
                                : EnumSet.of(Copier.Ask.IS_A_COPY, Copier.Ask.OVERWRITE),
                                rewrite ? "to rewrite it." : "to update it."))
                .button("Cancel", Sheet.Style.PLAIN, this::cancelled)
                .onCancel(this::cancelled));
    }

    /** "Rewrite it anyway…" under "Already an exact copy". */
    private void confirmRewrite() {
        String uid;
        String name;
        synchronized (lock) {
            uid = exactCopyUid;
            if (uid == null || source == null || mode != Mode.DESTINATION) {
                return;
            }
            name = nameOf(source.id);
        }
        if (!cards.isOurs(uid)) {
            askIsACopy(uid, name, true, null);
            return;
        }
        sheet(new Sheet(this, Ui.AMBER, Stage.Badge.QUESTION, "Rewrite this copy?", "Card Copier will wipe it like a new "
                + "card, write the advanced value and the link from your Yoto card again, then read it all back to "
                + "check it.\n\nThe card already "
                + "matches your Yoto card, so this probably won't change how it plays. If it still won't play "
                + "afterwards, the problem isn't what's written on the card.")
                .button("Rewrite it", Sheet.Style.FILLED,
                        () -> allow(uid, EnumSet.of(Copier.Ask.REWRITE), "to rewrite it."))
                .button("Cancel", Sheet.Style.TONAL, null));
    }

    /** "It's a Yoto card: protect it", answered in the copy flow. */
    private void protectDestination(String uid) {
        protect(uid);
        synchronized (lock) {
            yes.remove(uid);
            exactCopyUid = null;
        }
        log(Kind.INFO, "Protected a card");
        show(Stage.Scene.SAFE, "Protected", "Card Copier will never write to that card. Tap a DESTINATION card.",
                Kind.GOOD);
    }

    private void cancelled() {
        synchronized (lock) {
            if (source == null || mode != Mode.DESTINATION) {
                showPrompt();
                return;
            }
        }
        show(Stage.Scene.DESTINATION, "Cancelled", "Nothing was written. Tap a DESTINATION card.", Kind.INFO);
    }

    // ------------------------------------------------------------------ comparing, in words

    /** "Already an exact copy": what was compared. */
    private static String sameLinkWords(Compare.Result c) {
        String link = "Its link matches your Yoto card's exactly: " + (c != null && c.linkChars > 0 ? "all "
                + c.linkChars + " characters" : "every character") + ", including the code after the \"?\".";
        if (c == null) {
            return link;
        }
        if (c.writableSame()) {
            return link + " So does everything else a phone can write.";
        }
        return link + " Not everything else matches: " + otherDifferences(c) + ".";
    }

    /** How a different link for the same playlist differs. */
    private static String codeWords(Compare.Result c) {
        if (c != null && c.link == Compare.Link.NEW_CODE) {
            return "the code after the \"?\" is different (" + (c.codeDiffs == c.codeChars ? "all " + c.codeChars
                    : c.codeDiffs + " of its " + c.codeChars) + " characters)";
        }
        if (c != null && c.link == Compare.Link.SAME_TEXT) {
            return "it reads the same, but it's stored with different bytes";
        }
        return "the link is different";
    }

    /** What differs apart from the link, as a list in words. */
    private static String otherDifferences(Compare.Result c) {
        List<String> d = new ArrayList<>();
        if (c.areaDiffs > 0) {
            d.add(c.areaDiffs == 1 ? "1 byte in the data area" : c.areaDiffs + " bytes in the data area");
        }
        if (!c.setupSame) {
            d.add("the setup (advanced value)");
        }
        if (!c.locksSame) {
            d.add("the lock bits");
        }
        if (Boolean.FALSE.equals(c.configSame)) {
            d.add("the password settings");
        }
        return d.isEmpty() ? "nothing else" : TextUtils.join(", ", d);
    }

    /** Check mode: the verdict on two cards, shown under the card's name. */
    private static String compareVerdict(Compare.Result c) {
        switch (c.link) {
            case SAME:
                if (c.identical()) {
                    return "Identical to the card before, byte for byte. Only the serial numbers differ, and those "
                            + "are set at the factory.";
                }
                if (c.writableSame()) {
                    return "Identical to the card before in every byte a phone can write, but it's a different kind "
                            + "of chip.";
                }
                return "Same link as the card before, every character. Different: " + otherDifferences(c) + ".";
            case SAME_TEXT:
                return "Same link as the card before, but stored with different bytes on the chip.";
            case NEW_CODE:
                return "Same playlist as the card before, but a different link: " + codeWords(c) + ".";
            case DIFFERENT:
                return "A different link from the card before.";
            case ONLY_ONE:
                return "Different from the card before: only one of them has a link.";
            default:
                return c.writableSame() ? "Neither this nor the card before has a link, and they match byte for byte."
                        : "Neither this nor the card before has a link.";
        }
    }

    /** Check mode: the comparison rows, above the card's own details. */
    private static void compareRows(List<String[]> rows, Compare.Result c, String with) {
        rows.add(new String[]{null, "Compared with the card before" + (with != null ? " (" + with + ")" : "")});
        String link;
        switch (c.link) {
            case SAME:
                link = "Identical: all " + c.linkChars + " characters, including the code after the \"?\" ✓";
                break;
            case SAME_TEXT:
                link = "Reads the same, but stored with different bytes";
                break;
            case NEW_CODE:
                link = "Same playlist, different code after the \"?\" (" + (c.codeDiffs == c.codeChars ? "all "
                        + c.codeChars : c.codeDiffs + " of " + c.codeChars) + " characters differ)";
                break;
            case DIFFERENT:
                link = "Different links";
                break;
            case ONLY_ONE:
                link = "Only one of them has a link";
                break;
            default:
                link = "Neither has a link";
                break;
        }
        rows.add(new String[]{"Link", link});
        rows.add(new String[]{"Data area, byte for byte", c.areaDiffs == 0 ? "Identical: all " + c.areaBytes
                + " bytes ✓" : c.areaDiffs + " of " + c.areaBytes + " bytes differ"});
        rows.add(new String[]{"Setup (advanced value)", c.setupSame ? "Identical ✓" : "Different"});
        rows.add(new String[]{"Lock bits", c.locksSame ? "Identical ✓" : "Different"});
        rows.add(new String[]{"Password settings", c.configSame == null ? "Not available on both"
                : c.configSame ? "Identical ✓" : "Different"});
        rows.add(new String[]{"Kind of chip", c.kindSame == null ? "Couldn't tell" : c.kindSame ? "Same ✓"
                : "Different"});
        rows.add(new String[]{"Serial number", "Different, as on every card: it's set at the factory and no app can "
                + "copy it"});
        rows.add(new String[]{null, "This card"});
    }

    /** Leaving Check mode or the app: forget the last card read (its snapshot holds its link). */
    private void forgetComparison() {
        prevSnap = null;
        prevName = null;
        lastCompare = null;
        lastCompareWith = null;
    }

    private void onCheck(TagIo io) throws IOException {
        String uid = CardLogic.hex(io.uid());
        lastCheckedUid = uid;
        lastCheckedIsUnknownYoto = false;
        lastReport = null;
        if (uid.equals(restoreArmedUid)) {
            restoreArmedUid = null;
            runOnUiThread(() -> setDetails(null, Collections.emptyList(), false)); // about to be out of date
            putBack(io, uid);
            return;
        }
        Copier.Report rep = Copier.inspect(Copier.readOnly(io), source); // no write command at all
        lastReport = rep;
        boolean isProtected = protectedCards().contains(uid);
        boolean made = madeCards().contains(uid);
        boolean plain = plainCards().contains(uid);
        lastCheckedIsUnknownYoto = rep.yoto && !made && !plain && !isProtected;

        String headline;
        switch (rep.content) {
            case MESSAGE:
                headline = rep.id != null ? nameOf(rep.id) : rep.link != null ? "Another kind of link" : "Other data";
                break;
            case DAMAGED:
                headline = rep.yoto ? "Unreadable Yoto link" : "Damaged data";
                break;
            default:
                headline = "Blank card";
                break;
        }
        Stage.Scene scene;
        String body;
        if (isProtected) {
            scene = Stage.Scene.SAFE;
            body = "Protected: Card Copier will never write to it.";
        } else if (lastCheckedIsUnknownYoto) {
            scene = Stage.Scene.SAFE;
            body = "It has a Yoto link Card Copier didn't make, so Card Copier treats it as a Yoto card. If it's a "
                    + "plain card you copied with NFC Tools, press \"It's a plain card\".";
        } else if (Boolean.TRUE.equals(rep.matchesSource) && !rep.isSource) {
            scene = Stage.Scene.GOOD;
            body = "A copy of your source card.";
        } else if (rep.content == CardLogic.Content.EMPTY || rep.content == CardLogic.Content.NOTHING) {
            scene = Stage.Scene.CHECKED;
            body = "Ready to copy onto.";
        } else {
            scene = Stage.Scene.CHECKED;
            body = made ? "A copy Card Copier made." : "Details below.";
        }

        // Compare it with the card checked just before, byte for byte.
        Compare.Snapshot before = prevSnap;
        String beforeName = prevName;
        Compare.Result cmp = before != null && !Arrays.equals(before.uid, rep.snap.uid)
                ? Compare.of(before, rep.snap) : null;
        prevSnap = rep.snap;
        prevName = headline;
        lastCompare = cmp;
        lastCompareWith = cmp != null ? beforeName : null;
        if (cmp != null) {
            body = compareVerdict(cmp) + "\n" + body;
            String which = headline.equals(beforeName) ? "two " + headline + " cards" : beforeName + " with " + headline;
            log(Kind.INFO, "Compared " + which + ": " + (cmp.identical() ? "identical"
                    : cmp.link == Compare.Link.NEW_CODE ? "same playlist, different code after the ?"
                    : cmp.link == Compare.Link.SAME ? "same link, other bytes differ" : "different"));
        } else if (before != null) {
            body = "Same card as before. " + body;
        } else {
            body = body + " Tap another card to compare them.";
        }

        List<String[]> rows = detailRows(uid, rep, source, cmp, lastCompareWith);
        runOnUiThread(() -> setDetails(uid, rows, true));
        show(scene, headline, body, Kind.INFO);
    }

    /** Check mode's details for a card, with its lists as they are now, after how it compares (if it does). */
    private List<String[]> detailRows(String uid, Copier.Report rep, Copier.Source src, Compare.Result cmp,
                                      String with) {
        List<String[]> rows = new ArrayList<>();
        if (cmp != null) {
            compareRows(rows, cmp, with);
        }
        String onIt;
        switch (rep.content) {
            case MESSAGE:
                onIt = rep.id != null ? nameOf(rep.id) + " (Yoto link " + rep.id + ")"
                        : rep.link != null ? "A link that isn't a Yoto playlist" : "Other data";
                break;
            case EMPTY:
                onIt = "Nothing: ready to copy onto";
                break;
            case DAMAGED:
                onIt = rep.yoto ? "A Yoto link Card Copier can't read cleanly" : "Damaged data (an interrupted copy?)";
                break;
            default:
                onIt = "Nothing";
                break;
        }
        rows.add(new String[]{"On it", onIt});
        String srcName = src != null ? nameOf(src.id) : "your source";
        if (rep.isSource) {
            rows.add(new String[]{"Source", "This is your source card"});
        } else if (rep.matchesSource != null) {
            rows.add(new String[]{"Your source", rep.matchesSource ? "Matches " + srcName + " ✓"
                    : "Different from " + srcName});
        }
        String type;
        if (rep.chip == null) {
            type = "Unknown kind";
        } else if (rep.chip.fit == CardLogic.Fit.GOOD) {
            type = rep.chip.name + " · the right kind";
        } else if (rep.chip.fit == CardLogic.Fit.BAD) {
            type = rep.chip.name + " · Yoto copy guides say these don't play";
        } else {
            type = rep.chip.name + " · not the kind Yoto uses; may not play";
        }
        rows.add(new String[]{"Card", type});
        boolean isProtected = protectedCards().contains(uid);
        rows.add(new String[]{"Protected", isProtected ? "Yes: Card Copier never writes to it" : "No"});
        if (rep.locked) {
            rows.add(new String[]{"Locked", "Yes: read-only, like a shop-bought Yoto card"});
        }
        if (Boolean.TRUE.equals(rep.password)) {
            rows.add(new String[]{"Password", "Yes"});
        }
        switch (rep.setup) {
            case BLANK:
                rows.add(new String[]{"Setup", "Not done yet (a new card)"});
                break;
            case OK:
                rows.add(new String[]{"Setup", "Done ✓"});
                break;
            case READ_ONLY:
                rows.add(new String[]{"Setup", "Read-only"});
                break;
            default:
                rows.add(new String[]{"Setup", "Wrong value (can't be fixed)"});
                break;
        }
        if (madeCards().contains(uid)) {
            rows.add(new String[]{"Made by", "Card Copier"});
        } else if (plainCards().contains(uid)) {
            rows.add(new String[]{"Marked", "A plain card Card Copier may reuse"});
        }
        String backupLabel = prefs.getString("backup_label." + uid, null);
        if (backupLabel != null) {
            long when = prefs.getLong("backup_time." + uid, 0);
            rows.add(new String[]{"Saved", "Card Copier replaced " + backupLabel + " on "
                    + DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(new Date(when))
                    + ". You can put it back."});
        }
        return rows;
    }

    /** After the checked card is protected or marked: redo its flags and details from what was read. */
    private void refreshChecked() {
        String uid;
        Copier.Report rep;
        Copier.Source src;
        Compare.Result cmp;
        String with;
        synchronized (lock) {
            uid = lastCheckedUid;
            rep = lastReport;
            src = source;
            cmp = lastCompare;
            with = lastCompareWith;
            if (uid == null || rep == null) {
                return;
            }
            lastCheckedIsUnknownYoto = rep.yoto && !cards.isOurs(uid) && !cards.isProtected(uid);
        }
        List<String[]> rows = detailRows(uid, rep, src, cmp, with);
        runOnUiThread(() -> setDetails(uid, rows, false));
    }

    private void putBack(TagIo io, String uid) throws IOException {
        String hex = prefs.getString("backup." + uid, null);
        String label = prefs.getString("backup_label." + uid, "the old contents");
        if (hex == null) {
            show(Stage.Scene.PROBLEM, "Nothing saved for this card", "Card Copier only keeps what it replaced.",
                    Kind.BAD);
            return;
        }
        Copier.RestoreOutcome o = Copier.restore(io, CardLogic.unhex(hex), cards);
        switch (o) {
            case RESTORED:
                deleteBackup(uid);
                log(Kind.GOOD, "Put back " + label);
                show(Stage.Scene.GOOD, "Put back", label + " is back on this card.", Kind.GOOD);
                break;
            case PROTECTED:
                show(Stage.Scene.REFUSED, "Protected card", "Card Copier won't write to it.", Kind.BAD);
                break;
            case LOCKED:
                show(Stage.Scene.CANT_USE, "Can't write this card", "It's locked, or not set up.", Kind.BAD);
                break;
            default:
                show(Stage.Scene.PROBLEM, "That didn't check out", "Tap the card again in Check mode and retry.",
                        Kind.BAD);
                break;
        }
    }

    // ================================================================== words

    /** Title and explanation for a refusal or failure. */
    private static String[] why(Copier.Why why) {
        switch (why) {
            case PROTECTED:
                return new String[]{"Not written: protected card", "It's been used as a source, or you protected "
                        + "it, so Card Copier never writes to it. If it's really a copy (tapped as the source by "
                        + "mistake, say): Check a card, tap it, then Stop protecting."};
            case YOTO_CARD:
                return new String[]{"Not written: Yoto card", "It has a Yoto link on it and Card Copier didn't make "
                        + "it."};
            case UNKNOWN_CARD:
                return new String[]{"Unknown kind of card", "Card Copier won't risk setting it up. Use MIFARE "
                        + "Ultralight EV1 48-byte cards."};
            case LOCKED:
                return new String[]{"This card is locked", "It's read-only, so it can't be written. Use a different "
                        + "card."};
            case READ_ONLY:
                return new String[]{"This card is read-only", "It's been made read-only, so it can't be written. Use "
                        + "a different card."};
            case BAD_SETUP:
                return new String[]{"Card set up wrongly", "Its write-once setup area has the wrong value in it. Use "
                        + "a different card."};
            case BIG_CARD:
                return new String[]{"128-byte card", "Yoto copy guides say these don't play without a workaround, so "
                        + "it was left untouched. Use 48-byte MIFARE Ultralight EV1 cards."};
            case PASSWORD:
                return new String[]{"Password-protected card", "It can't be written."};
            case NO_ROOM:
                return new String[]{"Link doesn't fit", "The playlist link doesn't fit on this card."};
            case SETUP_FAILED:
                return new String[]{"Couldn't set up the card", "Tap it again. If it keeps failing, use a different "
                        + "card."};
            case CHECK_FAILED:
                return new String[]{"Copy didn't check out", "Tap the card again to retry."};
            default:
                return new String[]{"Not copied", ""};
        }
    }

    private String nameOf(String id) {
        String n = prefs.getString("name." + id, null);
        return n != null ? n : "playlist " + id;
    }

    /** The letter drawn on the source card. */
    private static String initial(String name) {
        if (name == null || name.isEmpty() || name.startsWith("playlist ")) {
            return "♪";
        }
        return name.substring(0, name.offsetByCodePoints(0, 1)).toUpperCase();
    }

    /** What some saved card contents held, in words (compared with the source being copied, if there is one). */
    private String describe(byte[] area) {
        CardLogic.Found f = CardLogic.findNdef(area);
        if (f.content == CardLogic.Content.MESSAGE) {
            String id = CardLogic.yotoId(CardLogic.uriOf(f.message));
            Copier.Source src = source;
            if (id != null && src != null && id.equals(src.id)) {
                return Arrays.equals(f.message, src.message) ? nameOf(id) + " with leftover bytes"
                        : "an older " + nameOf(id) + " link";
            }
            return id != null ? nameOf(id) : "other data";
        }
        return "old data";
    }

    // ================================================================== saved state

    private Set<String> protectedCards() {
        return new HashSet<>(prefs.getStringSet("protected", Collections.emptySet()));
    }

    private void protect(String uid) {
        Set<String> s = protectedCards();
        Set<String> plain = plainCards();
        boolean wasPlain = plain.remove(uid); // protecting undoes "it's a plain card"
        if (s.add(uid) || wasPlain) {
            prefs.edit().putStringSet("protected", s).putStringSet("plain", plain).commit();
        }
    }

    private void unprotect(String uid) {
        Set<String> s = protectedCards();
        if (s.remove(uid)) {
            prefs.edit().putStringSet("protected", s).commit();
        }
    }

    /** Cards the person said are plain cards (not Yoto's), so Card Copier may write to them. */
    private Set<String> plainCards() {
        return new HashSet<>(prefs.getStringSet("plain", Collections.emptySet()));
    }

    private void markPlain(String uid) {
        Set<String> s = plainCards();
        if (s.add(uid)) {
            prefs.edit().putStringSet("plain", s).commit();
        }
    }

    private Set<String> madeCards() {
        return new HashSet<>(prefs.getStringSet("made", Collections.emptySet()));
    }

    private void markMade(String uid) {
        Set<String> s = madeCards();
        if (s.add(uid)) {
            prefs.edit().putStringSet("made", s).commit();
        }
    }

    private void saveBackup(String uid, byte[] previous, String label) {
        Set<String> index = new HashSet<>(prefs.getStringSet("backups", Collections.emptySet()));
        index.add(uid);
        SharedPreferences.Editor e = prefs.edit()
                .putString("backup." + uid, CardLogic.hex(previous))
                .putString("backup_label." + uid, label)
                .putLong("backup_time." + uid, System.currentTimeMillis());
        while (index.size() > 50) { // keep the 50 most recent
            String oldest = null;
            long oldestTime = Long.MAX_VALUE;
            for (String u : index) {
                long t = u.equals(uid) ? Long.MAX_VALUE : prefs.getLong("backup_time." + u, 0);
                if (t < oldestTime) {
                    oldestTime = t;
                    oldest = u;
                }
            }
            if (oldest == null) {
                break;
            }
            index.remove(oldest);
            e.remove("backup." + oldest).remove("backup_label." + oldest).remove("backup_time." + oldest);
        }
        e.putStringSet("backups", index).commit();
    }

    private void deleteBackup(String uid) {
        Set<String> index = new HashSet<>(prefs.getStringSet("backups", Collections.emptySet()));
        index.remove(uid);
        prefs.edit().remove("backup." + uid).remove("backup_label." + uid).remove("backup_time." + uid)
                .putStringSet("backups", index).commit();
    }

    // ================================================================== screen state

    /** The prompt for the current mode. */
    private void showPrompt() {
        synchronized (lock) {
            if (mode == Mode.CHECK) {
                show(Stage.Scene.CHECK, "Check a card", "Tap any card to see what's on it. Nothing gets written.",
                        Kind.INFO);
            } else if (mode == Mode.DESTINATION && source != null) {
                show(Stage.Scene.DESTINATION, "Tap the destination card", "A blank card, or a copy you want to "
                        + "change.", Kind.INFO);
            } else {
                mode = Mode.SOURCE;
                show(Stage.Scene.SOURCE, "Tap the source card", "Your Yoto card, linked to the playlist in the Yoto "
                        + "app. Card Copier only reads it.", Kind.INFO);
            }
        }
    }

    private int show(Stage.Scene scene, String title, String body, Kind kind) {
        return show(scene, title, body, kind, null);
    }

    /** Updates the whole screen. {@code pair}: whether the source card is drawn (null: when there is one). */
    private int show(Stage.Scene scene, String title, String body, Kind kind, Boolean pair) {
        int mine = seq.incrementAndGet();
        runOnUiThread(() -> {
            boolean pairNow;
            String letter;
            synchronized (lock) {
                pairNow = pair != null ? pair : mode == Mode.DESTINATION && source != null;
                letter = source != null ? initial(nameOf(source.id)) : null;
            }
            stage.setPair(pairNow, letter);
            stage.setScene(scene);
            Ui.swapText(titleView, title);
            Ui.swapText(bodyView, body);
            if (kind == Kind.GOOD) {
                chime.ok();
                Ui.haptic(stage, true);
            } else if (kind == Kind.BAD) {
                chime.no();
                Ui.haptic(stage, false);
            }
            updateChrome();
        });
        return mine;
    }

    /** Runs {@code r} after a delay, unless the screen has changed since {@code mine}. */
    private void later(int mine, long ms, Runnable r) {
        stage.postDelayed(() -> {
            if (seq.get() == mine) {
                r.run();
            }
        }, ms);
    }

    private void updateChrome() {
        Copier.Source src;
        Mode m;
        String checked;
        boolean unknownYoto;
        boolean exactCopy;
        synchronized (lock) {
            src = source;
            m = mode;
            checked = lastCheckedUid;
            unknownYoto = lastCheckedIsUnknownYoto;
            exactCopy = exactCopyUid != null;
        }
        int accent = m == Mode.CHECK ? Ui.LILAC : m == Mode.DESTINATION ? Ui.TEAL : Ui.BLUE;
        steps.setState(m == Mode.DESTINATION ? 2 : 1, m == Mode.CHECK ? "Check mode · nothing is written" : null,
                accent);
        if (src != null) {
            sourceChipText.setText(nameOf(src.id));
        }
        Ui.reveal(sourceChip, src != null && m != Mode.CHECK);
        checkButton.setText(m == Mode.CHECK ? "Done checking" : "Check a card");
        copyButton.setText(m == Mode.DESTINATION ? "Start over" : "Copy a card");

        boolean inCheck = m == Mode.CHECK && checked != null;
        boolean isProtected = checked != null && protectedCards().contains(checked);
        Ui.reveal(nameButton, src != null && m != Mode.CHECK && prefs.getString("name." + src.id, null) == null);
        Ui.reveal(protectButton, inCheck && !isProtected);
        Ui.reveal(plainButton, inCheck && !isProtected && unknownYoto);
        Ui.reveal(unprotectButton, inCheck && isProtected);
        Ui.reveal(putBackButton, inCheck && prefs.getString("backup." + checked, null) != null);
        Ui.reveal(rewriteButton, m == Mode.DESTINATION && src != null && exactCopy);
        Ui.reveal(nfcButton, nfcOff);
        Ui.reveal(details, inCheck && checked.equals(detailsFor));
    }

    private void setNfcPill(int color, String label, boolean pulse) {
        if (nfcPulse != null) {
            nfcPulse.cancel();
            nfcPulse = null;
        }
        nfcDot.setColor(color);
        nfcDot.setAlpha(255);
        nfcPill.setText(label);
        if (pulse && Ui.animationsOn()) {
            nfcPulse = ValueAnimator.ofInt(255, 70);
            nfcPulse.setDuration(1100);
            nfcPulse.setInterpolator(Ui.EASE);
            nfcPulse.setRepeatMode(ValueAnimator.REVERSE);
            nfcPulse.setRepeatCount(ValueAnimator.INFINITE);
            nfcPulse.addUpdateListener(a -> {
                nfcDot.setAlpha((int) a.getAnimatedValue());
                nfcPill.invalidate();
            });
            nfcPulse.start();
        }
    }

    private void log(Kind kind, String line) {
        String t = DateFormat.getTimeInstance(DateFormat.SHORT).format(new Date());
        runOnUiThread(() -> addRecent(kind, line, t));
    }

    private void addRecent(Kind kind, String line, String time) {
        recentEmpty.setVisibility(View.GONE);
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, Ui.dpi(this, 7), 0, Ui.dpi(this, 7));
        View dot = new View(this);
        int color = kind == Kind.GOOD ? Ui.GREEN : kind == Kind.BAD ? Ui.RED : Ui.BLUE;
        dot.setBackground(Ui.shape(color, Ui.dp(this, 5), 0, 0));
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(Ui.dpi(this, 8), Ui.dpi(this, 8));
        dlp.rightMargin = Ui.dpi(this, 12);
        row.addView(dot, dlp);
        TextView text = text(line, 14.5f, Ui.TEXT_2, false);
        row.addView(text, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView when = text(time, 12.5f, Ui.TEXT_3, false);
        LinearLayout.LayoutParams wlp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        wlp.leftMargin = Ui.dpi(this, 10);
        row.addView(when, wlp);
        recentList.addView(row, 0);
        while (recentList.getChildCount() > 12) {
            recentList.removeViewAt(recentList.getChildCount() - 1);
        }
    }

    private void setDetails(String uid, List<String[]> rows, boolean animate) {
        detailsFor = uid;
        detailsRows.removeAllViews();
        int i = 0;
        for (String[] r : rows) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.VERTICAL);
            if (r[0] == null) { // a heading between groups of rows
                row.setPadding(0, Ui.dpi(this, i == 0 ? 6 : 16), 0, Ui.dpi(this, 2));
                TextView heading = text(r[1], 14.5f, Ui.LILAC, false);
                heading.setTypeface(Ui.medium());
                row.addView(heading);
                if (i > 0) {
                    View rule = new View(this);
                    rule.setBackgroundColor(Ui.STROKE);
                    LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, Ui.dpi(this, 1));
                    rlp.bottomMargin = Ui.dpi(this, 12);
                    row.addView(rule, 0, rlp);
                }
            } else {
                row.setPadding(0, Ui.dpi(this, 7), 0, Ui.dpi(this, 7));
                TextView label = text(r[0].toUpperCase(), 11.5f, Ui.TEXT_3, false);
                label.setLetterSpacing(0.08f);
                label.setTypeface(Ui.medium());
                row.addView(label);
                TextView value = text(r[1], 15.5f, Ui.TEXT, false);
                value.setLineSpacing(0, 1.1f);
                row.addView(value, wide(2));
            }
            detailsRows.addView(row);
            if (animate && Ui.animationsOn()) {
                row.setAlpha(0f);
                row.setTranslationY(Ui.dp(this, 8));
                row.animate().alpha(1f).translationY(0f).setStartDelay(60L + 40L * i).setDuration(300)
                        .setInterpolator(Ui.EASE_OUT).start();
            }
            i++;
        }
    }

    // ================================================================== buttons

    private void startCopy() {
        synchronized (lock) {
            source = null;
            mode = Mode.SOURCE;
            yes.clear();
            restoreArmedUid = null;
            exactCopyUid = null;
        }
        showPrompt();
    }

    private void toggleCheck() {
        synchronized (lock) {
            if (mode == Mode.CHECK) {
                mode = source != null ? Mode.DESTINATION : Mode.SOURCE;
            } else {
                mode = Mode.CHECK;
            }
            lastCheckedUid = null;
            lastCheckedIsUnknownYoto = false;
            lastReport = null;
            restoreArmedUid = null;
            exactCopyUid = null;
            forgetComparison();
        }
        showPrompt();
    }

    private String checkedUid() {
        synchronized (lock) {
            return lastCheckedUid;
        }
    }

    private void protectChecked() {
        String uid = checkedUid();
        if (uid == null) {
            return;
        }
        protect(uid);
        refreshChecked();
        log(Kind.INFO, "Protected a card");
        show(Stage.Scene.SAFE, "Protected", "Card Copier will never write to this card.", Kind.GOOD);
    }

    private void confirmPlain() {
        String uid = checkedUid();
        if (uid == null) {
            return;
        }
        sheet(new Sheet(this, Ui.BLUE, Stage.Badge.SHIELD, "Look at the card. Is it a Yoto card?",
                "Yoto's own cards, including your Make Your Own cards, have the Yoto logo or artwork on them. Card "
                        + "Copier must never write to those.\n\nOnly choose \"Plain card\" for a blank card you "
                        + "copied a playlist onto before, with NFC Tools. Card Copier will then copy onto it when you "
                        + "ask, saving what's on it first.")
                .button("It's a Yoto card: protect it", Sheet.Style.FILLED, this::protectChecked)
                .button("Plain card: Card Copier may reuse it", Sheet.Style.TONAL, () -> {
                    markPlain(uid);
                    refreshChecked();
                    log(Kind.INFO, "Marked a card as a plain card");
                    show(Stage.Scene.GOOD, "Marked as a plain card", "Card Copier can copy onto it now. Press Done "
                            + "checking, then copy as usual.", Kind.GOOD);
                })
                .button("Cancel", Sheet.Style.PLAIN, null));
    }

    private void confirmUnprotect() {
        String uid = checkedUid();
        if (uid == null) {
            return;
        }
        sheet(new Sheet(this, Ui.AMBER, Stage.Badge.BANG, "Stop protecting this card?", "Card Copier will then be "
                + "able to write to it, unless it has a Yoto link Card Copier didn't make.\n\nOnly do this for a "
                + "copy, never for your Yoto card.")
                .button("Keep protecting", Sheet.Style.FILLED, null)
                .button("Stop protecting", Sheet.Style.TONAL, () -> {
                    unprotect(uid);
                    refreshChecked();
                    log(Kind.INFO, "Stopped protecting a card");
                    show(Stage.Scene.NOTE, "No longer protected", "Card Copier can write to this card again.",
                            Kind.INFO);
                }));
    }

    private void confirmPutBack() {
        String uid = checkedUid();
        if (uid == null) {
            return;
        }
        String label = prefs.getString("backup_label." + uid, "the old contents");
        sheet(new Sheet(this, Ui.LILAC, Stage.Badge.INFO, "Put back " + label + "?", "This replaces what's on the "
                + "card now with what Card Copier saved before it wrote to it.")
                .button("Put it back", Sheet.Style.FILLED, () -> {
                    synchronized (lock) {
                        restoreArmedUid = uid;
                    }
                    show(Stage.Scene.CHECK, "Tap the card again", "to put " + label + " back.", Kind.INFO);
                })
                .button("Cancel", Sheet.Style.TONAL, null));
    }

    private void askName() {
        final Copier.Source src;
        synchronized (lock) {
            src = source;
        }
        if (src == null) {
            return;
        }
        EditText input = new EditText(this);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_WORDS);
        input.setSingleLine(true);
        input.setHint("e.g. Triangle");
        sheet(new Sheet(this, Ui.BLUE, Stage.Badge.NONE, "Name this playlist", "Playlist " + src.id + ". The name "
                + "is only kept in this app.")
                .input(input)
                .button("Save", Sheet.Style.FILLED, () -> {
                    String n = input.getText().toString().trim();
                    if (!n.isEmpty()) {
                        prefs.edit().putString("name." + src.id, n).apply();
                    }
                    showPrompt();
                })
                .button("Cancel", Sheet.Style.TONAL, null));
        input.requestFocus();
    }

    private void openNfcSettings() {
        backSoon = true;
        try {
            startActivity(new Intent(Build.VERSION.SDK_INT >= 29 ? Settings.Panel.ACTION_NFC
                    : Settings.ACTION_NFC_SETTINGS));
        } catch (ActivityNotFoundException e) {
            try {
                startActivity(new Intent(Settings.ACTION_WIRELESS_SETTINGS));
            } catch (ActivityNotFoundException ignored) {
                // nothing to open on this phone
            }
        }
    }

    private void sheet(Sheet s) {
        if (openSheet != null) {
            openSheet.dismissQuietly();
        }
        openSheet = s;
        s.show();
    }

    // ================================================================== updates of Card Copier itself

    @Override
    public void updatesChanged() {
        Release ready = updater.ready();
        Updater.Doing doing = updater.doing();
        boolean installing = doing == Updater.Doing.INSTALLING;
        if (installing) {
            updateBarTitle.setText("Installing version " + updater.about());
            updateBarText.setText("Card Copier closes when it's done. Then open it again.");
        } else if (ready != null) {
            updateBarTitle.setText("Version " + ready.versionName + " is ready");
            updateBarText.setText(updater.blocked() != null ? "Your phone blocked it. Tap for help."
                    : updater.installsItself() ? "It installs itself once you leave the app."
                    : "It only takes a few seconds.");
        }
        updateBarButton.setVisibility(installing ? View.GONE : View.VISIBLE);
        Ui.reveal(updateBar, installing || ready != null);

        Ui.swapText(updateStatus, updateWords());
        updateButton.setText(ready != null ? "Update now" : "Check for updates");
        updateButton.setEnabled(doing == Updater.Doing.NOTHING);
        updateButton.setAlpha(doing == Updater.Doing.NOTHING ? 1f : 0.5f);
        Ui.reveal(allowUpdatesButton, !updater.allowed());
        Ui.reveal(howToAllowButton, updater.blocked() != null);
        List<String> notes = updater.notes();
        updateNotes.setText("New in " + versionName() + "\n" + bullets(notes));
        Ui.reveal(updateNotes, !notes.isEmpty());

        if (updater.said() == Updater.Said.REFUSED && !refusalLogged) {
            refusalLogged = true;
            log(Kind.BAD, "Refused version " + updater.about() + " of Card Copier: see Updates");
        }
        updateOver();
        if (updater.takeBlocked()) {
            howToAllow();
        }
    }

    private String updateWords() {
        String version = "Version " + updater.about();
        switch (updater.doing()) {
            case CHECKING:
                return "Looking for a new version…";
            case DOWNLOADING:
                return "Getting version " + updater.about() + "…";
            case INSTALLING:
                return "Installing version " + updater.about() + ". Card Copier closes when it's done. Then open it "
                        + "again.";
            default:
                break;
        }
        switch (updater.said()) {
            case UP_TO_DATE:
                return "You have the newest version.";
            case NO_CONNECTION:
                return "Couldn't reach GitHub. Only updates need the internet: copying works without it.";
            case UNCLEAR:
                return "What GitHub sent couldn't be used, so nothing was installed. Try again later.";
            case REFUSED:
                return version + (updater.refusal() == Release.Refusal.WRONG_KEY
                        ? " was refused: it isn't signed with Card Copier's own key."
                        : " was refused: the file isn't what it says it is.") + " Nothing was installed.";
            case NOT_INSTALLED:
                return version + " didn't install: " + updater.problem() + ".";
            default:
                break;
        }
        if (updater.blocked() != null) {
            return "Your phone blocked version " + updater.ready().versionName + ". The version you have keeps working.";
        }
        if (updater.ready() != null) {
            return "Version " + updater.ready().versionName + " is ready." + (updater.installsItself()
                    ? " It installs itself once you leave the app." : "");
        }
        return "Card Copier looks for a new version when you open it" + (updater.installsItself()
                ? ", and installs it once you leave." : ".") + " Copying never needs the internet.";
    }

    private static String bullets(List<String> lines) {
        StringBuilder b = new StringBuilder();
        for (String line : lines) {
            b.append(b.length() == 0 ? "• " : "\n• ").append(line);
        }
        return b.toString();
    }

    private void updateNow() {
        if (updater.allowed()) {
            updater.installNow();
        } else {
            askToAllowUpdates(true);
        }
    }

    /** What's new in the version that's waiting. */
    private void showWaitingVersion() {
        Release ready = updater.ready();
        if (ready == null || updater.doing() != Updater.Doing.NOTHING) {
            return;
        }
        if (updater.blocked() != null) {
            howToAllow();
            return;
        }
        updateSheet = new Sheet(this, Ui.BLUE, Stage.Badge.DOWN, "New in version " + ready.versionName,
                ready.notes.isEmpty() ? "Small improvements." : bullets(ready.notes))
                .button("Update now", Sheet.Style.FILLED, this::updateNow)
                .button("Later", Sheet.Style.TONAL, null);
        sheet(updateSheet);
    }

    /** Android's one-time OK, explained first: its own screen only says "Install unknown apps". */
    private void askToAllowUpdates(boolean thenInstall) {
        String after = thenInstall ? "Then the new version goes in."
                : Build.VERSION.SDK_INT >= 31 ? "After that, new versions install themselves when you leave the app."
                : "After that, a new version takes one tap.";
        updateSheet = new Sheet(this, Ui.BLUE, Stage.Badge.DOWN, "Let Card Copier update itself?",
                "Android needs your OK once. On the next screen, turn on “Allow from this source”, then come back "
                        + "here.\n\n" + after + " Updates only come from Card Copier's own page on GitHub.")
                .button("Turn on updates", Sheet.Style.FILLED, () -> {
                    updater.introduced();
                    openAllowUpdates(thenInstall);
                })
                .button("Not now", Sheet.Style.TONAL, () -> updater.introduced())
                .onCancel(() -> updater.introduced());
        sheet(updateSheet);
    }

    private void openAllowUpdates(boolean thenInstall) {
        if (Build.VERSION.SDK_INT < 26) {
            return; // nothing to allow (Updater.allowed)
        }
        updater.goingToAllow(thenInstall);
        backSoon = true;
        try {
            startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:" + getPackageName())));
        } catch (ActivityNotFoundException e) {
            backSoon = false;
            updater.backFromAllowing(); // this phone has no such screen
        }
    }

    // ---- when the phone blocks a new version

    private static final String GOOGLES_STEPS = "https://support.google.com/android/answer/17588095";

    /**
     * The phone blocked a new version. Android does that to apps whose developer isn't registered with Google, and has
     * one setting that allows them. Only a person can change it, so this says how and opens the right screen. Android
     * also says there's a problem with the app file, whatever the reason was, so this says there isn't.
     */
    private void howToAllow() {
        boolean sure = updater.blocked() == Updater.Block.DEVELOPER;
        boolean on = developerOptionsOn();
        String allow = "In Developer options, turn on “Allow apps from unverified developers” and follow the steps. "
                + "Android makes you wait 24 hours.";
        String update = "Then come back here and tap Update now. Android still warns you: tap Install anyway or Update "
                + "anyway.";
        updateSheet = new Sheet(this, Ui.AMBER, Stage.Badge.BANG,
                sure ? "Android blocked the update" : "Your phone blocked the update",
                sure ? "Card Copier isn't registered with Google, and Android now blocks apps that aren't. Nothing is "
                        + "wrong with the file, and the version you have keeps working. One phone setting lets new ones "
                        + "in:"
                        : "Did the message say the developer isn't verified? Then one phone setting lets it in:");
        if (on) {
            updateSheet.steps(allow, update);
        } else {
            updateSheet.steps("In About phone, tap Build number 7 times. On a Samsung it's under Software information.",
                    allow, update);
        }
        if (!sure) {
            updateSheet.note("If it gave another reason, leave it: the version you have keeps working.");
        }
        updateSheet.note("The setting is for every app, so only do that for ones you trust.")
                .button(on ? "Open Developer options" : "Open About phone", Sheet.Style.FILLED, () -> {
                    moreSteps = !on;
                    openPhoneSettings(on ? Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS
                            : Settings.ACTION_DEVICE_INFO_SETTINGS);
                })
                .button("See Google's own steps", Sheet.Style.TONAL, () -> {
                    try {
                        startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(GOOGLES_STEPS)));
                    } catch (ActivityNotFoundException ignored) {
                        // no browser on this phone
                    }
                })
                .button("Not now", Sheet.Style.PLAIN, null);
        sheet(updateSheet);
    }

    private boolean developerOptionsOn() {
        return Settings.Global.getInt(getContentResolver(), Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 0) == 1;
    }

    private void openPhoneSettings(String screen) {
        backSoon = true;
        for (String s : new String[]{screen, Settings.ACTION_SETTINGS}) {
            try {
                startActivity(new Intent(s));
                return;
            } catch (ActivityNotFoundException | SecurityException e) {
                // this phone has no such screen: open its settings instead
            }
        }
        backSoon = false;
    }

    @Override
    public void askAndroid(Intent question) {
        backSoon = true;
        try {
            startActivity(question);
        } catch (ActivityNotFoundException | SecurityException e) {
            backSoon = false;
            updater.inFront(); // gives up by itself after a moment
        }
    }

    // ================================================================== building the screen

    private void setUpWindow() {
        Window w = getWindow();
        w.setBackgroundDrawable(new ColorDrawable(Ui.BG));
        if (Build.VERSION.SDK_INT >= 30) {
            w.setDecorFitsSystemWindows(false);
        } else {
            w.getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
        }
        w.setStatusBarColor(Color.TRANSPARENT);
        w.setNavigationBarColor(Color.TRANSPARENT);
        if (Build.VERSION.SDK_INT >= 29) {
            w.setNavigationBarContrastEnforced(false);
        }
    }

    private TextView text(String s, float sp, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTextColor(color);
        if (bold) {
            t.setTypeface(Ui.bold());
        }
        return t;
    }

    private LinearLayout.LayoutParams wide(int topDp) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = Ui.dpi(this, topDp);
        return lp;
    }

    private Button pillButton(String label, int fill, int stroke, int textColor) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16.5f);
        b.setTypeface(Ui.medium());
        b.setTextColor(textColor);
        b.setBackground(Ui.pill(this, fill, stroke, textColor == Ui.BG ? 0x33000000 : 0x22FFFFFF));
        b.setPadding(Ui.dpi(this, 18), Ui.dpi(this, 12), Ui.dpi(this, 18), Ui.dpi(this, 12));
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setMinHeight(Ui.dpi(this, 54));
        b.setMinimumHeight(Ui.dpi(this, 54));
        Ui.pressable(b);
        return b;
    }

    private Button actionButton(String label, int color, View.OnClickListener onClick) {
        Button b = pillButton(label, Ui.alpha(color, 0.12f), Ui.alpha(color, 0.45f), Ui.TEXT);
        b.setOnClickListener(onClick);
        b.setVisibility(View.GONE);
        return b;
    }

    private void buildUi() {
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Ui.BG);

        ScrollView scroll = new ScrollView(this);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);
        scroll.setClipToPadding(false);
        root.addView(scroll, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setLayoutTransition(quietTransition(true));
        scroll.addView(col);

        // ---- top bar
        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout titles = new LinearLayout(this);
        titles.setOrientation(LinearLayout.VERTICAL);
        titles.addView(text("Card Copier", 24, Ui.TEXT, true));
        titles.addView(text("Copies your Yoto cards, safely", 13.5f, Ui.TEXT_3, false));
        top.addView(titles, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        nfcPill = text("NFC", 13, Ui.TEXT_2, false);
        nfcPill.setTypeface(Ui.medium());
        nfcDot = new Ui.Glyph(this, Ui.GlyphKind.DOT, Ui.SLATE, 14);
        nfcPill.setCompoundDrawablesRelative(nfcDot, null, null, null);
        nfcPill.setCompoundDrawablePadding(Ui.dpi(this, 5));
        nfcPill.setBackground(Ui.shape(Ui.SURFACE_HI, Ui.dp(this, 100), Ui.STROKE, Ui.dpi(this, 1)));
        nfcPill.setPadding(Ui.dpi(this, 9), Ui.dpi(this, 6), Ui.dpi(this, 13), Ui.dpi(this, 6));
        nfcPill.setGravity(Gravity.CENTER_VERTICAL);
        top.addView(nfcPill);
        col.addView(top, wide(0));
        col.addView(buildUpdateBar(), wide(16));

        // ---- the stage and the steps
        stage = new Stage(this);
        col.addView(stage, wide(4));
        steps = new StepBar(this);
        col.addView(steps, wide(2));

        // ---- what to do now (read out by TalkBack when it changes)
        LinearLayout status = new LinearLayout(this);
        status.setOrientation(LinearLayout.VERTICAL);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        titleView = text("", 25, Ui.TEXT, true);
        titleView.setGravity(Gravity.CENTER_HORIZONTAL);
        titleView.setLineSpacing(0, 1.05f);
        status.addView(titleView, wide(0));
        bodyView = text("", 16, Ui.TEXT_2, false);
        bodyView.setGravity(Gravity.CENTER_HORIZONTAL);
        bodyView.setLineSpacing(0, 1.22f);
        bodyView.setMinLines(2);
        int side = Ui.dpi(this, 6);
        bodyView.setPadding(side, 0, side, 0);
        status.addView(bodyView, wide(8));
        col.addView(status, wide(22));

        // ---- the source chip
        sourceChip = new LinearLayout(this);
        sourceChip.setOrientation(LinearLayout.HORIZONTAL);
        sourceChip.setGravity(Gravity.CENTER_VERTICAL);
        sourceChip.setBackground(Ui.shape(Ui.SURFACE_HI, Ui.dp(this, 100), Ui.STROKE, Ui.dpi(this, 1)));
        sourceChip.setPadding(Ui.dpi(this, 14), Ui.dpi(this, 7), Ui.dpi(this, 7), Ui.dpi(this, 7));
        TextView chipLabel = text("SOURCE", 11, Ui.TEXT_3, false);
        chipLabel.setTypeface(Ui.medium());
        chipLabel.setLetterSpacing(0.1f);
        sourceChip.addView(chipLabel);
        sourceChipText = text("", 15, Ui.TEXT, false);
        sourceChipText.setTypeface(Ui.medium());
        sourceChipText.setSingleLine(true);
        sourceChipText.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams stl = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        stl.leftMargin = Ui.dpi(this, 8);
        stl.rightMargin = Ui.dpi(this, 10);
        sourceChip.addView(sourceChipText, stl);
        TextView chipProtected = text("PROTECTED", 10.5f, Ui.GREEN, false);
        chipProtected.setTypeface(Ui.medium());
        chipProtected.setLetterSpacing(0.08f);
        chipProtected.setCompoundDrawablesRelative(new Ui.Glyph(this, Ui.GlyphKind.LOCK, Ui.GREEN, 12), null, null,
                null);
        chipProtected.setCompoundDrawablePadding(Ui.dpi(this, 4));
        chipProtected.setBackground(Ui.shape(Ui.alpha(Ui.GREEN, 0.14f), Ui.dp(this, 100), 0, 0));
        chipProtected.setPadding(Ui.dpi(this, 8), Ui.dpi(this, 4), Ui.dpi(this, 10), Ui.dpi(this, 4));
        chipProtected.setGravity(Gravity.CENTER_VERTICAL);
        sourceChip.addView(chipProtected);
        sourceChip.setVisibility(View.GONE);
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        clp.topMargin = Ui.dpi(this, 16);
        clp.gravity = Gravity.CENTER_HORIZONTAL;
        col.addView(sourceChip, clp);

        // ---- actions that only make sense now
        LinearLayout actionBox = new LinearLayout(this);
        actionBox.setOrientation(LinearLayout.VERTICAL);
        actionBox.setLayoutTransition(quietTransition(false));
        nameButton = actionButton("Name this playlist", Ui.BLUE, v -> askName());
        protectButton = actionButton("Protect this card (never write to it)", Ui.BLUE, v -> protectChecked());
        plainButton = actionButton("It's a plain card, not a Yoto card…", Ui.SLATE, v -> confirmPlain());
        unprotectButton = actionButton("Stop protecting this card…", Ui.AMBER, v -> confirmUnprotect());
        putBackButton = actionButton("Put back what was on it…", Ui.LILAC, v -> confirmPutBack());
        rewriteButton = actionButton("Rewrite it anyway…", Ui.AMBER, v -> confirmRewrite());
        nfcButton = actionButton("Turn on NFC", Ui.AMBER, v -> openNfcSettings());
        for (Button b : new Button[]{nameButton, protectButton, plainButton, unprotectButton, putBackButton,
                rewriteButton, nfcButton}) {
            actionBox.addView(b, wide(10));
        }
        col.addView(actionBox, wide(8));

        // ---- check mode: what's on the card
        details = new LinearLayout(this);
        details.setOrientation(LinearLayout.VERTICAL);
        details.setBackground(Ui.panel(this));
        int pp = Ui.dpi(this, 18);
        details.setPadding(pp, Ui.dpi(this, 14), pp, Ui.dpi(this, 10));
        details.addView(text("Card details", 16, Ui.TEXT, true));
        detailsRows = new LinearLayout(this);
        detailsRows.setOrientation(LinearLayout.VERTICAL);
        details.addView(detailsRows, wide(4));
        details.setVisibility(View.GONE);
        col.addView(details, wide(18));

        // ---- recent
        LinearLayout recent = new LinearLayout(this);
        recent.setOrientation(LinearLayout.VERTICAL);
        recent.setBackground(Ui.panel(this));
        recent.setPadding(pp, Ui.dpi(this, 14), pp, Ui.dpi(this, 10));
        recent.addView(text("Recent", 16, Ui.TEXT, true));
        recentList = new LinearLayout(this);
        recentList.setOrientation(LinearLayout.VERTICAL);
        recentList.setLayoutTransition(new LayoutTransition());
        recent.addView(recentList, wide(6));
        recentEmpty = text("Nothing yet. Copies and refusals show up here.", 14, Ui.TEXT_3, false);
        recentEmpty.setPadding(0, 0, 0, Ui.dpi(this, 6));
        recent.addView(recentEmpty, wide(0));
        col.addView(recent, wide(18));

        // ---- how the cards stay safe (folds open)
        col.addView(buildSafety(), wide(12));

        // ---- updates of the app itself
        col.addView(buildUpdates(), wide(12));

        // ---- the two main buttons, always in reach at the bottom
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{Ui.alpha(Ui.BG, 0f), Ui.alpha(Ui.BG, 0.94f), Ui.BG}));
        copyButton = pillButton("Copy a card", Ui.BLUE, 0, Ui.BG);
        copyButton.setOnClickListener(v -> startCopy());
        checkButton = pillButton("Check a card", Ui.SURFACE_HI, Ui.STROKE, Ui.TEXT);
        checkButton.setOnClickListener(v -> toggleCheck());
        LinearLayout.LayoutParams b1 = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        b1.rightMargin = Ui.dpi(this, 6);
        LinearLayout.LayoutParams b2 = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        b2.leftMargin = Ui.dpi(this, 6);
        bar.addView(copyButton, b1);
        bar.addView(checkButton, b2);
        root.addView(bar, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM));

        int pad = Ui.dpi(this, 20);
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            int l;
            int t;
            int r;
            int b;
            if (Build.VERSION.SDK_INT >= 30) {
                android.graphics.Insets i = insets.getInsets(WindowInsets.Type.systemBars()
                        | WindowInsets.Type.displayCutout());
                l = i.left;
                t = i.top;
                r = i.right;
                b = i.bottom;
            } else {
                l = insets.getSystemWindowInsetLeft();
                t = insets.getSystemWindowInsetTop();
                r = insets.getSystemWindowInsetRight();
                b = insets.getSystemWindowInsetBottom();
            }
            col.setPadding(pad + l, pad / 2 + t, pad + r, Ui.dpi(this, 112) + b);
            bar.setPadding(pad + l, Ui.dpi(this, 28), pad + r, Ui.dpi(this, 14) + b);
            return insets;
        });
        col.setPadding(pad, pad, pad, Ui.dpi(this, 112));
        bar.setPadding(pad, Ui.dpi(this, 28), pad, Ui.dpi(this, 14));

        setContentView(root);
        updateChrome();
    }

    private String versionName() {
        try {
            String v = getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
            return v != null ? v : "";
        } catch (android.content.pm.PackageManager.NameNotFoundException e) {
            return "";
        }
    }

    /** Moves siblings smoothly when something shows or hides; the views fade in and out themselves (Ui.reveal). */
    private static LayoutTransition quietTransition(boolean changing) {
        LayoutTransition lt = new LayoutTransition();
        if (changing) {
            lt.enableTransitionType(LayoutTransition.CHANGING);
        }
        lt.setAnimator(LayoutTransition.APPEARING, null);
        lt.setAnimator(LayoutTransition.DISAPPEARING, null);
        lt.setDuration(280);
        lt.setInterpolator(LayoutTransition.CHANGE_APPEARING, Ui.EASE);
        lt.setInterpolator(LayoutTransition.CHANGE_DISAPPEARING, Ui.EASE);
        lt.setInterpolator(LayoutTransition.CHANGING, Ui.EASE);
        return lt;
    }

    /** News of a new version, at the top. Only there when there is one. */
    private View buildUpdateBar() {
        updateBar = new LinearLayout(this);
        updateBar.setId(R.id.update_bar);
        updateBar.setOrientation(LinearLayout.HORIZONTAL);
        updateBar.setGravity(Gravity.CENTER_VERTICAL);
        updateBar.setBackground(Ui.shape(Ui.mix(Ui.SURFACE, Ui.BLUE, 0.1f), Ui.dp(this, 20),
                Ui.mix(Ui.STROKE, Ui.BLUE, 0.4f), Ui.dpi(this, 1)));
        updateBar.setPadding(Ui.dpi(this, 14), Ui.dpi(this, 12), Ui.dpi(this, 12), Ui.dpi(this, 12));
        LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(Ui.dpi(this, 32), Ui.dpi(this, 32));
        ilp.rightMargin = Ui.dpi(this, 12);
        updateBar.addView(new Sheet.BadgeIcon(this, Stage.Badge.DOWN, Ui.BLUE), ilp);
        LinearLayout words = new LinearLayout(this);
        words.setOrientation(LinearLayout.VERTICAL);
        updateBarTitle = text("", 15, Ui.TEXT, false);
        updateBarTitle.setTypeface(Ui.medium());
        words.addView(updateBarTitle);
        updateBarText = text("", 13, Ui.TEXT_2, false);
        words.addView(updateBarText);
        updateBar.addView(words, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        updateBarButton = pillButton("Update now", Ui.BLUE, 0, Ui.BG);
        updateBarButton.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        updateBarButton.setPadding(Ui.dpi(this, 14), 0, Ui.dpi(this, 14), 0);
        updateBarButton.setMinHeight(Ui.dpi(this, 42));
        updateBarButton.setMinimumHeight(Ui.dpi(this, 42));
        updateBarButton.setOnClickListener(v -> updateNow());
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        blp.leftMargin = Ui.dpi(this, 10);
        updateBar.addView(updateBarButton, blp);
        updateBar.setOnClickListener(v -> showWaitingVersion());
        updateBar.setVisibility(View.GONE);
        return updateBar;
    }

    private View buildUpdates() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(Ui.panel(this));
        int pp = Ui.dpi(this, 18);
        card.setPadding(pp, Ui.dpi(this, 14), pp, pp);
        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.addView(text("Updates", 16, Ui.TEXT, true),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        head.addView(text("Version " + versionName(), 14, Ui.TEXT_3, false));
        card.addView(head);
        updateStatus = text("", 14.5f, Ui.TEXT_2, false);
        updateStatus.setLineSpacing(0, 1.2f);
        updateStatus.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        card.addView(updateStatus, wide(6));
        updateNotes = text("", 14, Ui.TEXT_3, false);
        updateNotes.setLineSpacing(0, 1.2f);
        updateNotes.setVisibility(View.GONE);
        card.addView(updateNotes, wide(10));
        updateButton = pillButton("Check for updates", Ui.SURFACE_HI, Ui.STROKE, Ui.TEXT);
        updateButton.setOnClickListener(v -> {
            if (updater.ready() != null) {
                updateNow();
            } else {
                updater.check(true);
            }
        });
        card.addView(updateButton, wide(14));
        allowUpdatesButton = pillButton("Let it install updates…", Ui.alpha(Ui.BLUE, 0.12f), Ui.alpha(Ui.BLUE, 0.45f),
                Ui.TEXT);
        allowUpdatesButton.setOnClickListener(v -> askToAllowUpdates(false));
        allowUpdatesButton.setVisibility(View.GONE);
        card.addView(allowUpdatesButton, wide(10));
        howToAllowButton = pillButton("How to allow it…", Ui.alpha(Ui.AMBER, 0.12f), Ui.alpha(Ui.AMBER, 0.45f), Ui.TEXT);
        howToAllowButton.setOnClickListener(v -> howToAllow());
        howToAllowButton.setVisibility(View.GONE);
        card.addView(howToAllowButton, wide(10));
        return card;
    }

    private View buildSafety() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(Ui.panel(this));
        int pp = Ui.dpi(this, 18);
        card.setPadding(pp, Ui.dpi(this, 14), pp, Ui.dpi(this, 14));
        card.setLayoutTransition(quietTransition(true));

        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        View shield = new View(this);
        shield.setBackground(new Ui.Glyph(this, Ui.GlyphKind.SHIELD, Ui.GREEN, 20));
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(Ui.dpi(this, 20), Ui.dpi(this, 20));
        slp.rightMargin = Ui.dpi(this, 10);
        head.addView(shield, slp);
        head.addView(text("How your cards stay safe", 16, Ui.TEXT, true),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        View chevron = new View(this);
        chevron.setBackground(new Ui.Glyph(this, Ui.GlyphKind.CHEVRON, Ui.TEXT_3, 22));
        head.addView(chevron, new LinearLayout.LayoutParams(Ui.dpi(this, 22), Ui.dpi(this, 22)));
        card.addView(head);

        TextView body = text("• Your source card is only ever read, never written, and it's protected from then "
                + "on.\n"
                + "• A card with a Yoto link that Card Copier didn't make itself is never written, unless it has the "
                + "same playlist as your source and you've looked at it and said it's your copy. A card with a "
                + "different playlist is never written, whatever you press. It looks for \"yoto\" anywhere on the "
                + "chip, not just in the link.\n"
                + "• Protected cards are refused before they're even read.\n"
                + "• It never touches the parts of a card that lock it for good, so no card can be bricked.\n"
                + "• Anything it replaces is saved before the first write: Check a card → Put back.\n"
                + "• Every copy is written like a brand-new card: wiped, advanced value, link, then all read back.\n"
                + "• Leaving the app forgets the source, so an old playlist can't be copied by mistake.\n"
                + "• Copying never uses the internet. Only updates do: Card Copier looks at its own page on GitHub "
                + "for a new version, and sends nothing about your cards. An update never starts while a card is "
                + "being used.\n"
                + "Tip: a copy downloads for itself. Before you relink your Yoto card, put each new copy in your "
                + "player on Wi-Fi until it has finished downloading. After a relink, copies only play what they "
                + "already have.\n"
                + "Tip: to compare two cards byte for byte, press Check a card, then tap one card and then the "
                + "other.\n"
                + "Tip: hold cards flat on the back of the phone until the chime.", 14.5f, Ui.TEXT_2, false);
        body.setLineSpacing(0, 1.25f);
        body.setVisibility(View.GONE);
        card.addView(body, wide(10));

        head.setOnClickListener(v -> {
            boolean open = body.getVisibility() != View.VISIBLE;
            Ui.reveal(body, open);
            chevron.animate().rotation(open ? 180f : 0f).setDuration(260).setInterpolator(Ui.EASE).start();
        });
        return card;
    }
}
