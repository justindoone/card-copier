package home.cardcopier;

import android.nfc.Tag;
import android.nfc.tech.MifareUltralight;
import android.nfc.tech.NfcA;

import java.io.Closeable;
import java.io.IOException;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

/** {@link TagIo} on a real card, through Android's MifareUltralight (or plain NfcA) access. */
final class AndroidTagIo implements TagIo, Closeable {
    /** Cards seen not to answer GET_VERSION (asking again can drop the connection). */
    private static final Set<String> NO_GET_VERSION = Collections.synchronizedSet(new HashSet<>());

    private final MifareUltralight mfu;
    private final NfcA nfca;
    private final byte[] uid;

    private AndroidTagIo(Tag tag, MifareUltralight mfu, NfcA nfca) {
        this.mfu = mfu;
        this.nfca = nfca;
        this.uid = tag.getId();
    }

    /** Null if the card isn't the Type 2 kind (MIFARE Ultralight / NTAG). */
    static AndroidTagIo open(Tag tag) throws IOException {
        MifareUltralight m = MifareUltralight.get(tag);
        NfcA a = m == null ? NfcA.get(tag) : null;
        if (m == null && a == null) {
            return null;
        }
        if (a != null && (a.getSak() & 0x7F) != 0x00) {
            return null; // NfcA but not Type 2 (e.g. MIFARE Classic, DESFire)
        }
        AndroidTagIo io = new AndroidTagIo(tag, m, a);
        io.connect();
        return io;
    }

    static String uidHex(Tag tag) {
        return CardLogic.hex(tag.getId());
    }

    private void connect() throws IOException {
        if (mfu != null) {
            mfu.connect();
            mfu.setTimeout(1500);
        } else {
            nfca.connect();
            nfca.setTimeout(1500);
        }
    }

    private byte[] transceive(byte[] cmd) throws IOException {
        return mfu != null ? mfu.transceive(cmd) : nfca.transceive(cmd);
    }

    @Override
    public byte[] uid() {
        return uid.clone();
    }

    @Override
    public byte[] read4(int page) throws IOException {
        if (mfu != null) {
            return mfu.readPages(page);
        }
        byte[] r = nfca.transceive(new byte[]{0x30, (byte) page});
        if (r == null || r.length < 16) {
            throw new IOException("Short read");
        }
        return Arrays.copyOf(r, 16);
    }

    @Override
    public void write(int page, byte[] four) throws IOException {
        if (mfu != null) {
            mfu.writePage(page, four);
            return;
        }
        byte[] r = nfca.transceive(new byte[]{(byte) 0xA2, (byte) page, four[0], four[1], four[2], four[3]});
        if (r != null && r.length == 1 && (r[0] & 0x0F) != 0x0A) {
            throw new IOException("Card refused the write");
        }
    }

    @Override
    public byte[] getVersion() {
        String key = CardLogic.hex(uid);
        if (NO_GET_VERSION.contains(key)) {
            return null;
        }
        try {
            byte[] r = transceive(new byte[]{0x60});
            if (r != null && r.length >= 8) {
                return Arrays.copyOf(r, 8);
            }
        } catch (IOException e) {
            // The oldest Ultralight cards don't support it.
        }
        NO_GET_VERSION.add(key);
        try { // the card may have dropped back to idle after refusing the command
            close();
            connect();
        } catch (IOException e) {
            // The next read will fail and the person is asked to tap again; next time we skip GET_VERSION.
        }
        return null;
    }

    @Override
    public boolean isUltralightC() {
        return mfu != null && mfu.getType() == MifareUltralight.TYPE_ULTRALIGHT_C;
    }

    @Override
    public void close() {
        try {
            if (mfu != null) {
                mfu.close();
            } else {
                nfca.close();
            }
        } catch (IOException ignored) {
            // nothing to do
        }
    }
}
