# Viewer and DeX Controls

Desktop-style persistent toolbars consume too much space on smartphones and interfere with touch input. ReteSpice replaces them with a full-viewport canvas, lightweight flat HUD controls, and a compact menu overlay.

![ReteSpice live SPICE viewer](../../../../docs/screenshots/viewer-live.png)

## Direct Touch vs Touchpad Mode

You can switch between two full-viewport input modes from the menu at any time:

- **Direct Touch**: Taps and drags act directly on the remote coordinates under your finger.
- **Touchpad (Relative Cursor)**: Sliding anywhere on the screen moves the remote cursor smoothly without jumping; tap to click, two-finger tap for right-click, and two-finger scroll for the wheel.

In **both** modes:

- The **Floating Box (`[≡ | ⌨]`)** and **Floating Pan button (`[✥]`)** always receive direct finger touch, never routed through the relative cursor.
- **Docked soft keyboards (IME)** never shrink the guest screen: ReteSpice keeps the full guest dimensions and shows a centered **Floating Pan button (`[✥]`)** above the keyboard so you can drag vertically without resizing.
- **Floating or transparent keyboards** leave the entire guest screen drawn and touchable unobstructed around the keyboard window.

## Floating Box and Menu

The Floating Box has two direct-touch cells: **`[≡]`** (menu) and **`[⌨]`** (one-tap soft keyboard toggle). Drag it anywhere along the screen edges; it snaps neatly to the nearest edge when released (horizontal on top/bottom edges, vertical on left/right edges) and stays translucent while idle. Tap `[≡]` — or press **`Ctrl+Alt+M`** / **`Alt+F10`** on a hardware keyboard — to open the menu.

The box touches the display edge even when the guest screen has margins. Click and drag it with a finger, mouse, touchpad or pen; nothing passes through to the guest. The menu opens as a compact panel at the top of the display, and a tap outside closes it.

![ReteSpice menu](../../../../docs/screenshots/viewer-menu.png)

- Buttons are as wide as their text and high enough for a finger, so most of the menu fits on one screen.
- **Reset buttons** puts the Floating Box and the pan button back in their default places.

## Floating Pan Button and Zoom Control Mode

- **Floating Pan (`[✥]`)**: Hold and drag to pan the zoomed desktop without moving the guest cursor or triggering clicks (ideal for portrait phones). **Double-tap it and drag** to move the button itself; it turns blue while it can be moved. Toggle its visibility from the menu.
- **Zoom Control Mode**: Start it from the menu (**Zoom**). A compact bar lets you step zoom in/out, fit to screen, or reset to `100%`, then tap **Done** to return cleanly to normal interaction.

![ReteSpice Zoom Control Mode](../../../../docs/screenshots/viewer-zoom.png)

## Quick Keys, S Pen, Mouse, and Hardware Keyboard

- **Quick Keys bar**: Toggleable row for `Esc`, `Tab`, `Ctrl`, `Alt`, `Super`, `Ctrl+Alt+Del`, and function keys.
- **S Pen / Stylus**: Supports hover cursor preview and side-button right-click on API 14+ (Android 4.0+).
- **Physical Mouse**: Supports wheel, middle/right buttons, and pointer capture (`requestPointerCapture`) on API 26+ (Android 8.0+).
- **Hardware Keyboard**: Translates keys to XT Set 1 scancodes, including Korean **Hangul (`한/영`)** and **Hanja (`한자`)** keys.

### Alt+Tab and Other System Shortcuts

While the viewer is full screen, or the keyboard is in Direct mode, Alt+Tab, Alt+F4, Ctrl+Esc, Print Screen and the Windows key go to the guest.

- **Android 17 or later**: works without setup.
- **Older versions**: Android handles these keys before apps see them. Choose **Alt+Tab** in the menu and turn on **ReteSpice system keys** in the accessibility settings. If Android 13 or later refuses, open the app info of ReteSpice, choose **Allow restricted settings** in its menu and try again.

The service only looks at key presses while the viewer is in front. It reads no screen content and stores nothing. To leave the viewer, use the Floating Box or **`Ctrl+Alt+M`**.

### When the Connection Drops

The last picture stays on the screen with **Reconnect** and **Leave**. ReteSpice does not keep passwords, so it asks for the PIN or password again unless the server needs none.

If the server closes only the input channel, the picture goes on but keys, mouse and touch do nothing. ReteSpice shows a message; leave and connect again.

