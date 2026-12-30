package home.cardcopier;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import home.cardcopier.CardLogic.Content;
import home.cardcopier.CardLogic.Setup;
import home.cardcopier.Copier.Ask;
import home.cardcopier.Copier.Outcome;
import home.cardcopier.Copier.Result;
import home.cardcopier.Copier.Source;
import home.cardcopier.Copier.SourceProblem;
import home.cardcopier.Copier.SourceRead;
import home.cardcopier.Copier.Why;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.Test;

public class CopierTest {
    static final String FLUTE = "https://yoto.io/Fl8te?AbCdEfGhIjKlMnOpQrStUvWxYz";
    static final String KAZOO = "https://yoto.io/Kz0oo?zYxWvUtSrQpOnMlKjIhGfEdCbA";
    /** Flute's link from before the Flute card was linked again: same playlist, different code after the "?". */
    static final String FLUTE_OLD = "https://yoto.io/Fl8te?PreviousCodeBeforeRelinkXY";
    static final Set<Ask> NO_YES = EnumSet.noneOf(Ask.class);
    static final Set<Ask> ALL_YES = EnumSet.allOf(Ask.class);
    /** Every yes except "write it again", which only means something for a card that already matches. */
    static final Set<Ask> ALL_BUT_REWRITE = EnumSet.complementOf(EnumSet.of(Ask.REWRITE));

    /** The app's lists, in memory. */
    static final class TestCards implements Copier.Cards {
        final Set<String> protectedCards = new HashSet<>();
        final Set<String> ours = new HashSet<>();
        final List<String> claims = new ArrayList<>();
        /** What Card Copier saved before overwriting each card (Cards.keep). */
        final Map<String, byte[]> kept = new HashMap<>();

        TestCards protect(FakeTag t) {
            protectedCards.add(CardLogic.hex(t.uid()));
            return this;
        }

        TestCards ours(FakeTag t) {
            ours.add(CardLogic.hex(t.uid()));
            return this;
        }

        @Override
        public boolean isProtected(String uid) {
            return protectedCards.contains(uid);
        }

        @Override
        public boolean isOurs(String uid) {
            return ours.contains(uid);
        }

        @Override
        public void claim(String uid) {
            claims.add(uid);
            ours.add(uid);
        }

        @Override
        public void keep(String uid, byte[] previous) {
            kept.put(uid, previous.clone());
        }
    }

    static TestCards cards() {
        return new TestCards();
    }

    /** A Make Your Own card (48-byte Ultralight EV1, set up) holding a link, as the Yoto app leaves it. */
    static FakeTag yotoCard(String link, int serial) {
        FakeTag t = FakeTag.ev1Small(serial);
        t.set(3, 0xE1, 0x10, 0x06, 0x00);
        t.load(4, CardLogic.buildArea(CardLogic.uriMessage(link), 48));
        return t;
    }

    /** A blank after the Reddit guide's advanced command A2:03:E1:10:06:00,A2:04:03:04:D8:00,A2:05:00:00:FE:00. */
    static FakeTag redditPrepped(int serial) {
        FakeTag t = FakeTag.ev1Small(serial);
        t.set(3, 0xE1, 0x10, 0x06, 0x00);
        t.set(4, 0x03, 0x04, 0xD8, 0x00);
        t.set(5, 0x00, 0x00, 0xFE, 0x00);
        return t;
    }

    static Source source(String link) throws IOException {
        SourceRead r = Copier.readSource(yotoCard(link, 1));
        assertEquals(SourceProblem.NONE, r.problem);
        return r.source;
    }

    static String linkOn(FakeTag t) throws IOException {
        SourceRead r = Copier.readSource(t);
        return r.source == null ? null : r.source.link;
    }

    static String uid(FakeTag t) {
        return CardLogic.hex(t.uid());
    }

    // ------------------------------------------------------------------ the link itself

    @Test
    public void yotoLinkIs45BytesAndFillsA48ByteCardExactly() {
        byte[] m = CardLogic.uriMessage(FLUTE);
        assertEquals(45, m.length); // NFC Tools shows "Write / 45 Bytes"
        byte[] area = CardLogic.buildArea(m, 48);
        assertEquals(48, area.length);
        assertEquals(0x03, area[0]);
        assertEquals(45, area[1]);
        assertEquals(FLUTE, CardLogic.uriOf(m));
        assertEquals("Fl8te", CardLogic.yotoId(FLUTE));
    }

    @Test
    public void onlyYotoPlaylistLinksCount() {
        assertNull(CardLogic.yotoId("https://example.com/Fl8te?x"));
        assertNull(CardLogic.yotoId("https://yoto.io/Fl8te"));
        assertNull(CardLogic.yotoId("http://yoto.io/Fl8te?abc"));
        assertNull(CardLogic.yotoId(null));
    }

    @Test
    public void theWordYotoIsFoundInAnyCaseAnywhere() {
        assertTrue(CardLogic.mentionsYoto("xxyoto".getBytes(StandardCharsets.US_ASCII)));
        assertTrue(CardLogic.mentionsYoto("WWW.YOTOPLAY.COM".getBytes(StandardCharsets.US_ASCII)));
        assertTrue(CardLogic.mentionsYoto(CardLogic.buildArea(CardLogic.uriMessage(FLUTE), 48)));
        assertFalse(CardLogic.mentionsYoto("yot o".getBytes(StandardCharsets.US_ASCII)));
        assertFalse(CardLogic.mentionsYoto(new byte[48]));
        assertFalse(CardLogic.mentionsYoto(redditPrepped(2).area(4, 16)));
    }

