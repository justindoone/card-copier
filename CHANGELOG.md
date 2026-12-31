# Changes

## 1.4 (2026-12-31)

- If your phone ever blocks an update, Card Copier now shows you what to do. Android is starting to block apps that
  aren't registered with Google, and Card Copier isn't.
- If an update doesn't go in after all, Card Copier asks for your card again instead of still saying it's updating.

## 1.3 (2026-12-30)

- Card Copier now keeps itself up to date. When you open it, it looks for a new version, and on Android 12 or newer
  it installs it once you leave the app.
- Copying still never needs the internet. It's only used to look for new versions, and nothing about your cards is
  sent.
- An update never starts while a card is being used, and it's only installed if it's signed with Card Copier's own
  key.
- There's a "Check for updates" button at the bottom of the screen.

## 1.2 (2026-12-30)

- Every copy now writes the card as if it were brand new: it wipes every data page to zero, writes the advanced
  value (`E1 10 06 00`) again, writes the link, then reads the whole card back to check it. A card whose advanced
  value is a different valid one is checked and left alone, because that page is write-once and writing over it
  would spoil it.
- Updates now come from this repository's releases. Install and update with Obtainium (see the README).
- Playlist names are no longer built into the app. Names you've already given are kept. A new playlist gets a
  "Name this playlist" button the first time you copy it.

## 1.1 (2026-12-18)

- Rewrite an exact copy on request, and update a copy that holds an older link for the same playlist.
- Compare two cards byte for byte in Check mode.

## 1.0 (2026-12-17)

- First version: copy a Make Your Own card's link onto a blank card in one tap, with source protection.