If the guest display is asleep when you connect, ReteSpice wakes it by itself: it taps **Shift** and nudges the pointer up to three times while the screen stays dark. Your own touch or key press stops this.

## Keyboard modes and video diagnostics

Open the viewer menu and tap **KB** to switch modes. **Auto** accepts composed text. When the guest agent and clipboard policy allow it, committed Unicode text goes through the guest clipboard and may replace its contents. **Direct Keys** requests raw key events. For Korean input without clipboard paste, select the two-set layout in the guest and use the **한/영** quick key.

In Session Info, MJPEG p50, p95 and p99 show the median and upper percentiles of time from receiving a frame to submitting it to the screen. The values exclude network transit and panel refresh. The dropped count tracks pending frames replaced by newer ones.

On Android 5.0 and newer the screen is drawn with OpenGL and Session Info shows `Render: GL`. If colors are wrong or the screen stays black, paste these two lines into **Import .ini** and connect again. Saved connections and other settings stay as they are, and the message counts 0 imported profiles. Import `renderer=auto` to go back.

```ini
[settings]
renderer=canvas
```

On a slow link, try **Report video arrival so the server adapts quality (experimental)** in **Settings**. It is off by default, applies from the next connection, and makes no difference on a fast link. Session Info shows how many reports were sent.

## Independent Margins for Phones, Tablets, and Samsung DeX

Samsung DeX and external monitors can pop up top caption bars and bottom taskbars that overlap remote guest panels. ReteSpice lets you configure **three independent, composable options** separately for each form factor (`phone_portrait`, `phone_landscape`, `tablet`, and `dex_external`):

- **Auto Insets (`ON/OFF`)**: Uses Android system bar and cutout insets automatically.
- **Immersive (`ON/OFF`)**: Requests sticky fullscreen system-bar hiding.
- **Extra Guard Margins (`top`, `bottom`, `left`, `right` in dp)**: Adds manual guard bands independent of OS insets (`effectiveSide = (autoInsets ? osInsetSide : 0) + extraSide`).

Open **Display & Margins...** from the menu to adjust values, apply quick presets such as **DeX 40/52**, and inspect the live translucent guard preview before saving. In **Auto** mode ReteSpice asks `spice-vdagent` for a guest resolution of exactly the area left inside the margins, so the picture fills it without bars. **Fit** only scales the picture and leaves the guest resolution alone. Auto asks again when you rotate the device or the window changes size. Without the agent, or with several guest monitors, the picture is only scaled.

![ReteSpice Display and Margins tuner with DeX preview](../../../../docs/screenshots/margins-dex-preview.png)

## Local Crosshair Cursor (`+`)

Remote desktop cursors can be hard to spot on high-DPI smartphone screens. Enable the opt-in **MonPeek-style local crosshair cursor (`+`)** to redraw the cursor locally with a high-contrast 3:1 black outline and a button-state color center:

- **Colors**: red (idle), green (left button), blue (right button), yellow (middle button), with precedence `middle > right > left > idle`.
- **Toggle**: tap **`Cursor: Remote` / `Cursor: Crosshair (+)`** in the Viewer menu (**Display & Scale**), or enable **Redraw cursor locally as crosshair (+)** in **Global Settings** (stored as `local_crosshair_cursor` in `retespice.ini`).

## Custom and Fixed Guest Resolution

Open **Guest Resolution...** from the Viewer Menu (under **Display & Scale**) to request an exact guest resolution via `spice-vdagent`:

- **Free W×H input**: Enter any width in `320–7680` and height in `200–4320`, use **`⇄ Swap`** to toggle landscape/portrait, or pick from quick presets (`1280×720`, `1600×900`, `1920×1080`, `2560×1440`, `1080×1920`, and the current screen viewport).
- **Keep fixed**: Enable **Keep fixed (auto-apply on connect)** to lock the resolution across reconnects; the menu button highlights as **`Resolution: WxH (Fixed)`**. Choosing **`Auto`** in the menu releases the lock, and the guest follows the display again. Without **Keep fixed**, the resolution lasts until the display area changes.
- **Global Settings / INI compatibility**: The same option is editable under **Global Settings → Guest Fixed Resolution (vdagent)** and stored using RubraSpice-compatible keys in `retespice.ini`: `force_resolution`, `forced_width`, and `forced_height`. When enabled, ReteSpice sends `MONITORS_CONFIG` automatically after `vdagent` connects and retries up to 3 times if the guest primary surface size does not match yet.
