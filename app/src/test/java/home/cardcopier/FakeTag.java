package home.cardcopier;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** A simulated Type 2 card that behaves like the real chips where it matters for copying. */
final class FakeTag implements TagIo {
    final byte[] mem;
    final int pages;
    final byte[] uid;
    final byte[] version;
    final boolean ultralightC;
    final int cfgPage;

    int writes = 0;
    /** Every write that reached the card, in order: the page, then the four bytes. */
    final List<int[]> log = new ArrayList<>();
    /** Throw "tag lost" once this many writes have happened (simulates pulling the card away). -1 = never. */
    int failAfterWrites = -1;
    /** Writes to this page are silently lost (simulates a bad write). -1 = none. */
    int stuckPage = -1;
    int getVersionCalls = 0;
    int reads = 0;

    private FakeTag(int pages, int serial, byte[] version, boolean ultralightC, int cfgPage) {
        this.pages = pages;
        this.mem = new byte[pages * 4];
        this.uid = new byte[]{0x04, 0x11, 0x22, 0x33, 0x44, 0x55, (byte) serial};
        this.version = version;
        this.ultralightC = ultralightC;
        this.cfgPage = cfgPage;
        mem[0] = uid[0];
        mem[1] = uid[1];
        mem[2] = uid[2];
        mem[3] = (byte) (0x88 ^ uid[0] ^ uid[1] ^ uid[2]);
        System.arraycopy(uid, 3, mem, 4, 4);
        mem[8] = (byte) (uid[3] ^ uid[4] ^ uid[5] ^ uid[6]);
        mem[9] = 0x48;
        if (cfgPage >= 0) {
            mem[cfgPage * 4 + 3] = (byte) 0xFF; // AUTH0: no password
        }
    }

    static FakeTag ev1Small(int serial) {
        return new FakeTag(20, serial, new byte[]{0x00, 0x04, 0x03, 0x01, 0x01, 0x00, 0x0B, 0x03}, false, 0x10);
    }

    static FakeTag ev1Big(int serial) {
        return new FakeTag(41, serial, new byte[]{0x00, 0x04, 0x03, 0x01, 0x01, 0x00, 0x0E, 0x03}, false, 0x25);
    }

    /** NTAG213 as sold: already set up (E1 10 12 00) with an empty link block. */
    static FakeTag ntag213(int serial) {
        FakeTag t = new FakeTag(45, serial, new byte[]{0x00, 0x04, 0x04, 0x02, 0x01, 0x00, 0x0F, 0x03}, false, 0x29);
        t.set(3, 0xE1, 0x10, 0x12, 0x00);
        t.set(4, 0x03, 0x00, 0xFE, 0x00);
        return t;
    }

    /** The oldest MIFARE Ultralight: 16 pages, no GET_VERSION. */
    static FakeTag ultralight(int serial) {
        return new FakeTag(16, serial, null, false, -1);
    }

    void set(int page, int... b) {
        for (int i = 0; i < 4; i++) {
            mem[page * 4 + i] = (byte) b[i];
        }
    }

    void load(int page, byte[] bytes) {
        System.arraycopy(bytes, 0, mem, page * 4, bytes.length);
    }

    byte[] page(int p) {
        return Arrays.copyOfRange(mem, p * 4, p * 4 + 4);
    }

    byte[] area(int from, int to) {
        return Arrays.copyOfRange(mem, from * 4, to * 4);
    }

    @Override
    public byte[] uid() {
        return uid.clone();
    }

    @Override
    public byte[] read4(int page) throws IOException {
        reads++;
        if (page < 0 || page >= pages) {
            throw new IOException("NAK read " + page);
        }
        byte[] out = new byte[16];
        for (int i = 0; i < 16; i++) {
            out[i] = mem[(page * 4 + i) % mem.length]; // rolls over at the end, like real chips
        }
        return out;
    }

    @Override
    public void write(int page, byte[] d) throws IOException {
        if (failAfterWrites >= 0 && writes >= failAfterWrites) {
            throw new IOException("Tag was lost");
        }
        writes++;
        log.add(new int[]{page, d[0] & 0xFF, d[1] & 0xFF, d[2] & 0xFF, d[3] & 0xFF});
        if (page < 3 || page >= pages) {
            throw new IOException("NAK write " + page);
        }
        if (page == 3) { // setup header: write-once bits (OR), unless locked
            if ((mem[10] & 0x08) != 0) {
                throw new IOException("NAK setup locked");
            }
            for (int i = 0; i < 4; i++) {
                mem[12 + i] |= d[i];
            }
            return;
        }
        if (page <= 15 && locked(page)) {
            throw new IOException("NAK locked page " + page);
        }
        if (cfgPage >= 0 && page >= (mem[cfgPage * 4 + 3] & 0xFF)) {
            throw new IOException("NAK password-protected page " + page);
        }
        if (page == stuckPage) {
            return;
        }
        System.arraycopy(d, 0, mem, page * 4, 4);
    }

    private boolean locked(int page) {
        return page <= 7 ? ((mem[10] >> page) & 1) != 0 : ((mem[11] >> (page - 8)) & 1) != 0;
    }

    @Override
    public byte[] getVersion() {
        getVersionCalls++;
        return version == null ? null : version.clone();
    }

    @Override
    public boolean isUltralightC() {
        return ultralightC;
    }
}
