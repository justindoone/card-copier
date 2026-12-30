package home.cardcopier;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Byte-level rules for NFC Forum Type 2 cards (the MIFARE Ultralight family and NTAG) and for Yoto playlist links.
 * Pure Java with no Android code, so it can be unit-tested on a computer.
 *
 * Card layout (4-byte pages): pages 0-1 serial number, page 2 lock bits (bytes 2-3), page 3 the "setup" header
 * (capability container, E1 10 ss 00 where ss = data bytes / 8; writable only once), page 4 onwards the data area,
 * which holds an NDEF message wrapped in a TLV: 03 len message... FE.
 */
final class CardLogic {
    private CardLogic() {
    }

    // ------------------------------------------------------------------ chips

    /** How well a kind of card works as a Yoto copy. */
    enum Fit {
        /** The kind Yoto's own cards use (MIFARE Ultralight / Ultralight EV1, 48 bytes). */
        GOOD,
        /** Might work, not tested with Yoto players. */
        UNTESTED,
        /** Known not to work without a workaround (128-byte Ultralight EV1). */
        BAD
    }

    static final class Chip {
        final String name;
        /** Physical size of the data area in bytes, from page 4. */
        final int userBytes;
        /** Byte 2 of the setup header for this chip (data area size / 8). */
        final int ccSize;
        final Fit fit;
        /** Page whose byte 3 is AUTH0 (first password-protected page), or -1 if not applicable. */
        final int cfgPage;

        Chip(String name, int userBytes, int ccSize, Fit fit, int cfgPage) {
            this.name = name;
            this.userBytes = userBytes;
            this.ccSize = ccSize;
            this.fit = fit;
            this.cfgPage = cfgPage;
        }

        /** Data area the setup header declares for this chip. */
        int dataBytes() {
            return ccSize * 8;
        }
    }

    /**
     * Works out the kind of card from its GET_VERSION reply (8 bytes), or from Android's hint when the card doesn't
     * answer GET_VERSION (the original MIFARE Ultralight and Ultralight C). Returns null for cards we don't know.
     */
    static Chip identify(byte[] version, boolean ultralightC) {
        if (version == null) {
            if (ultralightC) {
                return new Chip("MIFARE Ultralight C", 144, 0x12, Fit.UNTESTED, -1);
            }
            return new Chip("MIFARE Ultralight (48-byte)", 48, 0x06, Fit.GOOD, -1);
        }
        if (version.length < 8 || version[1] != 0x04) {
            return null; // not NXP
        }
        int type = version[2] & 0xFF;
        int size = version[6] & 0xFF;
        if (type == 0x03) { // MIFARE Ultralight EV1
            if (size == 0x0B) {
                return new Chip("MIFARE Ultralight EV1 (48-byte)", 48, 0x06, Fit.GOOD, 0x10);
            }
            if (size == 0x0E) {
                return new Chip("MIFARE Ultralight EV1 (128-byte)", 128, 0x10, Fit.BAD, 0x25);
            }
        } else if (type == 0x04) { // NTAG
            switch (size) {
                case 0x0B:
                    return new Chip("NTAG210", 48, 0x06, Fit.UNTESTED, 0x10);
                case 0x0E:
                    return new Chip("NTAG212", 128, 0x10, Fit.UNTESTED, 0x25);
                case 0x0F:
                    return new Chip("NTAG213", 144, 0x12, Fit.UNTESTED, 0x29);
                case 0x11:
                    return new Chip("NTAG215", 504, 0x3E, Fit.UNTESTED, 0x83);
                case 0x13:
                    return new Chip("NTAG216", 888, 0x6D, Fit.UNTESTED, 0xE3);
                default:
                    break;
            }
        }
        return null;
    }

    // ------------------------------------------------------------------ setup header and locks

    enum Setup {
        /** Never set up: all zeros (a new blank). */
        BLANK,
        /** Set up and writable. */
        OK,
        /** Set up but marked read-only. */
        READ_ONLY,
        /** Holds something that isn't a valid setup header; can't be fixed because the page is write-once. */
        BAD
    }

    static Setup setupState(byte[] cc) {
        if (cc[0] == 0 && cc[1] == 0 && cc[2] == 0 && cc[3] == 0) {
            return Setup.BLANK;
        }
        if ((cc[0] & 0xFF) != 0xE1 || (cc[1] & 0xF0) != 0x10 || cc[2] == 0) {
            return Setup.BAD;
        }
        if (cc[3] != 0x00) {
            return Setup.READ_ONLY;
        }
        return Setup.OK;
    }

    static int setupDataBytes(byte[] cc) {
        return (cc[2] & 0xFF) * 8;
    }

    /** The setup header ("advanced value" page 3) for a chip: E1 10 size 00. */
    static byte[] setupFor(Chip chip) {
        return new byte[]{(byte) 0xE1, 0x10, (byte) chip.ccSize, 0x00};
    }

