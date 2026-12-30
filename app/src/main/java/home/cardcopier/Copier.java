package home.cardcopier;

import static home.cardcopier.CardLogic.Chip;
import static home.cardcopier.CardLogic.Content;
import static home.cardcopier.CardLogic.Fit;
import static home.cardcopier.CardLogic.Found;
import static home.cardcopier.CardLogic.Setup;
import static home.cardcopier.CardLogic.buildArea;
import static home.cardcopier.CardLogic.dataLocked;
import static home.cardcopier.CardLogic.findNdef;
import static home.cardcopier.CardLogic.identify;
import static home.cardcopier.CardLogic.mentionsYoto;
import static home.cardcopier.CardLogic.setupDataBytes;
import static home.cardcopier.CardLogic.setupFor;
import static home.cardcopier.CardLogic.setupLocked;
import static home.cardcopier.CardLogic.setupState;
import static home.cardcopier.CardLogic.slice;
import static home.cardcopier.CardLogic.uriOf;
import static home.cardcopier.CardLogic.usedBytes;
import static home.cardcopier.CardLogic.yotoId;

import java.io.IOException;
import java.util.Arrays;
import java.util.Set;

/**
 * The three things the app does with a card: read the source, copy onto a destination, and check a card.
 * Works through {@link TagReader} / {@link TagIo} only, so the same code runs against real cards and the simulated
 * ones in the tests. Reading the source and checking a card take a {@link TagReader}, which has no write command.
 */
final class Copier {
    private Copier() {
    }

    /** What the app remembers about cards, by serial number (hex). */
    interface Cards {
        /** On the never-write list: every source card goes on it, and any card protected by hand. */
        boolean isProtected(String uid);

        /** Card Copier has written to it before, or the person marked it as a plain card in Check mode. */
        boolean isOurs(String uid);

        /** Called just before Card Copier first writes to a card. Must be saved for good before it returns. */
        void claim(String uid);

        /**
         * Called just before Card Copier overwrites what's on a card, with exactly what's there now, so it can be
         * put back even if the card is pulled away part way. Must be saved for good before it returns.
         */
        void keep(String uid, byte[] previous);
    }

    /**
     * The card without its write command, for the source and check taps. The result isn't a {@link TagIo} and can't
     * be turned back into one, so nothing handed it can write to the card.
     */
    static TagReader readOnly(TagReader card) {
        return new TagReader() {
            @Override
            public byte[] uid() {
                return card.uid();
            }

            @Override
            public byte[] read4(int page) throws IOException {
                return card.read4(page);
            }

            @Override
            public byte[] getVersion() {
                return card.getVersion();
            }

            @Override
            public boolean isUltralightC() {
                return card.isUltralightC();
            }
        };
    }

    // ------------------------------------------------------------------ source

    /** The source card's link. Kept in memory only, never saved: anyone with the link can play the playlist. */
    static final class Source {
        final byte[] uid;
        final byte[] message;
        final String link;
        final String id;
        /** Everything read off the source card, to compare copies with it byte for byte. */
        final Compare.Snapshot snap;

        Source(byte[] uid, byte[] message, String link, String id, Compare.Snapshot snap) {
            this.uid = uid;
            this.message = message;
            this.link = link;
            this.id = id;
            this.snap = snap;
        }
    }

    enum SourceProblem {
        NONE,
        /** Blank, or set up with no link on it. */
        NO_LINK,
        /** Has something on it that isn't a Yoto playlist link. */
        NOT_YOTO,
        /** Locked card with a Yoto link: a shop-bought card. We only copy Make Your Own cards. */
        SHOP_CARD,
        /** Data that doesn't add up. */
        DAMAGED
    }

    static final class SourceRead {
        final Source source;
        final SourceProblem problem;

        SourceRead(Source source, SourceProblem problem) {
            this.source = source;
            this.problem = problem;
        }
    }