    @Test
    public void linkTooBigForCardIsRejected() {
        assertNotNull(CardLogic.buildArea(new byte[46], 48)); // 2 + 46 = 48: fits with no terminator
        assertNull(CardLogic.buildArea(new byte[47], 48));
    }

    @Test
    public void findsLinkAfterOtherBlocksAndDecodesPrefixes() {
        byte[] m = CardLogic.uriMessage("https://www.example.com/x");
        byte[] d = new byte[64];
        byte[] lockControl = {0x01, 0x03, (byte) 0xA0, 0x10, 0x44};
        System.arraycopy(lockControl, 0, d, 0, 5);
        d[5] = 0x03;
        d[6] = (byte) m.length;
        System.arraycopy(m, 0, d, 7, m.length);
        d[7 + m.length] = (byte) 0xFE;
        CardLogic.Found f = CardLogic.findNdef(d);
        assertEquals(Content.MESSAGE, f.content);
        assertEquals("https://www.example.com/x", CardLogic.uriOf(f.message));
    }

    // ------------------------------------------------------------------ source

    @Test
    public void readsTheSourceLink() throws IOException {
        Source s = source(FLUTE);
        assertEquals("Fl8te", s.id);
        assertEquals(FLUTE, s.link);
    }

    @Test
    public void sourceAndCheckTapsHaveNoWriteCommand() throws IOException {
        FakeTag master = yotoCard(FLUTE, 1);
        byte[] before = master.mem.clone();
        TagReader readOnly = Copier.readOnly(master);
        assertFalse(readOnly instanceof TagIo); // can't be turned back into something that writes
        assertEquals(FLUTE, Copier.readSource(readOnly).source.link);
        Copier.inspect(readOnly, null);
        assertEquals(0, master.writes);
        assertArrayEquals(before, master.mem);
    }

    @Test
    public void refusesShopBoughtCardsAsSource() throws IOException {
        FakeTag shop = yotoCard(FLUTE, 2);
        shop.mem[10] = (byte) 0xF0; // factory lock bits
        shop.mem[11] = (byte) 0xFF;
        assertEquals(SourceProblem.SHOP_CARD, Copier.readSource(shop).problem);
    }

    @Test
    public void blankCardsAreNotSources() throws IOException {
        assertEquals(SourceProblem.NO_LINK, Copier.readSource(FakeTag.ev1Small(2)).problem);
        assertEquals(SourceProblem.NO_LINK, Copier.readSource(redditPrepped(3)).problem);
    }

    // ------------------------------------------------------------------ copying

    @Test
    public void newBlankGetsSetUpWipedAndCopiedInOneTap() throws IOException {
        Source s = source(FLUTE);
        FakeTag blank = FakeTag.ev1Small(2);
        TestCards cards = cards();
        Result r = Copier.copy(s, blank, NO_YES, cards);
        assertEquals(Outcome.COPIED, r.outcome);
        assertTrue(r.setUp);
        assertArrayEquals(new byte[]{(byte) 0xE1, 0x10, 0x06, 0x00}, blank.page(3));
        assertArrayEquals(CardLogic.buildArea(s.message, 48), blank.area(4, 16));
        assertEquals(FLUTE, linkOn(blank));
        // Same bytes as the master card holds, i.e. what NFC Tools' copy would write.
        assertArrayEquals(yotoCard(FLUTE, 9).area(3, 16), blank.area(3, 16));
        assertTrue(cards.isOurs(uid(blank))); // remembered as one Card Copier made
    }

    @Test
    public void redditPreppedCardGetsTheSameAdvancedValueAgainAndIsCopied() throws IOException {
        FakeTag card = redditPrepped(2);
        Result r = Copier.copy(source(FLUTE), card, NO_YES, cards());
        assertEquals(Outcome.COPIED, r.outcome);
        assertFalse(r.setUp); // it was already set up...
        assertTrue(r.setupWritten); // ...but the advanced value is written again, as on a new card
        assertArrayEquals(new byte[]{(byte) 0xE1, 0x10, 0x06, 0x00}, card.page(3)); // and is unchanged
        assertEquals(FLUTE, linkOn(card));
    }

    @Test
    public void alreadyACopyMeansNoWrites() throws IOException {
        FakeTag copy = yotoCard(FLUTE, 2); // e.g. one made earlier with NFC Tools
        for (Set<Ask> yes : List.of(NO_YES, ALL_BUT_REWRITE)) {
            Result r = Copier.copy(source(FLUTE), copy, yes, cards());
            assertEquals(Outcome.ALREADY_COPY, r.outcome);
        }
        assertEquals(0, copy.writes);
    }

    @Test
    public void asksBeforeReplacingACopyItMadeThenWipesAndCopies() throws IOException {
        FakeTag old = yotoCard(KAZOO, 2);
        TestCards cards = cards().ours(old);
        Result ask = Copier.copy(source(FLUTE), old, NO_YES, cards);
        assertEquals(Outcome.ASK, ask.outcome);
        assertEquals(Why.OTHER_PLAYLIST, ask.why);
        assertEquals("Kz0oo", ask.otherId);
        assertEquals(0, old.writes);

        Result r = Copier.copy(source(FLUTE), old, EnumSet.of(Ask.OVERWRITE), cards);
        assertEquals(Outcome.COPIED, r.outcome);
        assertTrue(r.wiped);
        assertEquals(FLUTE, linkOn(old));
    }

