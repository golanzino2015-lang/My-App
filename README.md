# Blast Bot (Android)

A floating bubble that plays **Block Blast** for you, or shows you the best moves when you're stuck.
It works from the outside, like a person would: it looks at the screen and drags pieces with an
accessibility gesture. It doesn't modify the game, needs no internet, and screenshots of the game
never leave the phone. (Not made by or affiliated with the makers of Block Blast.)

## Download

**Direct link (no login):**
https://github.com/golanzino2015-lang/My-App/releases/download/block-blast/My-App-BlockBlast.apk

Every build replaces the file at that link with the newest version. It also appears under
**Actions → Build APK** → latest green run → **BlastBot-apk**.

## Setup on the phone

1. Install the APK and open **Blast Bot**.
2. **Allow screen access.** Accessibility → Blast Bot → on.
   - If the switch is greyed out (Android 13 and newer), go to *Settings → Apps → Blast Bot → ⋮ →
     Allow restricted settings*.
3. Open Block Blast.

Requires Android 11 or newer.

## Using it

- **Start it**: hold the bubble (or tap it → **Guide**) to be shown each move, or tap it →
  **Auto-play** to have it play. If Block Blast isn't open, it opens it. When you open Block
  Blast yourself, a pill at the top offers *Guide me* or *Auto* (or turn on **Start by itself**
  in the app).
- **While it plays** a pill at the top shows what it's doing. Its buttons switch between
  auto-play and hints, line up the board (⤢), and stop (✕). The orb hides so it doesn't cover
  the board. It pauses when you leave the game and never touches any other app.
- **Guide** shows one piece at a time: the tray piece to pick up glows, and the spot where it
  goes lights up in green, with an arrow between them. As soon as you place it, the next piece
  lights up. On Android 14 and up it screenshots only the game's window, so the highlight stays
  on steadily; on older phones it blinks off for a moment each time it looks.
- **Piece sizes measure themselves.** Tray pieces are drawn smaller than board blocks. Each time a
  piece is placed, the app compares the shape that appeared on the board with the tray picture and
  measures the exact tray block size from it, then reads every tray piece with that size from then
  on. *Reset board setup* forgets it.
