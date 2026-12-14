# Voice keyboard: phone test (v0.5.0 build)

APK: `DictateAI-v0.5.0.apk` from the GitHub release v0.5.0. Signed with the release key, so it installs **over** DictateAI 0.4.1 (models, history, settings stay). No Developer Options needed. Do not uninstall first.

## Setup (Samsung)
1. Download and open the APK, tap Update. Leave Play Protect on; if it blocks or warns, note the exact text.
2. Open DictateAI > Settings > Voice keyboard > **Keyboard settings**, turn on **DictateAI Voice**, accept Android's standard keyboard warning.
   (Manual path: Settings > General management > Keyboard list and default.)
3. **Allow microphone** on the same card.
4. In any text field, tap the keyboard button at the bottom of the screen (navigation bar) and pick DictateAI Voice, or use **Choose keyboard** on the card.
   If there is no button: Keyboard list and default > turn on "Keyboard button on navigation bar".
5. **Back** (top left of the panel) returns to the previous keyboard.

## Check
- [ ] Messages / WhatsApp / Gmail body: Speak, Stop, review, Insert. Text lands at the cursor with sensible spacing; nothing is sent.
- [ ] Insert with a selection replaces it.
- [ ] First use after a reboot: "Loading model" shows, the first words are not lost.
- [ ] Clean, then Original; Copy; Re-record; Cancel.
- [ ] Backspace (hold to repeat), new line (WhatsApp with "Enter is send": must not send).
- [ ] Press Home or Back while recording: the mic indicator goes off within a second; the text is still there when you return.
- [ ] Password field: Speak is disabled.
- [ ] Turn off the mic permission: the panel offers "Open DictateAI".
- [ ] Rotate the phone; check nothing is hidden behind the navigation bar.
- [ ] Does the mic key of Samsung Keyboard offer DictateAI Voice? (unknown)
- [ ] In-app Home dictation still works as before.

If something fails: Settings > Diagnostics > Copy debug log.