    @Test
    public void longerOldDataIsWipedCompletely() throws IOException {
        FakeTag t = FakeTag.ntag213(2);
        byte[] longOld = CardLogic.uriMessage("https://example.com/" + "x".repeat(90));
        t.load(4, CardLogic.buildArea(longOld, 144));
        Result r = Copier.copy(source(FLUTE), t, ALL_YES, cards());
        assertEquals(Outcome.COPIED, r.outcome);
        byte[] after = t.area(4, 40);
        byte[] expected = java.util.Arrays.copyOf(CardLogic.buildArea(source(FLUTE).message, 144), after.length);
        assertArrayEquals(expected, after); // the link, then zeros: nothing of the old data left
    }

    // ------------------------------------------------------------------ the backstops

    @Test
    public void neverWritesTheSourceCard() throws IOException {
        FakeTag master = yotoCard(FLUTE, 1);
        Source s = Copier.readSource(master).source;
        Result r = Copier.copy(s, master, ALL_YES, cards());
        assertEquals(Outcome.IS_SOURCE, r.outcome);
        assertEquals(0, master.writes);
    }

    @Test
    public void neverWritesAProtectedCardEvenWithEveryYes() throws IOException {
        FakeTag master = yotoCard(KAZOO, 7);
        byte[] before = master.mem.clone();
        TestCards cards = cards().protect(master).ours(master); // protected wins over everything
        Result r = Copier.copy(source(FLUTE), master, ALL_YES, cards);
        assertEquals(Outcome.REFUSED, r.outcome);
        assertEquals(Why.PROTECTED, r.why);
        assertEquals(0, master.writes);
        assertEquals(0, master.reads); // refused before even reading it
        assertArrayEquals(before, master.mem);
        assertTrue(cards.claims.isEmpty());
    }

    @Test
    public void anotherMasterTappedByMistakeIsNeverWrittenEvenWithEveryYes() throws IOException {
        // Copying Flute; the Kazoo master (never tapped as a source, so not on the protected list) gets tapped.
        FakeTag kazooMaster = yotoCard(KAZOO, 7);
        byte[] before = kazooMaster.mem.clone();
        TestCards cards = cards();
        Result r = Copier.copy(source(FLUTE), kazooMaster, ALL_YES, cards);
        assertEquals(Outcome.REFUSED, r.outcome);
        assertEquals(Why.YOTO_CARD, r.why);
        assertEquals("Kz0oo", r.otherId);
        assertEquals(0, kazooMaster.writes);
        assertArrayEquals(before, kazooMaster.mem);
        assertTrue(cards.claims.isEmpty());
    }

    @Test
    public void yotoCardsAreSpottedEvenWhenTheLinkCantBeRead() throws IOException {
        // Link block with a length that runs off the end: can't be read as a link, but "yoto.io" is still there.
        FakeTag garbled = yotoCard(KAZOO, 2);
        garbled.mem[4 * 4 + 1] = 0x7F;
        assertEquals(Content.DAMAGED, Copier.inspect(garbled, null).content);
        assertEquals(Why.YOTO_CARD, Copier.copy(source(FLUTE), garbled, ALL_YES, cards()).why);

        // Empty link block, with the word in capitals further along the card.
        FakeTag hidden = redditPrepped(3);
        hidden.load(10, "WWW.YOTOPLAY.COM".getBytes(StandardCharsets.US_ASCII));
        assertEquals(Why.YOTO_CARD, Copier.copy(source(FLUTE), hidden, ALL_YES, cards()).why);

        // A different kind of chip holding a Yoto link: refused outright, not "try anyway?".
        FakeTag ntag = FakeTag.ntag213(4);
        ntag.load(4, CardLogic.buildArea(CardLogic.uriMessage(KAZOO), 144));
        assertEquals(Why.YOTO_CARD, Copier.copy(source(FLUTE), ntag, ALL_YES, cards()).why);

        assertEquals(0, garbled.writes + hidden.writes + ntag.writes);
    }

    @Test
    public void aCardMarkedAsPlainCanBeReusedAndPutBack() throws IOException {
        FakeTag nfcToolsCopy = yotoCard(KAZOO, 2);
        byte[] before = nfcToolsCopy.mem.clone();
        TestCards cards = cards().ours(nfcToolsCopy); // "It's a plain card" in Check mode
        assertEquals(Why.OTHER_PLAYLIST, Copier.copy(source(FLUTE), nfcToolsCopy, NO_YES, cards).why);
        Result r = Copier.copy(source(FLUTE), nfcToolsCopy, EnumSet.of(Ask.OVERWRITE), cards);
        assertEquals(Outcome.COPIED, r.outcome);
        assertEquals(FLUTE, linkOn(nfcToolsCopy));
        assertEquals(Copier.RestoreOutcome.RESTORED, Copier.restore(nfcToolsCopy, r.previous, cards));
        assertArrayEquals(before, nfcToolsCopy.mem);
    }