    /** True if any of data pages 4-15 is permanently locked (static lock bits in page 2, bytes 2-3). */
    static boolean dataLocked(byte[] page2) {
        return (page2[2] & 0xF0) != 0 || page2[3] != 0;
    }

    /** True if the setup page (3) is locked. */
    static boolean setupLocked(byte[] page2) {
        return (page2[2] & 0x08) != 0;
    }

    // ------------------------------------------------------------------ TLVs in the data area

    enum Content {
        /** No NDEF data (blank or only padding). */
        NOTHING,
        /** An NDEF block with no link (e.g. after the "advanced value" prep or an erase). */
        EMPTY,
        /** An NDEF message with something in it. */
        MESSAGE,
        /** Data that doesn't add up (e.g. an interrupted write). */
        DAMAGED
    }

    static final class Found {
        final Content content;
        final byte[] message;

        Found(Content content, byte[] message) {
            this.content = content;
            this.message = message;
        }
    }

    /** Finds the NDEF message in the data area (bytes from page 4). */
    static Found findNdef(byte[] d) {
        int i = 0;
        while (i < d.length) {
            int t = d[i] & 0xFF;
            if (t == 0x00) { // NULL TLV (padding)
                i++;
                continue;
            }
            if (t == 0xFE) { // terminator
                return new Found(Content.NOTHING, null);
            }
            if (i + 1 >= d.length) {
                return new Found(Content.DAMAGED, null);
            }
            int len = d[i + 1] & 0xFF;
            int hdr = 2;
            if (len == 0xFF) {
                if (i + 3 >= d.length) {
                    return new Found(Content.DAMAGED, null);
                }
                len = ((d[i + 2] & 0xFF) << 8) | (d[i + 3] & 0xFF);
                hdr = 4;
            }
            int start = i + hdr;
            int end = start + len;
            if (end > d.length) {
                return new Found(Content.DAMAGED, null);
            }
            if (t == 0x03) {
                byte[] m = Arrays.copyOfRange(d, start, end);
                if (len == 0 || isEmptyMessage(m)) {
                    return new Found(Content.EMPTY, m);
                }
                return new Found(Content.MESSAGE, m);
            }
            i = end; // lock control, memory control or proprietary TLV: skip
        }
        return new Found(Content.NOTHING, null);
    }

    /**
     * Index just after the terminator block (FE), walking the blocks from the start of the data area; -1 if there's
     * no terminator or the blocks don't add up.
     */
    static int tlvEnd(byte[] d) {
        int i = 0;
        while (i < d.length) {
            int t = d[i] & 0xFF;
            if (t == 0x00) {
                i++;
                continue;
            }
            if (t == 0xFE) {
                return i + 1;
            }
            if (i + 1 >= d.length) {
                return -1;
            }
            int len = d[i + 1] & 0xFF;
            int hdr = 2;
            if (len == 0xFF) {
                if (i + 3 >= d.length) {
                    return -1;
                }
                len = ((d[i + 2] & 0xFF) << 8) | (d[i + 3] & 0xFF);
                hdr = 4;
            }
            int end = i + hdr + len;
            if (end > d.length) {
                return -1;
            }
            i = end;
        }
        return -1;
    }

    /**
     * True if the data area holds no link and nothing left over: all zeros, or just an empty link block as a new or
     * wiped card has (including NFC Tools' and the Reddit guide's empty versions).
     */
    static boolean looksBlank(byte[] d) {
        Content c = findNdef(d).content;
        if ((c != Content.NOTHING && c != Content.EMPTY) || mentionsYoto(d)) {
            return false;
        }
        int used = usedBytes(d);
        int end = tlvEnd(d);
        return end < 0 ? used == 0 : used <= end;
    }

    /**
     * Lays out a message for the data area: 03 len message FE, zero-padded to whole pages.
     * Returns null if it doesn't fit in {@code dataBytes}. The terminator is left out only when the message fills
     * the area exactly.
     */
    static byte[] buildArea(byte[] message, int dataBytes) {
        int hdr = message.length < 0xFF ? 2 : 4;
        int need = hdr + message.length;
        if (need > dataBytes) {
            return null;
        }
        boolean terminator = need < dataBytes;
        int total = need + (terminator ? 1 : 0);
        byte[] out = new byte[(total + 3) / 4 * 4];
        out[0] = 0x03;
        if (hdr == 2) {
            out[1] = (byte) message.length;
        } else {
            out[1] = (byte) 0xFF;
            out[2] = (byte) (message.length >> 8);
            out[3] = (byte) message.length;
        }
        System.arraycopy(message, 0, out, hdr, message.length);
        if (terminator) {
            out[need] = (byte) 0xFE;
        }
        return out;
    }

