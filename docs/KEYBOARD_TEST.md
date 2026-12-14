# Voice keyboard: phone test (v0.5.1 build)

APK: `DictateAI-v0.5.1.apk` from the GitHub release v0.5.1. Signed with the release key, so it installs over the current app. Do not uninstall first.

## Setup (Samsung)
1. Download and open the APK, tap Update. Leave Play Protect on; if it blocks or warns, note the exact text.
2. Open DictateAI > Settings > Voice keyboard > **Keyboard settings**, turn on **DictateAI Voice**, accept Android's standard keyboard warning.
   (Manual path: Settings > General management > Keyboard list and default.)
3. **Allow microphone** on the same card.
4. In any text field, tap the keyboard button at the bottom of the screen (navigation bar) and pick DictateAI Voice, or use **Choose keyboard** on the card.
   If there is no button: Keyboard list and default > turn on "Keyboard button on navigation bar".
5. Daily use: switch to DictateAI Voice, speak, tap **Back** (top left of the panel). The text is inserted and the previous keyboard (e.g. Gboard) returns.

## Check
- [ ] Switch to DictateAI in Messages / WhatsApp / Gmail: recording starts by itself. Back inserts at the cursor with sensible spacing and returns to Gboard; nothing is sent.
- [ ] First use after a reboot: talk at once while "Loading model" shows, then Back. First words are there.
- [ ] Tap Back twice quickly, and Insert then Back: text appears only once.
- [ ] Say nothing and tap Back: only switches.
- [ ] Cancel, then Back: nothing inserted.
- [ ] Stop, Clean, Back: the cleaned text is inserted. With auto-cleanup on, Back while recording inserts cleaned text.
- [ ] Insert with a selection replaces it.
- [ ] While recording, hide the keyboard or tap another field: mic goes off, nothing is inserted; "Restore previous text" brings it back.
- [ ] Rotate while recording: recording continues (or restarts) with the earlier words kept.
- [ ] Password field: no recording; Back just switches.
- [ ] Stay silent for 8 s: recording stops by itself (existing behaviour).
- [ ] Turn off the mic permission: the panel offers "Open DictateAI".
- [ ] Backspace (hold to repeat), new line (WhatsApp with "Enter is send": must not send), Copy, Re-record.
- [ ] Rotate the phone; check nothing is hidden behind the navigation bar.
- [ ] In-app Home dictation still works as before.

If something fails: Settings > Diagnostics > Copy debug log.
