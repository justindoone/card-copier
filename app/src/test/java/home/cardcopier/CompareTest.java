package home.cardcopier;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

import org.junit.Test;

public class CompareTest {
    static Compare.Snapshot snap(FakeTag t) throws IOException {
        return Copier.inspect(Copier.readOnly(t), null).snap;
    }

    @Test
    public void aCardCopierCopyMatchesItsSourceInEveryByteButTheSerialNumber() throws IOException {
        FakeTag master = CopierTest.yotoCard(CopierTest.FLUTE, 1);
        Copier.Source s = Copier.readSource(master).source;
        FakeTag copy = FakeTag.ev1Small(2);
        Copier.copy(s, copy, CopierTest.NO_YES, CopierTest.cards());
        Compare.Result r = Compare.of(snap(master), snap(copy));
        assertFalse(r.sameCard);
        assertEquals(Compare.Link.SAME, r.link);
        assertEquals(48, r.linkChars);
        assertEquals(48, r.areaBytes);
        assertEquals(0, r.areaDiffs);
        assertTrue(r.setupSame);
        assertTrue(r.locksSame);
        assertEquals(Boolean.TRUE, r.configSame);
        assertEquals(Boolean.TRUE, r.kindSame);
        assertTrue(r.identical());
        assertTrue(Compare.of(s.snap, snap(copy)).identical()); // the source's own snapshot agrees
    }

    @Test
    public void aNewCodeForTheSamePlaylistIsSpottedAndCounted() throws IOException {
        String nearlyFlute = "https://yoto.io/Fl8te?AbCdEfGhIjKlMnOpQrStUvWx99";
        Compare.Result r = Compare.of(snap(CopierTest.yotoCard(CopierTest.FLUTE, 1)),
                snap(CopierTest.yotoCard(nearlyFlute, 2)));
        assertEquals(Compare.Link.NEW_CODE, r.link);
        assertEquals(26, r.codeChars);
        assertEquals(2, r.codeDiffs);
        assertEquals(2, r.areaDiffs);
        assertFalse(r.writableSame());
    }

    @Test
    public void theSameLinkStoredWithDifferentBytesIsSpotted() throws IOException {
        // The same link spelled out in full, without the one-byte "https://" shorthand most apps use.
        byte[] text = CopierTest.FLUTE.getBytes(StandardCharsets.US_ASCII);
        byte[] longhand = new byte[5 + text.length];
        longhand[0] = (byte) 0xD1;
        longhand[1] = 1;
        longhand[2] = (byte) (1 + text.length);
        longhand[3] = 'U';
        longhand[4] = 0x00;
        System.arraycopy(text, 0, longhand, 5, text.length);
        FakeTag ntag = FakeTag.ntag213(2); // too long for a 48-byte card
        ntag.load(4, CardLogic.buildArea(longhand, 144));
        Compare.Result r = Compare.of(snap(CopierTest.yotoCard(CopierTest.FLUTE, 1)), snap(ntag));
        assertEquals(Compare.Link.SAME_TEXT, r.link);
        assertEquals(48, r.linkChars);
        assertEquals(Boolean.FALSE, r.kindSame);
        assertFalse(r.setupSame);
    }

    @Test
    public void otherPlaylistsAndMissingLinks() throws IOException {
        Compare.Snapshot flute = snap(CopierTest.yotoCard(CopierTest.FLUTE, 1));
        assertEquals(Compare.Link.DIFFERENT, Compare.of(flute, snap(CopierTest.yotoCard(CopierTest.KAZOO, 2))).link);
        assertEquals(Compare.Link.ONLY_ONE, Compare.of(flute, snap(CopierTest.redditPrepped(3))).link);
        Compare.Result blanks = Compare.of(snap(FakeTag.ev1Small(4)), snap(FakeTag.ev1Small(5)));
        assertEquals(Compare.Link.NEITHER, blanks.link);
        assertTrue(blanks.identical());
    }

    @Test
    public void settingsLockBitsAndKindOfChipAreComparedToo() throws IOException {
        FakeTag a = CopierTest.yotoCard(CopierTest.FLUTE, 1);
        assertTrue(Compare.of(snap(a), snap(a)).sameCard);

        FakeTag settings = CopierTest.yotoCard(CopierTest.FLUTE, 2);
        settings.mem[0x10 * 4 + 3] = 0x30; // a different password start page
        Compare.Result r = Compare.of(snap(a), snap(settings));
        assertEquals(Compare.Link.SAME, r.link);
        assertEquals(Boolean.FALSE, r.configSame);
        assertFalse(r.writableSame());

        FakeTag locks = CopierTest.yotoCard(CopierTest.FLUTE, 3);
        locks.mem[10] = 0x10; // page 4 locked
        Compare.Result l = Compare.of(snap(a), snap(locks));
        assertFalse(l.locksSame);
        assertFalse(l.writableSame());

        FakeTag big = FakeTag.ev1Big(4);
        big.set(3, 0xE1, 0x10, 0x10, 0x00);
        big.load(4, CardLogic.buildArea(CardLogic.uriMessage(CopierTest.FLUTE), 128));
        Compare.Result k = Compare.of(snap(a), snap(big));
        assertEquals(Compare.Link.SAME, k.link);
        assertEquals(Boolean.FALSE, k.kindSame);
        assertFalse(k.setupSame);
        assertFalse(k.identical());
    }
}
