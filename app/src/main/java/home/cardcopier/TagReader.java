package home.cardcopier;

import java.io.IOException;

/**
 * Read-only access to an NFC Forum Type 2 card (MIFARE Ultralight family / NTAG). There is no write command here:
 * the source tap and the check tap only ever get one of these, so they cannot change a card.
 */
interface TagReader {
    /** The card's serial number. */
    byte[] uid();

    /** READ: 16 bytes (4 pages) starting at {@code page}. */
    byte[] read4(int page) throws IOException;

    /** GET_VERSION reply (8 bytes), or null if the card doesn't support it. */
    byte[] getVersion();

    /** Android's hint for cards without GET_VERSION. */
    boolean isUltralightC();
}