    static SourceRead readSource(TagReader io) throws IOException {
        byte[] head = io.read4(0);
        byte[] page2 = slice(head, 8, 12);
        byte[] cc = slice(head, 12, 16);
        Setup setup = setupState(cc);
        if (setup == Setup.BLANK) {
            return new SourceRead(null, SourceProblem.NO_LINK);
        }
        if (setup == Setup.BAD) {
            return new SourceRead(null, SourceProblem.DAMAGED);
        }
        byte[] area = readArea(io, Math.min(setupDataBytes(cc), 1024), true);
        Found f = findNdef(area);
        if (f.content == Content.NOTHING || f.content == Content.EMPTY) {
            return new SourceRead(null, SourceProblem.NO_LINK);
        }
        if (f.content == Content.DAMAGED) {
            return new SourceRead(null, SourceProblem.DAMAGED);
        }
        String link = uriOf(f.message);
        String id = yotoId(link);
        if (id == null) {
            return new SourceRead(null, SourceProblem.NOT_YOTO);
        }
        if (dataLocked(page2) || setup == Setup.READ_ONLY) {
            return new SourceRead(null, SourceProblem.SHOP_CARD);
        }
        // The rest is only for comparing copies with it later. After the link, because the oldest cards don't answer
        // GET_VERSION and may need reconnecting after it; the settings pages last, as a card that hides them refuses.
        byte[] version = io.getVersion();
        Chip chip = identify(version, io.isUltralightC());
        if (chip != null && chip.userBytes != area.length) {
            area = readArea(io, chip.userBytes, true);
        }
        byte[] config = chip != null && chip.cfgPage >= 0 ? readConfig(io, chip.cfgPage) : null;
        Compare.Snapshot snap = new Compare.Snapshot(io.uid(), head, area, version, config);
        return new SourceRead(new Source(io.uid(), f.message, link, id, snap), SourceProblem.NONE);
    }

    // ------------------------------------------------------------------ copy

    /** Things the person can say yes to after a warning. */
    enum Ask {
        OVERWRITE,
        CARD_TYPE,
        ODD_SETUP,
        /** Write the link again even though the card already holds exactly that link. */
        REWRITE,
        /**
         * The person looked at a card Card Copier didn't make, holding the same playlist as the source, and said it's
         * their copy, not a Yoto card. Never enough for a card holding a different playlist.
         */
        IS_A_COPY
    }

    enum Outcome {
        COPIED,
        ALREADY_COPY,
        /** The destination tapped is the source card itself. */
        IS_SOURCE,
        /** Needs a yes first (see {@link Result#ask}). */
        ASK,
        REFUSED,
        FAILED
    }

    enum Why {
        NONE,
        /** On the protected list: the app never writes to it. */
        PROTECTED,
        /** Has a Yoto link (or the word yoto anywhere on it) and Card Copier didn't write it: could be a master. */
        YOTO_CARD,
        UNKNOWN_CARD,
        LOCKED,
        READ_ONLY,
        BAD_SETUP,
        BIG_CARD,
        UNTESTED_CARD,
        ODD_SETUP,
        PASSWORD,
        NO_ROOM,
        OTHER_PLAYLIST,
        /** Holds a different link for the same playlist (say, from before the Yoto card was linked again). */
        OLD_LINK,
        /** Holds exactly the source's link, and a rewrite was asked for (on a card Card Copier didn't make). */
        SAME_LINK,
        OTHER_DATA,
        SETUP_FAILED,
        CHECK_FAILED
    }

    static final class Result {
        final Outcome outcome;
        final Why why;
        final Ask ask;
        final Chip chip;
        /** Playlist ID already on the destination (OTHER_PLAYLIST, OLD_LINK, YOTO_CARD), if it could be read. */
        final String otherId;
        /** True if the card was new and got its setup header (the "advanced value"). */
        final boolean setUp;
        /** True if the card was wiped (every data page set to zero) before the link went on. */
        final boolean wiped;
        /** Exactly what was in the overwritten pages (from page 4) before the copy, or null if nothing changed. */
        final byte[] previous;
        /** The destination compared with the source byte for byte, when the destination held a Yoto link. */
        final Compare.Result compare;
        /** True if the card already held exactly this link and was written again on request. */
        final boolean rewritten;
        /** True if the setup header (the "advanced value") was written: a new card, or one that already had it. */
        final boolean setupWritten;