    @Test
    public void refusesLockedReadOnlyAndBadlySetUpCards() throws IOException {
        FakeTag locked = FakeTag.ev1Small(2);
        locked.mem[10] = (byte) 0x10;
        assertEquals(Why.LOCKED, Copier.copy(source(FLUTE), locked, ALL_YES, cards()).why);

        FakeTag readOnly = FakeTag.ev1Small(3);
        readOnly.set(3, 0xE1, 0x10, 0x06, 0x0F);
        assertEquals(Why.READ_ONLY, Copier.copy(source(FLUTE), readOnly, ALL_YES, cards()).why);

        FakeTag bad = FakeTag.ev1Small(4);
        bad.set(3, 0x12, 0x34, 0x56, 0x78);
        assertEquals(Why.BAD_SETUP, Copier.copy(source(FLUTE), bad, ALL_YES, cards()).why);

        assertEquals(0, locked.writes + readOnly.writes + bad.writes);
    }

    @Test
    public void refuses128ByteCardsAndLeavesThemUntouched() throws IOException {
        FakeTag big = FakeTag.ev1Big(2);
        Result r = Copier.copy(source(FLUTE), big, ALL_YES, cards());
        assertEquals(Outcome.REFUSED, r.outcome);
        assertEquals(Why.BIG_CARD, r.why);
        assertEquals(0, big.writes);
        assertEquals(Setup.BLANK, CardLogic.setupState(big.page(3)));
    }

    @Test
    public void asksFirstForUntestedCardTypes() throws IOException {
        FakeTag ntag = FakeTag.ntag213(2);
        Result ask = Copier.copy(source(FLUTE), ntag, NO_YES, cards());
        assertEquals(Why.UNTESTED_CARD, ask.why);
        assertEquals(0, ntag.writes);
        Result r = Copier.copy(source(FLUTE), ntag, EnumSet.of(Ask.CARD_TYPE), cards());
        assertEquals(Outcome.COPIED, r.outcome);
        assertArrayEquals(new byte[]{(byte) 0xE1, 0x10, 0x12, 0x00}, ntag.page(3)); // factory setup untouched
        assertEquals(FLUTE, linkOn(ntag));
    }

    @Test
    public void asksAboutCardsSetUpWithTheWrongSize() throws IOException {
        FakeTag t = FakeTag.ev1Small(2);
        t.set(3, 0xE1, 0x10, 0x12, 0x00); // 144 bytes declared on a 48-byte card
        assertEquals(Why.ODD_SETUP, Copier.copy(source(FLUTE), t, NO_YES, cards()).why);
        Result r = Copier.copy(source(FLUTE), t, EnumSet.of(Ask.ODD_SETUP), cards());
        assertEquals(Outcome.COPIED, r.outcome);
        assertEquals(FLUTE, linkOn(t));
    }

    @Test
    public void refusesPasswordProtectedCards() throws IOException {
        FakeTag t = FakeTag.ev1Small(2);
        t.mem[0x10 * 4 + 3] = 4; // AUTH0 = page 4
        Result r = Copier.copy(source(FLUTE), t, ALL_YES, cards());
        assertEquals(Why.PASSWORD, r.why);
        assertEquals(0, t.writes);
    }

    @Test
    public void oldestUltralightWithoutGetVersionWorks() throws IOException {
        FakeTag t = FakeTag.ultralight(2);
        Result r = Copier.copy(source(FLUTE), t, NO_YES, cards());
        assertEquals(Outcome.COPIED, r.outcome);
        assertEquals(FLUTE, linkOn(t));
    }

    @Test
    public void theCardIsRememberedBeforeTheFirstWrite() throws IOException {
        FakeTag t = FakeTag.ev1Small(2);
        t.failAfterWrites = 0; // the very first write fails
        TestCards cards = cards();
        try {
            Copier.copy(source(FLUTE), t, NO_YES, cards);
            fail("expected the card to be lost");
        } catch (IOException expected) {
            // fine
        }
        assertEquals(List.of(uid(t)), cards.claims);
    }

    @Test
    public void cardPulledAwayMidCopyIsLeftEmptyAndTheRetryWorks() throws IOException {
        FakeTag t = yotoCard(KAZOO, 2);
        TestCards cards = cards().ours(t);
        t.failAfterWrites = 3;
        try {
            Copier.copy(source(FLUTE), t, EnumSet.of(Ask.OVERWRITE), cards);
            fail("expected the card to be lost");
        } catch (IOException expected) {
            // fine
        }
        assertEquals(Content.EMPTY, Copier.inspect(t, null).content); // not a half-written link
        t.failAfterWrites = -1;
        assertEquals(Outcome.COPIED, Copier.copy(source(FLUTE), t, NO_YES, cards).outcome);
        assertEquals(FLUTE, linkOn(t));
    }

    @Test
    public void newBlankPulledAwayMidLinkCanStillBeRetried() throws IOException {
        FakeTag t = FakeTag.ev1Small(2);
        TestCards cards = cards();
        t.failAfterWrites = 13 + 1 + 1 + 4; // the wipe, the advanced value, the empty block, then half the link
        try {
            Copier.copy(source(FLUTE), t, NO_YES, cards);
            fail("expected the card to be lost");
        } catch (IOException expected) {
            // fine
        }
        assertTrue(CardLogic.mentionsYoto(t.area(4, 16))); // bits of the link are on it...
        assertEquals(Content.EMPTY, Copier.inspect(t, null).content);
        // ...which alone would get it refused as a possible Yoto card,
        assertEquals(Why.YOTO_CARD, Copier.copy(source(FLUTE), t, NO_YES, cards()).why);
        // but the app noted it was writing to it, so tapping it again carries on.
        t.failAfterWrites = -1;
        assertEquals(Outcome.COPIED, Copier.copy(source(FLUTE), t, NO_YES, cards).outcome);
        assertEquals(FLUTE, linkOn(t));
    }