- **Record auto-play** (in the app's settings) saves, for each of the first 12 moves, the
  screenshots it looked at with its findings drawn on (blue board, green target, yellow ring =
  where it looked for the held piece, red = where it saw it, white = the finger) and a log, to
  *Downloads/BlastBot/<time>/*. Send those for bug reports.
- **If it can't find the board**: in the game, tap the bubble → **Board**, drag the frame onto
  the board and save. It's remembered for your screen size. *Reset board setup* in the app forgets it.
- When a game ends it waits. Press *Play again* in the game and it carries on.
- **Speed**: Calm, Normal or Fast. Also in the app: theme color, bubble size, haptics.
- The bubble: drag it anywhere, fling it to an edge, drop it on the **X** to hide it.

## How it works

- **The engine** (`BlastEngine`) is our own. The board is a 64-bit number. For the pieces in the
  tray it tries every order and every position, clearing rows and columns after each placement
  like the game does (up to about 1.5 million sequences a turn on an open board, in well under a
  second). It scores each result by open space, lonely holes, rough edges, room for the big pieces
  (3×3, 1×5) and how much of the piece catalog still fits.
- **Reading the screen** (`BlastVision`) finds the 8×8 grid on its own (the 9 evenly spaced lines
  with the strongest edges), reads each cell, and reads the tray pieces cell by cell (any shape).
  The board found by the search is remembered and checked each time; a box you lined up by hand
  is only used when the search finds nothing, and any board that's too small or off the screen
  is thrown out.
- **Dragging** (`BlastDragModel`) is measured on the phone, not guessed. The game draws the held
  piece above the finger and can move it faster than the finger, so the app models each axis as
  `piece = rest + lift + k * (finger - press)`. On the first move it presses on a block of the tray
  piece, holds it at 3 test spots, finds the held piece each time by its own colour (ignoring the
  dark landing shadow), and fits `k` and `lift`. After that every move is calculated: it slides
  the finger to where the piece should land, checks where the held piece really is, corrects by
  the difference divided by `k`, and lets go once it is within 0.4 of a cell (the game snaps to the
  nearest cells). Once 2 moves in a row are right at the first look, it stops checking and drags
  straight there; any piece that lands wrong switches checking back on.
- **Effects on screen**: sparkles and glints don't stall it. Board cells are read by the median
  colour of their middle, tray blobs must be at least one solid block to count, and instead of
  waiting for two screenshots in a row to agree exactly, a reading counts when it matches any of
  the last few; after 4 that never agree, it plays what most of them say, cell by cell and piece
  by piece.
- **Lining up by the ghost**: while a piece is held over the board, the game draws a see-through
  copy of it on the exact cells it would land on. With the live screen feed, the bot holds the
  piece at its calculated spot, finds that ghost (cells about halfway between the empty colour
  and the piece's colour, matched to the piece's shape), and lets go only when the ghost is on
  the target cells; otherwise it slides by exactly the cells it's off and looks again.
- **No waiting between pieces**: once the drag is measured, every piece is dragged straight to its
  spot by calculation, and the whole set goes in back to back from one look at the board.
- **No waiting after a set**: the board after the set is already known (it's what the moves make),
  so the bot takes it as soon as the screen shows it, even while cleared lines are still fading
  out, and only waits for the new pieces to stop sliding in (same shapes in the same spots in two
  frames). If the screen doesn't match, it reads the board normally and checks the next first drag.
- **Fast screen reading** (`ScreenFeed`): when auto-play starts, Android asks once to let Blast Bot
  capture the screen (like a screen recorder). With that, it gets a fresh frame whenever the screen
  changes instead of about 3 screenshots a second, so it reads new pieces and follows the held
  piece much sooner. It stops when auto-play stops. If you say no, it uses screenshots as before.
- **Speed**: the board position is remembered between screenshots, so it isn't searched for again,
  and a single screenshot is enough after a move when it shows exactly the board that move should
  make. Android allows about 3 screenshots a second, so waits are kept to that. The measurement is saved, refined after every move, and cleared by
  "Reset board setup". If it can't see the held piece it puts the piece back in the tray instead
  of dropping it somewhere random.

Tests: `./gradlew testDebugUnitTest` runs engine self-play games and reads drawn test screens.

## Code layout

```
app/src/main/java/com/questionbubble/app/
  BlastEngine.java          solver: every order and position of the tray pieces
  BlastVision.java          reads the board and tray from a screenshot
  BlastPlayer.java          auto-play / guide loop: screenshot, read, solve, drag or highlight
  BlastDrag.java            how far below the target to put the finger
  BlastHud.java             control pill at the top while it plays
  BlastHintView.java        the guide: glowing tray piece, green target spot, arrow
  BlastSetupView.java       line up the board by hand (once)
  BubbleService.java        accessibility service: the bubble, its menu, auto-play
  FloatingBubble.java       orb window: drag, spring, fling, snapping, idle dim
  DismissTarget.java        drop-to-hide target
  MenuPopover.java          the menu that grows out of the orb
  Island.java               top-of-screen message pill
  OrbRenderer.java/OrbView  the animated orb
  OnboardingActivity.java   first-launch flow
  MainActivity.java         home and settings
  Sheet.java / Sheets.java  bottom sheets (theme, help)
  Theme.java / Fonts.java   colors, Inter type scale, motion, helpers
  Palette.java              color themes
  PillButton, ToggleView, SegmentedView, Spinner, CheckView, Snack, Rows
  Prefs.java                settings storage
```

Typeface: **Inter** (bundled, SIL Open Font License, see `FONT_LICENSE_Inter.txt`).
