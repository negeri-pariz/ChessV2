# Chess Overlay (100% offline, local Stockfish)

Floating arrow overlay driven only by a Stockfish binary bundled in the APK.
No INTERNET permission, no API keys, no cloud calls.

> Fair play: don't use engine assistance in rated/online games against humans.
> It breaks the rules of chess sites and can get accounts banned. Use it for
> bots, analysis, practice and offline play.

## 1. Add the Stockfish engine (required, not included)

The app runs `libstockfish.so` as an executable from `applicationInfo.nativeLibraryDir`.
It must be a **Stockfish executable built for Android arm64**, renamed to `libstockfish.so`.

Final location in the project:

```
app/src/main/jniLibs/arm64-v8a/libstockfish.so
```

### Option A: official release binary
1. Open https://github.com/official-stockfish/Stockfish/releases (latest release).
2. Download the Android asset (e.g. `stockfish-android-armv8.tar`).
   Use plain `armv8` (works on every arm64 phone); `armv8-dotprod` is faster but
   crashes on older chips.
3. Extract it and copy the binary inside to the path above, renamed to `libstockfish.so`.

### Option B: build from source with the Android NDK
```bash
git clone https://github.com/official-stockfish/Stockfish.git
cd Stockfish/src
export PATH=$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64/bin:$PATH
make -j build ARCH=armv8 COMP=ndk
cp stockfish ../../ChessOverlay/app/src/main/jniLibs/arm64-v8a/libstockfish.so
```
The default Stockfish build embeds its NNUE network, so a single file is enough.

If git ignores the file: `git add -f app/src/main/jniLibs/arm64-v8a/libstockfish.so`
(GitHub rejects single files over 100 MB; Stockfish binaries are far smaller).

## 2. Build the APK on GitHub (no Android Studio)
1. Create a new GitHub repo and push this whole folder to `main`.
2. Open the **Actions** tab, run **Build APK** (it also runs on every push).
3. Download the `chess-overlay-apk` artifact, unzip, install `app-debug.apk`
   (allow "install unknown apps").

## 3. First-time use
1. Open the app, set Elo / side / capture mode, grant **Display over other apps**.
2. Open your chess app, return here, tap **Calibrate Board**, drag the corners
   until the grid sits exactly on the 64 squares, **Save**.
3. Tap **Start Overlay** and accept screen capture.
4. Show the **starting position** with your colour at the bottom and tap
   **Learn** on the floating card once. The app learns your piece set offline
   (re-learn if you change piece theme or board size).
5. Tap **Scan** (or use Auto) to get arrows.

Colours: red = opponent's last move when eval dropped >= 1.5 pawns, yellow =
alternatives (MultiPV 2/3), green + badge = best move, blue dashed = expected reply.

## Notes
- Portrait is assumed; if you rotate the phone, recalibrate.
- Castling rights are inferred from king/rook positions; en passant is not tracked.
- The side to move is assumed to be you.

## Pushing the engine to GitHub (file is ~100 MB)
The browser uploader only accepts files up to 25 MB, so push with git instead
(GitHub's hard limit is 100 MiB per file; this binary is just under it):
```bash
cd ChessOverlay
git init -b main
git add .
git commit -m "Chess overlay"
git remote add origin https://github.com/YOUR_USER/ChessOverlay.git
git push -u origin main
```

## Troubleshooting: "Couldn't read board"
The floating card now prints what the reader saw (8 rows, rank 8 at top, "." = empty).
Check: is the grid exactly on the 64 squares (not the coordinates/border)? Was the
FULL start position on screen when you tapped Learn, with "I am playing" matching the
bottom colour? Is "Pieces learned" shown? After updating the app, tap Learn again.