    @Test
    public void newCardPulledAwayRightAfterSetupCanBeRetried() throws IOException {
        FakeTag t = FakeTag.ev1Small(2);
        TestCards cards = cards();
        t.failAfterWrites = 13 + 1; // wiped, advanced value written, then lost
        try {
            Copier.copy(source(FLUTE), t, NO_YES, cards);
            fail("expected the card to be lost");
        } catch (IOException expected) {
            // fine
        }
        t.failAfterWrites = -1;
        Result r = Copier.copy(source(FLUTE), t, NO_YES, cards);
        assertEquals(Outcome.COPIED, r.outcome);
        assertFalse(r.setUp); // already set up the first time; the same value again changes nothing
        assertArrayEquals(new byte[]{(byte) 0xE1, 0x10, 0x06, 0x00}, t.page(3));
        assertEquals(FLUTE, linkOn(t));
    }

    @Test
    public void aWriteThatDidNotTakeIsCaught() throws IOException {
        FakeTag t = FakeTag.ev1Small(2);
        t.stuckPage = 9;
        assertEquals(Why.CHECK_FAILED, Copier.copy(source(FLUTE), t, NO_YES, cards()).why);
    }

    @Test
    public void neverWritesTheSerialLockOrPasswordPages() throws IOException {
        // Everything that could lock a card for good lives in pages 0-2 and the config pages: never written.
        FakeTag[] all = {FakeTag.ev1Small(2), redditPrepped(3), FakeTag.ultralight(4)};
        for (FakeTag t : all) {
            byte[] before = t.mem.clone();
            assertEquals(Outcome.COPIED, Copier.copy(source(FLUTE), t, NO_YES, cards()).outcome);
            assertArrayEquals(java.util.Arrays.copyOfRange(before, 0, 12), t.area(0, 3));
            if (t.cfgPage >= 0) {
                assertArrayEquals(java.util.Arrays.copyOfRange(before, t.cfgPage * 4, t.pages * 4),
                        t.area(t.cfgPage, t.pages));
            }
        }
    }

    // ------------------------------------------------------------------ put back

    @Test
    public void anOverwrittenCardCanBePutBackExactly() throws IOException {
        FakeTag card = yotoCard(KAZOO, 2);
        byte[] before = card.mem.clone();
        TestCards cards = cards().ours(card);
        Result r = Copier.copy(source(FLUTE), card, EnumSet.of(Ask.OVERWRITE), cards);
        assertEquals(Outcome.COPIED, r.outcome);
        assertNotNull(r.previous);
        assertEquals(FLUTE, linkOn(card));

        assertEquals(Copier.RestoreOutcome.RESTORED, Copier.restore(card, r.previous, cards));
        assertEquals(KAZOO, linkOn(card));
        assertArrayEquals(before, card.mem); // every byte as it was
    }

    @Test
    public void nothingToPutBackOnANewBlank() throws IOException {
        Result r = Copier.copy(source(FLUTE), FakeTag.ev1Small(2), NO_YES, cards());
        assertEquals(Outcome.COPIED, r.outcome);
        assertNull(r.previous);
    }

    @Test
    public void putBackRespectsTheProtectedList() throws IOException {
        FakeTag card = yotoCard(KAZOO, 2);
        TestCards cards = cards().ours(card);
        Result r = Copier.copy(source(FLUTE), card, EnumSet.of(Ask.OVERWRITE), cards);
        cards.protect(card);
        int writes = card.writes;
        assertEquals(Copier.RestoreOutcome.PROTECTED, Copier.restore(card, r.previous, cards));
        assertEquals(writes, card.writes);
    }

    // ------------------------------------------------------------------ check mode

    @Test
    public void checkModeDescribesACopy() throws IOException {
        Source s = source(FLUTE);
        FakeTag copy = FakeTag.ev1Small(2);
        Copier.copy(s, copy, NO_YES, cards());
        int writes = copy.writes;
        Copier.Report r = Copier.inspect(Copier.readOnly(copy), s);
        assertEquals("MIFARE Ultralight EV1 (48-byte)", r.chip.name);
        assertEquals(Setup.OK, r.setup);
        assertEquals(Content.MESSAGE, r.content);
        assertEquals("Fl8te", r.id);
        assertTrue(r.matchesSource);
        assertTrue(r.yoto);
        assertFalse(r.password);
        assertFalse(r.isSource);
        assertEquals(writes, copy.writes); // checking never writes
    }

    @Test
    public void checkModeSpotsAWrongLink() throws IOException {
        Copier.Report r = Copier.inspect(yotoCard(KAZOO, 2), source(FLUTE));
        assertEquals("Kz0oo", r.id);
        assertFalse(r.matchesSource);
    }

    @Test
    public void checkModeFlagsYotoCardsButNotBlanks() throws IOException {
        assertTrue(Copier.inspect(yotoCard(KAZOO, 2), null).yoto);
        assertFalse(Copier.inspect(FakeTag.ev1Small(3), null).yoto);
        assertFalse(Copier.inspect(redditPrepped(4), null).yoto);
        assertFalse(Copier.inspect(FakeTag.ntag213(5), null).yoto);
    }

    // ------------------------------------------------------------------ old links and empty cards

