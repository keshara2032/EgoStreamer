# EgoStreamer Android Client

This app scans a QR code from the Python server, connects over WebSocket signaling, streams camera + mic using WebRTC, and receives detection metadata over a WebRTC DataChannel to draw bounding boxes.

## Prerequisites
- Android Studio (recommended)
- Android SDK 34
- A physical Android device on the same LAN as the Python server

## Setup
1. Open Android Studio.
2. Select **Open** and choose the `Android/` folder in this repo.
3. Let Gradle sync and download dependencies.
4. Plug in your Android device with USB debugging enabled.

## Run
1. Start the Python server (from `Server/`):
   ```bash
   SEND_MOCK_BBOX=1 python server.py
   ```
2. Run the Android app on your device (it always runs in landscape, full screen).
3. Select **Scan QR** and scan the QR code shown by the server.
4. Select **Start**.
5. To stop, select **Stop** (bottom right) twice: the first press arms it
   ("Tap again to stop"), the second within 3 s stops. On the glasses Stop is
   focused automatically, so two touchpad taps stop the session.

## Smart glasses (Vuzix M4000) vs phone
- Vuzix devices are detected automatically. On glasses the camera image is not
  shown (the wearer sees the real world through the display); black is
  transparent, so the HUD uses bright text and thin outlines only.
- On a phone the start page shows the live camera, dimmed, behind the buttons,
  and the camera image while streaming.
- The HUD and controls are laid out on a 480-unit-tall reference screen (the
  M4000's native 854x480) and scaled to the real screen height, so they keep
  the same proportions on any device. The video area is 16:9 and centred, so
  boxes line up on screens with other aspect ratios.

Testing without the glasses or a server:
```bash
# glasses mode on a phone
adb shell am start -S -n com.egostreamer.app/.MainActivity --ez force_glasses true
# scripted CPR scenario (feedback, boxes, CPR panel) without a server
adb shell am start -S -n com.egostreamer.app/.MainActivity --ez hud_demo true
```
(`-S` restarts the app so the flags apply; without it Android may resume the
previous session.)

## Data channel messages
The app listens on the DataChannel labelled `detections` for JSON messages:

| `type` | Payload | Shown as |
|---|---|---|
| `bbox` | `{"boxes":[{"x":0.1,"y":0.2,"w":0.3,"h":0.4,"label":"hands","score":0.97}]}` — normalized [0..1] to the streamed frame | Corner-bracket boxes with a label, steadied by `BoxTracker` (see below); cleared if no update for 1.5 s |
| `feedback` | `{"feedback":{"action":"chest_compressions (0.62)","protocol":"Cardiac Arrest (0.91)"}}` — either key may be missing; a missing key keeps the current value | Protocol (large, bottom) with the current action above it; confidence as a 5-segment bar; last 4 actions with times, top right |
| `cpr` | `{"cpr":{"rate":112,"depth":5.4}}` — rate in compressions/min, depth in cm; either may be missing | CPR quality panel, bottom right: green in range, amber with a hint (faster/slower, harder/softer) otherwise; hides 3 s after the last message |

CPR targets default to 100–120 /min and 5–6 cm; override per message with
`rate_min`, `rate_max`, `depth_min`, `depth_max`. A `cpr` object may also be
sent inside `feedback` (`{"feedback":{"action":"...","cpr":{...}}}`).
Send CPR messages while the action is chest compressions, at ~1–2 Hz.

Boxes are steadied on the device (`BoxTracker`): a box appears only after it
is detected in 2 results in a row, survives up to 3 results without a match
(fading), and its position is smoothed and glides between results. On a real
CPR clip this cut box appear/vanish events from 187 to 45 in 26 s and jitter
from ~26 px to ~6 px, for ~0.1 s extra delay before a new box shows.
Duplicates are removed on the server before sending
(`Demo/EMS_Vision/detection_filter.py` in EMS-Pipeline).

"Not confident", "no_action" and empty actions never replace the last
confident action; the action dims after 30 s without a confident update.

## Troubleshooting
- If you get a black screen on a phone, check camera permissions.
- If connection fails, make sure the device and server are on the same Wi‑Fi;
  the reason is shown under the buttons.
- If you used a different port or host, scan the new QR code.