        Result(Outcome outcome, Why why, Ask ask, Chip chip, String otherId, boolean setUp, boolean wiped,
               byte[] previous) {
            this(outcome, why, ask, chip, otherId, setUp, wiped, previous, null, false);
        }

        Result(Outcome outcome, Why why, Ask ask, Chip chip, String otherId, boolean setUp, boolean wiped,
               byte[] previous, Compare.Result compare, boolean rewritten) {
            this(outcome, why, ask, chip, otherId, setUp, wiped, previous, compare, rewritten, false);
        }

        Result(Outcome outcome, Why why, Ask ask, Chip chip, String otherId, boolean setUp, boolean wiped,
               byte[] previous, Compare.Result compare, boolean rewritten, boolean setupWritten) {
            this.outcome = outcome;
            this.why = why;
            this.ask = ask;
            this.chip = chip;
            this.otherId = otherId;
            this.setUp = setUp;
            this.wiped = wiped;
            this.previous = previous;
            this.compare = compare;
            this.rewritten = rewritten;
            this.setupWritten = setupWritten;
        }
    }

    private static Result simple(Outcome o, Why w, Chip chip) {
        return new Result(o, w, null, chip, null, false, false, null);
    }

    /**
     * Copies the source link onto the destination card in one go, as if the card were brand new: wipes the whole
     * data area to zeros, writes the setup header (the "advanced value"), writes the link, then reads everything
     * back to check it. {@code allowed} holds the warnings the person has already said yes to for this card.
     *
     * <p>Never written, whatever has been said yes to: the source card itself; any card on the protected list
     * (refused before it's even read); any locked card; and any card with a Yoto link on it that Card Copier didn't
     * write itself, unless it holds the same playlist as the source and the person has looked at it and said it's
     * their copy. Every check happens before the first write, and what gets overwritten is saved before it.
     */
    static Result copy(Source src, TagIo io, Set<Ask> allowed, Cards cards) throws IOException {
        if (Arrays.equals(io.uid(), src.uid)) {
            return simple(Outcome.IS_SOURCE, Why.NONE, null);
        }
        String uid = CardLogic.hex(io.uid());
        // Backstop 1: a card ever used as a source (or protected by hand) is never written. No override.
        if (cards.isProtected(uid)) {
            return simple(Outcome.REFUSED, Why.PROTECTED, null);
        }
        byte[] version = io.getVersion();
        Chip chip = identify(version, io.isUltralightC());
        byte[] head = io.read4(0);
        byte[] page2 = slice(head, 8, 12);
        byte[] cc = slice(head, 12, 16);
        if (chip == null) {
            return simple(Outcome.REFUSED, Why.UNKNOWN_CARD, null);
        }
        Setup setup = setupState(cc);
        boolean ours = cards.isOurs(uid);

        // Backstop 2: read the whole card. A Yoto link on a card Card Copier didn't write means it could be a Yoto
        // card, like a master. It also looks for the word "yoto" anywhere, so a card whose layout can't be made sense
        // of is still caught. Such a card is never written, unless it holds the same playlist as the source (an older
        // link, or exactly this link to be written again) and the person has looked at it and said it's their copy.
        byte[] mem = readArea(io, chip.userBytes, false);
        Found now = findNdef(mem);
        String nowId = now.content == Content.MESSAGE ? yotoId(uriOf(now.message)) : null;
        if ((nowId != null || mentionsYoto(mem)) && !ours) {
            boolean same = setup == Setup.OK && now.content == Content.MESSAGE && Arrays.equals(now.message, src.message);
            if (same && !allowed.contains(Ask.REWRITE)) {
                return alreadyCopy(io, chip, head, mem, version, src); // nothing to write anyway
            }
            Compare.Result cmp = Compare.of(src.snap, new Compare.Snapshot(io.uid(), head, mem, version, null));
            boolean samePlaylist = src.id.equals(nowId) && setup == Setup.OK && !dataLocked(page2);
            if (!samePlaylist) {
                return new Result(Outcome.REFUSED, Why.YOTO_CARD, null, chip, nowId, false, false, null, cmp, false);
            }
            if (!allowed.contains(Ask.IS_A_COPY)) {
                return new Result(Outcome.ASK, same ? Why.SAME_LINK : Why.OLD_LINK, Ask.IS_A_COPY, chip, nowId, false,
                        false, null, cmp, false);
            }
        }

        if (dataLocked(page2)) {
            return simple(Outcome.REFUSED, Why.LOCKED, chip);
        }
        if (setup == Setup.READ_ONLY) {
            return simple(Outcome.REFUSED, Why.READ_ONLY, chip);
        }
        if (setup == Setup.BAD) {
            return simple(Outcome.REFUSED, Why.BAD_SETUP, chip);
        }
        if (chip.fit == Fit.BAD) {
            return simple(Outcome.REFUSED, Why.BIG_CARD, chip);
        }
        if (chip.fit == Fit.UNTESTED && !allowed.contains(Ask.CARD_TYPE)) {
            return new Result(Outcome.ASK, Why.UNTESTED_CARD, Ask.CARD_TYPE, chip, null, false, false, null);
        }
        boolean setUp = setup == Setup.BLANK;
        if (setUp && setupLocked(page2)) {
            return simple(Outcome.REFUSED, Why.LOCKED, chip);
        }
        int declared = setUp ? chip.dataBytes() : setupDataBytes(cc);
        if (!setUp && declared > chip.userBytes && !allowed.contains(Ask.ODD_SETUP)) {
            return new Result(Outcome.ASK, Why.ODD_SETUP, Ask.ODD_SETUP, chip, null, false, false, null);
        }
        int usable = Math.min(declared, chip.userBytes);
        byte[] image = buildArea(src.message, usable);
        if (image == null) {
            return simple(Outcome.REFUSED, Why.NO_ROOM, chip);
        }

        // What's on it now? (Looked at even on a new card, so any leftover bytes get wiped.)
        byte[] old = Arrays.copyOf(mem, usable);
        boolean rewrite = false;
        if (!setUp) {
            Found f = findNdef(old);
            boolean identical = f.content == Content.MESSAGE && Arrays.equals(f.message, src.message);
            if (identical && !allowed.contains(Ask.REWRITE)) {
                return alreadyCopy(io, chip, head, mem, version, src);
            }
            rewrite = identical;
            boolean ask = (f.content == Content.MESSAGE && !identical) || (f.content == Content.DAMAGED && !ours);
            boolean saidYes = allowed.contains(Ask.OVERWRITE) || (!ours && allowed.contains(Ask.IS_A_COPY));
            if (ask && !saidYes) {
                String other = f.content == Content.MESSAGE ? yotoId(uriOf(f.message)) : null;
                Why why = other == null ? Why.OTHER_DATA : other.equals(src.id) ? Why.OLD_LINK : Why.OTHER_PLAYLIST;
                Compare.Result cmp = other == null ? null
                        : Compare.of(src.snap, new Compare.Snapshot(io.uid(), head, mem, version, null));
                return new Result(Outcome.ASK, why, Ask.OVERWRITE, chip, other, false, false, null, cmp, false);
            }
        }
        int oldUsed = Math.min(usedBytes(old), usable);
        // Every copy wipes and writes the whole data area, so nothing from before is left anywhere on the card.
        int pages = usable / 4;
        byte[] full = Arrays.copyOf(image, pages * 4);

        if (chip.cfgPage >= 0) {
            Integer auth0 = readAuth0(io, chip.cfgPage);
            if (auth0 != null && auth0 <= 3 + pages) {
                return simple(Outcome.REFUSED, Why.PASSWORD, chip);
            }
        }

        // What gets overwritten, byte for byte, so it can be put back. (A new card's leftovers, an empty link block,
        // or bytes that are about to be written again unchanged, aren't worth keeping.)
        byte[] previous = (!setUp && oldUsed > 0 && !CardLogic.looksBlank(old)) ? Arrays.copyOf(old, pages * 4) : null;
        if (previous != null && Arrays.equals(previous, full)) {
            previous = null;
        }

        // From here on Card Copier writes to this card. Note that first, so if the card is pulled away part way
        // (leaving bits of a Yoto link on it), tapping it again carries on instead of being refused as a Yoto card.
        // Save what's on it first too, so it can always be put back.
        cards.claim(uid);
        if (previous != null) {
            cards.keep(uid, previous);
        }

        // Written like a brand-new card, every time.
        // 1. Wipe: every data page set to zero.
        wipeArea(io, pages);
        // 2. The setup header (the "advanced value"). A new card gets it here. A card that already has exactly this
        //    value gets it written again too, like NFC Tools' advanced-value step, though that changes nothing: the
        //    bits are write-once. A card set up with a different (still valid) value is left alone, because writing
        //    can only add bits, and that would spoil it.
        byte[] want = setupFor(chip);
        boolean setupWritten = setUp || (Arrays.equals(cc, want) && !setupLocked(page2));
        if (setupWritten) {
            io.write(3, want);
        }
        if (!Arrays.equals(slice(io.read4(0), 12, 16), setUp ? want : cc)) {
            return new Result(Outcome.FAILED, Why.SETUP_FAILED, null, chip, null, setUp, true, previous);
        }
        // 3-4. Write the link, read the whole data area back.
        if (!writeArea(io, full)) {
            return new Result(Outcome.FAILED, Why.CHECK_FAILED, null, chip, null, setUp, true, previous);
        }
        Found check = findNdef(full);
        if (check.content != Content.MESSAGE || !Arrays.equals(check.message, src.message)) {
            return new Result(Outcome.FAILED, Why.CHECK_FAILED, null, chip, null, setUp, true, previous);
        }
        return new Result(Outcome.COPIED, Why.NONE, null, chip, null, setUp, true, previous, null, rewrite,
                setupWritten);
    }