    @Test
    public void asksToUpdateACopyHoldingAnOlderLinkForTheSamePlaylist() throws IOException {
        // A copy made before the Flute card was linked again: same playlist, different code after the "?".
        FakeTag old = yotoCard("https://yoto.io/Fl8te?OldOldOldOldOldOldOldOldOld", 2);
        TestCards cards = cards().ours(old);
        Result ask = Copier.copy(source(FLUTE), old, NO_YES, cards);
        assertEquals(Outcome.ASK, ask.outcome);
        assertEquals(Why.OLD_LINK, ask.why);
        assertEquals("Fl8te", ask.otherId);
        assertEquals(0, old.writes);
        Result r = Copier.copy(source(FLUTE), old, EnumSet.of(Ask.OVERWRITE), cards);
        assertEquals(Outcome.COPIED, r.outcome);
        assertEquals(FLUTE, linkOn(old));
        assertNotNull(r.previous); // the old link is kept, so it can be put back
    }

    @Test
    public void copyingOntoAnEmptyCardKeepsNoPointlessBackup() throws IOException {
        for (FakeTag t : new FakeTag[]{FakeTag.ntag213(2), redditPrepped(3)}) {
            Result r = Copier.copy(source(FLUTE), t, ALL_YES, cards());
            assertEquals(Outcome.COPIED, r.outcome);
            assertNull(r.previous);
        }
    }

    @Test
    public void emptyLayoutsLookBlankButLeftoversDoNot() {
        assertTrue(CardLogic.looksBlank(new byte[48]));
        assertTrue(CardLogic.looksBlank(redditPrepped(2).area(4, 16)));
        assertTrue(CardLogic.looksBlank(FakeTag.ntag213(3).area(4, 40)));
        byte[] lockControlThenEmpty = new byte[48];
        System.arraycopy(new byte[]{0x01, 0x03, (byte) 0xA0, 0x10, 0x44, 0x03, 0x00, (byte) 0xFE}, 0,
                lockControlThenEmpty, 0, 8);
        assertTrue(CardLogic.looksBlank(lockControlThenEmpty));
        byte[] leftovers = FakeTag.ntag213(4).area(4, 16);
        leftovers[20] = 0x41;
        assertFalse(CardLogic.looksBlank(leftovers));
        assertFalse(CardLogic.looksBlank(yotoCard(FLUTE, 5).area(4, 16)));
    }

    // ------------------------------------------------------------------ writing a copy again

    @Test
    public void anExactCopyIsOnlyWrittenAgainWhenAskedAndThenEveryByteIsRewritten() throws IOException {
        Source s = source(FLUTE);
        FakeTag copy = FakeTag.ev1Small(2);
        TestCards cards = cards();
        assertEquals(Outcome.COPIED, Copier.copy(s, copy, NO_YES, cards).outcome); // made by Card Copier
        byte[] before = copy.mem.clone();
        int writes = copy.writes;

        Result same = Copier.copy(s, copy, NO_YES, cards);
        assertEquals(Outcome.ALREADY_COPY, same.outcome);
        assertEquals(writes, copy.writes);
        assertEquals(Compare.Link.SAME, same.compare.link);
        assertEquals(FLUTE.length(), same.compare.linkChars);
        assertEquals(Boolean.TRUE, same.compare.configSame); // the settings pages were read and compared too
        assertTrue(same.compare.identical());

        Result r = Copier.copy(s, copy, EnumSet.of(Ask.REWRITE), cards);
        assertEquals(Outcome.COPIED, r.outcome);
        assertTrue(r.rewritten);
        assertNull(r.previous); // nothing changed, so nothing to put back
        assertTrue(cards.kept.isEmpty());
        // Wiped (empty block, 11 pages, page 4), the advanced value, then the link (empty block, 11 pages, page 4).
        assertEquals(writes + 13 + 1 + 13, copy.writes);
        assertArrayEquals(before, copy.mem); // the same bytes, written again
    }

    @Test
    public void rewritingClearsLeftoverBytesAfterSavingThem() throws IOException {
        Source s = source(FLUTE);
        FakeTag t = FakeTag.ntag213(2); // bigger card: room for a stray byte after the link
        TestCards cards = cards();
        assertEquals(Outcome.COPIED, Copier.copy(s, t, EnumSet.of(Ask.CARD_TYPE), cards).outcome);
        t.mem[4 * 4 + 100] = 0x5A;
        Result same = Copier.copy(s, t, EnumSet.of(Ask.CARD_TYPE), cards);
        assertEquals(Outcome.ALREADY_COPY, same.outcome);
        assertEquals(1, same.compare.areaDiffs);

        Result r = Copier.copy(s, t, EnumSet.of(Ask.CARD_TYPE, Ask.REWRITE), cards);
        assertEquals(Outcome.COPIED, r.outcome);
        assertTrue(r.rewritten);
        assertNotNull(r.previous);
        assertArrayEquals(r.previous, cards.kept.get(uid(t)));
        assertEquals(0, t.mem[4 * 4 + 100]);
        assertEquals(FLUTE, linkOn(t));
        assertArrayEquals(new byte[]{(byte) 0xE1, 0x10, 0x12, 0x00}, t.page(3)); // setup untouched
    }

    // ------------------------------------------------------------------ copies Card Copier didn't make