    /** Index just after the last non-zero byte (0 if all zero). */
    static int usedBytes(byte[] d) {
        for (int i = d.length - 1; i >= 0; i--) {
            if (d[i] != 0) {
                return i + 1;
            }
        }
        return 0;
    }

    // ------------------------------------------------------------------ NDEF records and Yoto links

    /** True for a message with no content: zero length, or a single record of type "empty". */
    static boolean isEmptyMessage(byte[] m) {
        return m.length == 0 || (m[0] & 0x07) == 0x00;
    }

    private static final String[] PREFIXES = {
        "", "http://www.", "https://www.", "http://", "https://", "tel:", "mailto:", "ftp://anonymous:anonymous@",
        "ftp://ftp.", "ftps://", "sftp://", "smb://", "nfs://", "ftp://", "dav://", "news:", "telnet://", "imap:",
        "rtsp://", "urn:", "pop:", "sip:", "sips:", "tftp:", "btspp://", "btl2cap://", "btgoep://", "tcpobex://",
        "irdaobex://", "file://", "urn:epc:id:", "urn:epc:tag:", "urn:epc:pat:", "urn:epc:raw:", "urn:epc:", "urn:nfc:",
    };

    /** The link in the message's first record, if that record is a URI record; otherwise null. */
    static String uriOf(byte[] m) {
        if (m == null || m.length < 3) {
            return null;
        }
        int h = m[0] & 0xFF;
        int tnf = h & 0x07;
        boolean shortRecord = (h & 0x10) != 0;
        boolean hasId = (h & 0x08) != 0;
        int p = 1;
        int typeLen = m[p++] & 0xFF;
        long payLen;
        if (shortRecord) {
            payLen = m[p++] & 0xFF;
        } else {
            if (p + 4 > m.length) {
                return null;
            }
            payLen = ((m[p] & 0xFFL) << 24) | ((m[p + 1] & 0xFF) << 16) | ((m[p + 2] & 0xFF) << 8) | (m[p + 3] & 0xFF);
            p += 4;
        }
        int idLen = 0;
        if (hasId) {
            if (p >= m.length) {
                return null;
            }
            idLen = m[p++] & 0xFF;
        }
        if (p + typeLen + idLen + payLen > m.length || tnf != 0x01 || typeLen != 1 || m[p] != 'U' || payLen < 1) {
            return null;
        }
        p += typeLen + idLen;
        int code = m[p] & 0xFF;
        if (code >= PREFIXES.length) {
            return null;
        }
        return PREFIXES[code] + new String(m, p + 1, (int) payLen - 1, StandardCharsets.UTF_8);
    }

    private static final Pattern YOTO = Pattern.compile("^https://yoto\\.io/([A-Za-z0-9]{4,12})\\?[!-~]+$");

    /** The playlist ID in a Yoto card link (https://yoto.io/ID?token), or null if it isn't one. */
    static String yotoId(String uri) {
        if (uri == null) {
            return null;
        }
        Matcher m = YOTO.matcher(uri);
        return m.matches() ? m.group(1) : null;
    }

    /**
     * True if the word "yoto" (any case) appears anywhere in the bytes. A backstop that doesn't depend on making
     * sense of the card's layout: a Yoto card always has its yoto.io link written out in plain letters.
     */
    static boolean mentionsYoto(byte[] d) {
        for (int i = 0; i + 4 <= d.length; i++) {
            if ((d[i] | 0x20) == 'y' && (d[i + 1] | 0x20) == 'o' && (d[i + 2] | 0x20) == 't'
                    && (d[i + 3] | 0x20) == 'o') {
                return true;
            }
        }
        return false;
    }

    /** A one-record NDEF message holding a link (used by tests and nothing else). */
    static byte[] uriMessage(String uri) {
        int code = 0;
        for (int c = 1; c < PREFIXES.length; c++) {
            if (uri.startsWith(PREFIXES[c]) && PREFIXES[c].length() > PREFIXES[code].length()) {
                code = c;
            }
        }
        byte[] rest = uri.substring(PREFIXES[code].length()).getBytes(StandardCharsets.UTF_8);
        byte[] m = new byte[4 + 1 + rest.length];
        m[0] = (byte) 0xD1; // first+last record, short, well-known type
        m[1] = 1;
        m[2] = (byte) (1 + rest.length);
        m[3] = 'U';
        m[4] = (byte) code;
        System.arraycopy(rest, 0, m, 5, rest.length);
        return m;
    }

    static String hex(byte[] b) {
        StringBuilder s = new StringBuilder();
        for (byte x : b) {
            s.append(String.format("%02X", x & 0xFF));
        }
        return s.toString();
    }

    static byte[] unhex(String s) {
        byte[] out = new byte[s.length() / 2];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16);
        }
        return out;
    }

    static byte[] slice(byte[] b, int from, int to) {
        return Arrays.copyOfRange(b, from, to);
    }
}