    /** Nothing to write: the card already holds exactly the source's link. Compares everything else on it too. */
    private static Result alreadyCopy(TagReader io, Chip chip, byte[] head, byte[] mem, byte[] version, Source src) {
        // Nothing is written after this, so the settings pages can be read as well.
        byte[] config = chip.cfgPage >= 0 ? readConfig(io, chip.cfgPage) : null;
        Compare.Result cmp = Compare.of(src.snap, new Compare.Snapshot(io.uid(), head, mem, version, config));
        return new Result(Outcome.ALREADY_COPY, Why.NONE, null, chip, null, false, false, null, cmp, false);
    }

    /**
     * Sets every data page to zero, as on a new card. An empty link block goes into page 4 first, so a card pulled
     * away part way reads as empty rather than holding bits of what was there; page 4 is zeroed last.
     */
    static void wipeArea(TagIo io, int pages) throws IOException {
        io.write(4, new byte[]{0x03, 0x00, (byte) 0xFE, 0x00});
        for (int p = 1; p < pages; p++) {
            io.write(4 + p, new byte[4]);
        }
        io.write(4, new byte[4]);
    }

    /**
     * Writes bytes into the data area from page 4 and checks them by reading back. An empty link block goes in
     * first, so a card pulled away part way is left empty rather than half-written; page 4 goes in last.
     */
    static boolean writeArea(TagIo io, byte[] full) throws IOException {
        int pages = full.length / 4;
        io.write(4, new byte[]{0x03, 0x00, (byte) 0xFE, 0x00});
        for (int p = 1; p < pages; p++) {
            io.write(4 + p, slice(full, p * 4, p * 4 + 4));
        }
        io.write(4, slice(full, 0, 4));
        return Arrays.equals(readArea(io, pages * 4, false), full);
    }