    @Test
    public void anOlderLinkOnACardCardCopierDidNotMakeNeedsTheIsACopyYes() throws IOException {
        FakeTag old = yotoCard(FLUTE_OLD, 2); // a Flute copy made with NFC Tools before the relink
        byte[] before = old.mem.clone();
        TestCards cards = cards();
        Set<Ask> allButCopy = EnumSet.complementOf(EnumSet.of(Ask.IS_A_COPY));
        for (Set<Ask> yes : List.of(NO_YES, allButCopy)) {
            Result ask = Copier.copy(source(FLUTE), old, yes, cards);
            assertEquals(Outcome.ASK, ask.outcome);
            assertEquals(Ask.IS_A_COPY, ask.ask);
            assertEquals(Why.OLD_LINK, ask.why);
            assertEquals("Fl8te", ask.otherId);
            assertEquals(Compare.Link.NEW_CODE, ask.compare.link);
            assertEquals(26, ask.compare.codeChars);
            assertEquals(26, ask.compare.codeDiffs);
        }
        assertEquals(0, old.writes);
        assertTrue(cards.claims.isEmpty());

        Result r = Copier.copy(source(FLUTE), old, EnumSet.of(Ask.IS_A_COPY), cards);
        assertEquals(Outcome.COPIED, r.outcome);
        assertFalse(r.rewritten);
        assertEquals(FLUTE, linkOn(old));
        assertArrayEquals(java.util.Arrays.copyOfRange(before, 16, 64), cards.kept.get(uid(old))); // saved first
        assertEquals(Copier.RestoreOutcome.RESTORED, Copier.restore(old, cards.kept.get(uid(old)), cards));
        assertArrayEquals(before, old.mem); // and put back exactly
    }

    @Test
    public void anExactCopyCardCopierDidNotMakeIsRewrittenOnlyWithBothYeses() throws IOException {
        FakeTag copy = yotoCard(FLUTE, 2);
        TestCards cards = cards();
        Result ask = Copier.copy(source(FLUTE), copy, EnumSet.of(Ask.REWRITE), cards);
        assertEquals(Outcome.ASK, ask.outcome);
        assertEquals(Why.SAME_LINK, ask.why);
        assertEquals(Ask.IS_A_COPY, ask.ask);
        assertEquals(0, copy.writes);
        Result r = Copier.copy(source(FLUTE), copy, EnumSet.of(Ask.REWRITE, Ask.IS_A_COPY), cards);
        assertEquals(Outcome.COPIED, r.outcome);
        assertTrue(r.rewritten);
        assertEquals(FLUTE, linkOn(copy));
    }

    @Test
    public void whatsOnItIsSavedBeforeTheFirstWriteSoAPulledCardCanBePutBack() throws IOException {
        FakeTag old = yotoCard(FLUTE_OLD, 2);
        byte[] before = old.mem.clone();
        TestCards cards = cards();
        old.failAfterWrites = 2;
        try {
            Copier.copy(source(FLUTE), old, EnumSet.of(Ask.IS_A_COPY), cards);
            fail("expected the card to be lost");
        } catch (IOException expected) {
            // fine
        }
        assertEquals(Content.EMPTY, Copier.inspect(old, null).content); // left empty, never half-written
        old.failAfterWrites = -1;
        assertEquals(Copier.RestoreOutcome.RESTORED, Copier.restore(old, cards.kept.get(uid(old)), cards));
        assertArrayEquals(before, old.mem);
    }

    @Test
    public void anotherPlaylistOrALockedCardIsStillNeverWrittenWhateverIsSaid() throws IOException {
        FakeTag kazooMaster = yotoCard(KAZOO, 7);
        Result r = Copier.copy(source(FLUTE), kazooMaster, ALL_YES, cards());
        assertEquals(Outcome.REFUSED, r.outcome);
        assertEquals(Why.YOTO_CARD, r.why);
        assertEquals(Compare.Link.DIFFERENT, r.compare.link);
        // Locked, with the same playlist (a shop-bought card, say): refused too, before any question.
        FakeTag locked = yotoCard(FLUTE_OLD, 8);
        locked.mem[10] = (byte) 0xF0;
        locked.mem[11] = (byte) 0xFF;
        assertEquals(Why.YOTO_CARD, Copier.copy(source(FLUTE), locked, ALL_YES, cards()).why);
        assertEquals(0, kazooMaster.writes + locked.writes);
    }

    // ------------------------------------------------------------------ written like a brand-new card (1.2)

    /** The pages written, in order. */
    static List<Integer> pagesWritten(FakeTag t, int from) {
        List<Integer> out = new ArrayList<>();
        for (int i = from; i < t.log.size(); i++) {
            out.add(t.log.get(i)[0]);
        }
        return out;
    }

    @Test
    public void everyCopyWipesTheWholeCardThenWritesTheAdvancedValueThenTheLink() throws IOException {
        FakeTag old = yotoCard(KAZOO, 2);
        TestCards cards = cards().ours(old);
        Result r = Copier.copy(source(FLUTE), old, EnumSet.of(Ask.OVERWRITE), cards);
        assertEquals(Outcome.COPIED, r.outcome);
        assertTrue(r.wiped);
        assertTrue(r.setupWritten);
        List<Integer> expected = new ArrayList<>();
        expected.add(4); // wipe: empty block first, so a card pulled away reads as empty
        for (int p = 5; p <= 15; p++) {
            expected.add(p); // wipe: every other data page set to zero
        }
        expected.add(4); // wipe: page 4 zeroed last
        expected.add(3); // the advanced value, E1 10 06 00
        expected.add(4); // the link: empty block first again
        for (int p = 5; p <= 15; p++) {
            expected.add(p);
        }
        expected.add(4); // and page 4 last
        assertEquals(expected, pagesWritten(old, 0));
        // The wipe writes zeros (after the empty block), and the advanced value is exactly E1 10 06 00.
        for (int i = 1; i <= 12; i++) {
            int[] w = old.log.get(i);
            assertArrayEquals(new int[]{w[0], 0, 0, 0, 0}, w);
        }
        assertArrayEquals(new int[]{3, 0xE1, 0x10, 0x06, 0x00}, old.log.get(13));
        assertEquals(FLUTE, linkOn(old));
        assertArrayEquals(yotoCard(FLUTE, 9).area(3, 16), old.area(3, 16)); // same bytes as a fresh copy
    }

