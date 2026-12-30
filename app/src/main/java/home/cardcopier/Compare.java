package home.cardcopier;

import java.util.Arrays;

/**
 * Compares two cards byte for byte: everything a phone can read off them, not just which playlist they hold.
 * Pure Java, so it can be unit-tested. A snapshot holds the card's playlist link, which anyone could use to play the
 * playlist, so snapshots are only ever kept in memory.
 */
final class Compare {
    private Compare() {
    }

    /** What was read off one card. Parts that couldn't be read are null. */
    static final class Snapshot {
        /** Serial number: set at the factory, different on every chip, and no app can write it. */
        final byte[] uid;
        /** Pages 0-3: serial number, lock bits (page 2, bytes 2-3) and the setup header (page 3). */
        final byte[] head;
        /** The data area from page 4, as much of it as was read. */
        final byte[] area;
        /** GET_VERSION reply: which kind of chip it is. Null if the card doesn't answer it. */
        final byte[] version;
        /** The two settings pages (where password protection starts, access bits). Null if none or unreadable. */
        final byte[] config;

        Snapshot(byte[] uid, byte[] head, byte[] area, byte[] version, byte[] config) {
            this.uid = uid;
            this.head = head;
            this.area = area;
            this.version = version;
            this.config = config;
        }

        /** The NDEF message (the link and how it's stored), or null if there isn't one with something in it. */
        byte[] message() {
            CardLogic.Found f = CardLogic.findNdef(area);
            return f.content == CardLogic.Content.MESSAGE ? f.message : null;
        }
    }

    enum Link {
        /** The same link, stored with the same bytes. */
        SAME,
        /** The same link when read out, but stored with different bytes (say, written by a different app). */
        SAME_TEXT,
        /** The same Yoto playlist, but the code after the "?" is different. */
        NEW_CODE,
        /** Different links. */
        DIFFERENT,
        /** Only one of the two cards has a link. */
        ONLY_ONE,
        /** Neither card has a link. */
        NEITHER
    }

    static final class Result {
        /** Both snapshots are of the same card (same serial number). */
        boolean sameCard;
        Link link;
        /** Characters in the link (SAME and SAME_TEXT). */
        int linkChars;
        /** Characters in the code after the "?", and how many of them are different (NEW_CODE). */
        int codeChars;
        int codeDiffs;
        /** Bytes compared in the data area, and how many of them differ. */
        int areaBytes;
        int areaDiffs;
        /** The setup header (the "advanced value", page 3) is the same. */
        boolean setupSame;
        /** The lock bits (page 2) are the same. */
        boolean locksSame;
        /** Password and access settings; null if either card's couldn't be read or it has none. */
        Boolean configSame;
        /** Kind of chip; null if either card didn't say. */
        Boolean kindSame;

        /** Every byte a phone can write is the same. */
        boolean writableSame() {
            return areaDiffs == 0 && setupSame && locksSame && !Boolean.FALSE.equals(configSame);
        }

        /** The same in everything that can be read, except the factory-set serial numbers. */
        boolean identical() {
            return writableSame() && !Boolean.FALSE.equals(kindSame);
        }
    }

    static Result of(Snapshot a, Snapshot b) {
        Result r = new Result();
        r.sameCard = Arrays.equals(a.uid, b.uid);

        byte[] ma = a.message();
        byte[] mb = b.message();
        if (ma == null && mb == null) {
            r.link = Link.NEITHER;
        } else if (ma == null || mb == null) {
            r.link = Link.ONLY_ONE;
        } else {
            String la = CardLogic.uriOf(ma);
            String lb = CardLogic.uriOf(mb);
            String ia = CardLogic.yotoId(la);
            String ib = CardLogic.yotoId(lb);
            if (Arrays.equals(ma, mb)) {
                r.link = Link.SAME;
                r.linkChars = la != null ? la.length() : 0;
            } else if (la != null && la.equals(lb)) {
                r.link = Link.SAME_TEXT;
                r.linkChars = la.length();
            } else if (ia != null && ia.equals(ib)) {
                r.link = Link.NEW_CODE;
                String ca = la.substring(la.indexOf('?') + 1);
                String cb = lb.substring(lb.indexOf('?') + 1);
                int shorter = Math.min(ca.length(), cb.length());
                r.codeChars = Math.max(ca.length(), cb.length());
                int diffs = r.codeChars - shorter;
                for (int i = 0; i < shorter; i++) {
                    if (ca.charAt(i) != cb.charAt(i)) {
                        diffs++;
                    }
                }
                r.codeDiffs = diffs;
            } else {
                r.link = Link.DIFFERENT;
            }
        }

        // Every byte of the data area. Past the end of the smaller card, anything that isn't zero counts as different.
        int shorter = Math.min(a.area.length, b.area.length);
        int diffs = 0;
        for (int i = 0; i < shorter; i++) {
            if (a.area[i] != b.area[i]) {
                diffs++;
            }
        }
        byte[] longer = a.area.length > shorter ? a.area : b.area;
        for (int i = shorter; i < longer.length; i++) {
            if (longer[i] != 0) {
                diffs++;
            }
        }
        r.areaBytes = longer.length;
        r.areaDiffs = diffs;

        r.locksSame = a.head[10] == b.head[10] && a.head[11] == b.head[11];
        r.setupSame = Arrays.equals(Arrays.copyOfRange(a.head, 12, 16), Arrays.copyOfRange(b.head, 12, 16));
        r.configSame = a.config == null || b.config == null ? null : Arrays.equals(a.config, b.config);
        r.kindSame = a.version == null || b.version == null ? null : Arrays.equals(a.version, b.version);
        return r;
    }
}