    // ------------------------------------------------------------------ put back

    enum RestoreOutcome {
        RESTORED,
        PROTECTED,
        LOCKED,
        FAILED
    }

    /**
     * Puts back what was on a card before Card Copier overwrote it ({@link Result#previous}). Never touches the
     * setup header, and refuses protected or locked cards like everything else.
     */
    static RestoreOutcome restore(TagIo io, byte[] previous, Cards cards) throws IOException {
        if (cards.isProtected(CardLogic.hex(io.uid()))) {
            return RestoreOutcome.PROTECTED;
        }
        byte[] head = io.read4(0);
        if (dataLocked(slice(head, 8, 12)) || setupState(slice(head, 12, 16)) != Setup.OK) {
            return RestoreOutcome.LOCKED;
        }
        return writeArea(io, previous) ? RestoreOutcome.RESTORED : RestoreOutcome.FAILED;
    }

    // ------------------------------------------------------------------ check a card (read only)

    static final class Report {
        Chip chip;
        boolean isSource;
        boolean locked;
        Setup setup;
        int setupBytes;
        Content content = Content.NOTHING;
        String link;
        String id;
        /** Null when there's no source to compare with. */
        Boolean matchesSource;
        /** Null when unknown. */
        Boolean password;
        /** A Yoto link, or the word yoto anywhere on the card (the same test the copy step uses). */
        boolean yoto;
        /** Everything read off the card, to compare it with another card byte for byte. */
        Compare.Snapshot snap;
    }