    @Test
    public void aNewBlankIsWipedBeforeItsAdvancedValueToo() throws IOException {
        FakeTag blank = FakeTag.ev1Small(2);
        blank.mem[4 * 4 + 30] = 0x7A; // something left over in the data area
        Result r = Copier.copy(source(FLUTE), blank, NO_YES, cards());
        assertEquals(Outcome.COPIED, r.outcome);
        assertTrue(r.setUp);
        assertTrue(r.setupWritten);
        assertEquals(Integer.valueOf(3), pagesWritten(blank, 0).get(13)); // after the 13 wipe writes
        assertArrayEquals(yotoCard(FLUTE, 9).area(3, 16), blank.area(3, 16));
    }

    @Test
    public void nothingIsLeftAfterTheLinkOnABiggerCard() throws IOException {
        FakeTag t = FakeTag.ntag213(2); // set up as sold (E1 10 12 00), room for 144 bytes
        TestCards cards = cards();
        for (int i = 60; i < 144; i++) {
            t.mem[4 * 4 + i] = (byte) 0x5A; // old bytes well past where the link ends
        }
        t.set(4, 0x03, 0x00, 0xFE, 0x00);
        Result r = Copier.copy(source(FLUTE), t, EnumSet.of(Ask.CARD_TYPE, Ask.OVERWRITE), cards);
        assertEquals(Outcome.COPIED, r.outcome);
        byte[] area = t.area(4, 40);
        byte[] link = CardLogic.buildArea(CardLogic.uriMessage(FLUTE), 48);
        assertArrayEquals(link, java.util.Arrays.copyOf(area, 48));
        for (int i = 48; i < 144; i++) {
            assertEquals("byte " + i, 0, area[i]);
        }
    }

    @Test
    public void aDifferentValidAdvancedValueIsCheckedButNeverWrittenOver() throws IOException {
        // A Yoto-type card given NFC Tools' value for a bigger chip (E1 10 12 00). Writing can only add bits to the
        // write-once page, so writing E1 10 06 00 over it would make E1 10 16 00 and spoil it.
        FakeTag t = FakeTag.ev1Small(2);
        t.set(3, 0xE1, 0x10, 0x12, 0x00);
        Result r = Copier.copy(source(FLUTE), t, EnumSet.of(Ask.ODD_SETUP), cards());
        assertEquals(Outcome.COPIED, r.outcome);
        assertFalse(r.setupWritten);
        assertFalse(pagesWritten(t, 0).contains(3));
        assertArrayEquals(new byte[]{(byte) 0xE1, 0x10, 0x12, 0x00}, t.page(3));
        assertEquals(FLUTE, linkOn(t));
    }

    @Test
    public void aLockedAdvancedValueIsNeverWrittenAgain() throws IOException {
        FakeTag t = redditPrepped(2);
        t.mem[10] = 0x08; // the advanced value's page is locked; the data pages aren't
        Result r = Copier.copy(source(FLUTE), t, NO_YES, cards());
        assertEquals(Outcome.COPIED, r.outcome);
        assertFalse(r.setupWritten);
        assertFalse(pagesWritten(t, 0).contains(3));
        assertEquals(FLUTE, linkOn(t));
    }

    @Test
    public void aCardPulledAwayMidWipeIsLeftEmptyAndCanBePutBack() throws IOException {
        FakeTag old = yotoCard(KAZOO, 2);
        byte[] before = old.mem.clone();
        TestCards cards = cards().ours(old);
        old.failAfterWrites = 6; // part way through the wipe
        try {
            Copier.copy(source(FLUTE), old, EnumSet.of(Ask.OVERWRITE), cards);
            fail("expected the card to be lost");
        } catch (IOException expected) {
            // fine
        }
        assertEquals(Content.EMPTY, Copier.inspect(old, null).content);
        old.failAfterWrites = -1;
        assertEquals(Copier.RestoreOutcome.RESTORED, Copier.restore(old, cards.kept.get(uid(old)), cards));
        assertArrayEquals(before, old.mem);
    }

    @Test
    public void theWipeNeverTouchesTheSourceAProtectedCardOrSomeoneElsesYotoCard() throws IOException {
        Source s = source(FLUTE);
        FakeTag kazooMaster = yotoCard(KAZOO, 7);
        FakeTag guarded = FakeTag.ev1Small(8);
        TestCards cards = cards().protect(guarded);
        assertEquals(Outcome.REFUSED, Copier.copy(s, kazooMaster, ALL_YES, cards).outcome);
        assertEquals(Outcome.REFUSED, Copier.copy(s, guarded, ALL_YES, cards).outcome);
        FakeTag sameCard = yotoCard(FLUTE, 1); // the source itself, tapped again as the destination
        assertEquals(Outcome.IS_SOURCE, Copier.copy(s, sameCard, ALL_YES, cards).outcome);
        assertEquals(0, kazooMaster.writes + guarded.writes + sameCard.writes);
    }
}
