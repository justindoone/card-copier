package home.cardcopier;

import java.io.IOException;

/** Read and write access to a card. Only the copy step (destination tap) and put-back get one of these. */
interface TagIo extends TagReader {
    /** WRITE: one 4-byte page. */
    void write(int page, byte[] four) throws IOException;
}