    static Report inspect(TagReader io, Source src) throws IOException {
        Report r = new Report();
        r.isSource = src != null && Arrays.equals(io.uid(), src.uid);
        byte[] head = io.read4(0);
        byte[] page2 = slice(head, 8, 12);
        byte[] cc = slice(head, 12, 16);
        r.locked = dataLocked(page2);
        r.setup = setupState(cc);
        if (r.setup == Setup.OK || r.setup == Setup.READ_ONLY) {
            r.setupBytes = setupDataBytes(cc);
            Found f = findNdef(readArea(io, Math.min(r.setupBytes, 256), true));
            r.content = f.content;
            if (f.content == Content.MESSAGE) {
                r.link = uriOf(f.message);
                r.id = yotoId(r.link);
                if (src != null) {
                    r.matchesSource = Arrays.equals(f.message, src.message);
                }
            }
        }
        // After the link, because the oldest cards don't answer GET_VERSION and may need reconnecting after it.
        byte[] version = io.getVersion();
        r.chip = identify(version, io.isUltralightC());
        byte[] all = readArea(io, r.chip != null ? r.chip.userBytes : 48, true);
        r.yoto = r.id != null || mentionsYoto(all);
        // Last, because a card that hides its settings pages refuses the read.
        byte[] config = r.chip != null && r.chip.cfgPage >= 0 ? readConfig(io, r.chip.cfgPage) : null;
        if (config != null) {
            r.password = (config[3] & 0xFF) <= 3 + r.chip.userBytes / 4;
        }
        r.snap = new Compare.Snapshot(io.uid(), head, all, version, config);
        return r;
    }

    // ------------------------------------------------------------------ helpers

    /** Reads {@code n} bytes of the data area (from page 4). If tolerant, a failed read after the first returns what was read. */
    static byte[] readArea(TagReader io, int n, boolean tolerant) throws IOException {
        byte[] out = new byte[n];
        for (int off = 0; off < n; off += 16) {
            byte[] r;
            try {
                r = io.read4(4 + off / 4);
            } catch (IOException e) {
                if (tolerant && off > 0) {
                    return Arrays.copyOf(out, off);
                }
                throw e;
            }
            System.arraycopy(r, 0, out, off, Math.min(16, n - off));
        }
        return out;
    }

    /** The two settings pages (8 bytes from {@code cfgPage}), or null if the card won't show them. Read only. */
    static byte[] readConfig(TagReader io, int cfgPage) {
        try {
            return Arrays.copyOf(io.read4(cfgPage), 8);
        } catch (IOException e) {
            return null;
        }
    }

    /** AUTH0 (first password-protected page), or null if it can't be read. */
    private static Integer readAuth0(TagReader io, int cfgPage) {
        byte[] c = readConfig(io, cfgPage);
        return c == null ? null : c[3] & 0xFF;
    }
}
