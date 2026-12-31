<p align="center">
  <img src="assets/nextep-logo.png" alt="NeXtep icon" width="220">
</p>

<h2 align="center">NeXtep — A Tribute to and Continuation of OneStep</h2>

<p align="center">
  <a href="README.md">English</a> / <a href="README_CN.md">中文</a>
</p>

<p align="center">
  <img src="https://img.shields.io/badge/Android-14%2B-3DDC84?style=flat&logo=android&logoColor=white" alt="Android 14+ (14/15 experimental)">
  <img src="https://img.shields.io/github/v/release/lujinxin/NeXtep?display_name=tag&sort=semver" alt="Latest release">
  <img src="https://img.shields.io/badge/status-stable-2EA44F?style=flat" alt="Status: stable">
  <img src="https://img.shields.io/badge/Root-Required-C62828?style=flat" alt="Root required">
  <img src="https://img.shields.io/badge/license-Apache--2.0-4C1?style=flat" alt="Apache License 2.0">
  <img src="https://img.shields.io/badge/LSPosed-Module-3F51B5?style=flat" alt="LSPosed module">
  <img src="https://img.shields.io/badge/Kotlin-Source-7F52FF?style=flat&logo=kotlin&logoColor=white" alt="Kotlin source">
</p>

<p align="center">
  <img src="assets/screenshots/workspace-overview.jpg" alt="NeXtep workspace overview" width="17%">&nbsp;
  <img src="assets/screenshots/quick-settings.jpg" alt="NeXtep Quick Settings workspace" width="17%">&nbsp;
  <img src="assets/screenshots/recent-tasks.jpg" alt="NeXtep recent tasks page" width="17%">&nbsp;
  <img src="assets/screenshots/app-settings.jpg" alt="NeXtep app settings" width="17%">&nbsp;
  <img src="assets/screenshots/multitasking.jpg" alt="NeXtep multitasking workspace" width="17%">
</p>

# NeXtep

**NeXtep** is an **LSPosed module** that adds a **native side workspace** to ColorOS 16 / 17 while keeping the **stock launcher**. Move apps between **one main window and three live slots**, or move an app or landscape game into the upper control area and interact with it there.

The project primarily targets **OnePlus PLK110**, previously verified on **Android 16 / ColorOS 16**. Recent feature and compatibility testing is based on **Android 17 / ColorOS 17**. It relies on private Android and ColorOS behavior, so **other devices, ROM versions, and vendor launchers require adaptation**.

**Stable release 2.3.3** · Follow the [beta branch](https://github.com/lujinxin/NeXtep/tree/beta) for development builds.

[Download and release notes](https://github.com/lujinxin/NeXtep/releases) · [Demo video on Bilibili](https://www.bilibili.com/video/BV1iKHj6fEtL)

[Features](#features) · [Apps in the control area](#apps-in-the-upper-control-area) · [Notification banners](#repair-notification-banners) · [Energy monitoring](#energy-monitoring-and-resource-use) · [Requirements](#requirements) · [Installation](#installation) · [Workspace controls](#open-and-close-the-workspace) · [External commands](#external-commands) · [Behavior switches](#behavior-switches)

## Features

### Workspace and layout

- **Stock launcher:** keeps the ColorOS launcher without registering a replacement HOME app, with adaptations for launcher shortcut menus, desktop search, and the assistant panel.
- **Experimental launcher support** — Xiaomi HyperOS (China and global launchers) and Honor MagicOS. Adaptations for some Honor devices help apps fit their slots and regain their original size when returning to the main window. Compatibility varies by device and system version.
- **One main window and three live slots** — Move whole tasks between windows. The preview scales with the window during the transition. When leaving a landscape game, the app icon and wallpaper follow the portrait home screen layout as it comes back into view.
- **Left and right layouts** — Tap either side of the layout switch or drag the slider and release to move the sidebar. The slider follows your finger and the exit arrow turns with the layout.
- **Liquid glass** — Workspace buttons, the app search field, media and video controls, volume sliders, and the **+** buttons in empty slots share a liquid-glass appearance.
- **Portrait and both landscape orientations:** keep the control area and three slots in their layout relative to the phone while the main app follows system rotation. The embedded video can follow the screen direction independently, without moving the control area or rebuilding the slot layout.
- **Navigation-button adaptation:** optionally fit the main window and slots around the system navigation bar. Enable it for three-button navigation and disable it for gesture navigation; after changing the system navigation mode, toggle the option again.
- **Task retention:** restore eligible slot tasks that remain in the system when closing and reopening the workspace. Locking pauses slot output; unlocking restores the workspace with its tasks.
- **System integration:** coexists with native floating windows above the workspace panels, and includes adaptations for keyboard focus, notification shade and Control Center interaction, brightness controls, and video-window sizing.

From left to right, the five control-area pages are **Tasks**, **Controls**, **Video**, **App**, and **App volume**. From **Controls**, swipe right for recent tasks or swipe left to explore the other three pages.

### Task management

| Action | How to use it |
|--------|---------------|
| Put the main app in a slot | With a regular app in the main window, tap the **+** in an empty slot. |
| Add from Recents | Center the desired task card in system Recents, then tap an empty slot's **+**. Recents stays open so you can add more apps. Centered card detection supports ColorOS Launcher 17.6.3. Exit split screen before adding a grouped split-screen card. |
| Exchange a slot with the main window | Tap an occupied slot, or long-press it and drag it onto the main window. |
| Move or exchange slots | Long-press an occupied slot and drag it onto an empty slot to move, or another occupied slot to exchange. Drop targets are highlighted during dragging. |
| Open an app in the main window | Tap its icon in the app strip. |
| Add from the app strip | Long-press an app icon and drag it onto the target slot. |
| Move a slot app to the background | Swipe outward: left for left-side slots, right for right-side slots. No long press is needed. This gesture can be disabled in Settings. |
| Move to the background by dragging | Long-press a slot and drag it onto the control area; release when **Release to move to background** appears. This remains available when swipe dismissal is disabled. |

Moving a slot app to the background frees the slot while retaining its task and leaving the main window unchanged. Opening an app from the launcher when it already occupies a slot exchanges it with the main window.

The optional **Minimize the main-window app when switching from the top bar** setting moves the previous main app into an empty slot when switching from the app strip. If all slots are occupied, the previous app moves to the background. It is disabled by default.

### Recent tasks

- Swipe right from **Controls** to open **Tasks**. Tap a card to restore it in the main window, or long-press and drag it into a slot.
- Swipe up on a card to close the app or down to toggle its ColorOS background lock. A lock icon marks apps that will stay open when you clear recent tasks.
- Swipe left with two fingers on the **Tasks** page to return to **Controls**.
- Swipe up with two fingers to clear background tasks. Locked tasks and apps in use in the workspace are preserved.

### Cross-window sharing

Drag text, images, or files from the main app onto an occupied slot to open the receiving app’s share screen. **Return to the source app after sharing** brings back the original app when the share flow ends. **Block system drag suggestions in the workspace** keeps the ColorOS suggestions bar from taking over the drag.

### App strip and cloned apps

- **App search** — Tap the magnifying glass to expand the search field and bring up the keyboard. As the field opens, icons shift and app names fade in. Search by app name or package name. Tap the close button to collapse the field. Hide the shortcut in **Settings → App strip**.
- **Automatic ordering:** arrange app shortcuts by recent usage; this is the default mode.
- **Manual ordering:** choose up to **36 apps**, remove shortcuts, and long-press selected entries to reorder them.
- **System app clones:** show cloned apps in the app strip and manual selection list, with clone labels to distinguish them from the original apps. On ColorOS, choosing a specific original or cloned app also reduces repeated clone-selection prompts.

### Gestures and app exclusions

- **Four-finger gesture:** pinch four fingers together to enter the workspace and spread them apart to exit. It is enabled by default and can be switched independently of the status-bar gesture.
- **Game exclusion** — Enabled by default. Four-finger gestures pause when a game recognized by the system is visible in the main window, any slot, or the upper **App** page.
- **App blacklist** — Select apps to pause four-finger gestures whenever the app or its system clone is visible in the main window, any slot, or the upper **App** page. The list is empty by default.

These exclusions apply to the four-finger gesture. Other workspace entry points remain available.

### Top functions and workspace monitoring

In **Settings → Top functions**, enable monitoring, media controls, or the jump game independently. Drag the handles to reorder them, then swipe up or down in the workspace header to cycle through the enabled pages. The media controls show artwork and track details and provide previous, play/pause, and next actions when the media session supports them.

When monitoring is enabled, open **Workspace monitoring** under **Top functions**, choose up to nine of 42 readings and use **Restore defaults** to reset the grid. The defaults cover upload and download speed, free storage, memory usage, CPU and GPU frequency and usage, and battery temperature. Other options include Wi-Fi link rates, cellular signal, cumulative traffic, screen brightness, processor temperatures, and battery cycle count. Availability varies by device and connection.

The panel retains readings across screen lock and refreshes transfer rates shortly after unlock.

### Control-area video

The **Video** page can automatically display system picture-in-picture (PiP) and eligible floating video windows provided by apps. The source app handles playback. OEM freeform windows and secure or protected video are generally unsupported.

1. Start playback in the source app and enable system PiP or the app's own floating video window.
2. Open the workspace. With **Automatically capture floating video** enabled, a supported floating window moves into the **Video** page.
3. Swipe left or right across the control area to switch between **Controls** and **Video**. If the window remains outside, use the video shortcut on **Controls** or tap **Show video here** on **Video**.

Tap the video to show or hide playback buttons and the progress bar. The controls fade out after a short delay. Tap during the fade to bring them back immediately.

| Control | Behavior |
|---------|----------|
| Play / pause | Use the source app's media session or an available native player control. Availability depends on the player. |
| Previous / next | Switch episodes or tracks when the source player supports these actions. |
| Seek | Drag the progress slider when the player reports duration, playback position, and seek support. |
| Return to playback in app | Return to the original player or expand system PiP. For supported Bilibili mini-players, this reopens the current video or live room. The button appears when the player provides a return action. |
| Show full picture / Fill area | Default to uniform scaling with the complete picture centered in both axes. Choose fill explicitly to crop the edges and cover the area. |
| Return to floating window | Restore the original native window. The return shortcut on **Controls** provides the same action. |
| Close | Request the source player's own close action when available. |

- **Independent orientation:** the control area stays in place while the picture follows the current system display direction. With the phone held sideways, the control region appears tall: a portrait picture can use that space, while a landscape picture remains upright and gets space above and below when needed. System rotation lock is respected.
- **Retained embedding:** a rotation keeps the same valid native window embedded, rather than returning it to a floating window and capturing it again. Rotation also keeps the selected full-picture/fill mode.
- **Frosted surrounding area:** unused space shows the panel's wallpaper and frost effect. Black bars already drawn by the source player remain part of its picture; they are not detected or removed automatically.

Locking the device or closing the workspace restores the native window. A manually returned window stays outside after unlocking until it is captured again.

**Sharper Bilibili video (optional)**

Select Bilibili (`tv.danmaku.bili`) in NeXtep's LSPosed scope and restart Bilibili. When its own mini-player is docked, NeXtep requests a larger rendering size to match the video panel. Releasing the window restores its original size. If the scope is off or the player cannot resize its video, NeXtep scales the original window as before. Your stream quality setting, system PiP and other apps are unaffected.

### Apps in the upper control area

1. Open an app or landscape game in the main window. Swipe left from **Video** to open the **App** page.
2. Check the app name and tap **Show app here**. Once the app moves into the upper area, you can tap, swipe, or use multi-touch gestures directly in the app.
3. To switch pages, swipe horizontally on the short bar at the bottom of the picture or in the space around it. Return to **App** to continue.
4. Tap **…** in the upper-right corner and choose **Return to main window** or **Send to background**.

All three sidebar slots remain available. Locking the device pauses the picture until you unlock it. Closing the workspace sends the upper app to the background. Some apps and games may reload when moving between displays.

### App volume

Swipe left from **App** to open **App volume**. The system media volume slider stays to the left of the app sliders and remains available even when no app is playing media. Scroll horizontally through the app sliders if they do not all fit.

| Control | Behavior |
|---------|----------|
| System volume | Drag the slider to adjust media volume. Tap the icon below to mute or restore it. The slider follows media volume changes made with the phone's volume keys. |
| App volume | The unnumbered slider sets the volume for the whole app (0%–100%). The setting follows the app into the background and applies to new players. |
| Numbered sliders | When an app has several players running at once, adjust each one independently as a percentage of the app volume. |
| Mute / restore | Tap the icon below a slider to mute the app or an individual player. Tap again to restore that slider's last nonzero level. |
| Cloned apps | The original app and its system clones have separate volume controls. |

Numbers identify players independently of window position. When a player is released, its individual setting expires. Windows that share a single player share its volume control.

System media volume limits the output of every app. A dash means adjustment is unavailable. An asterisk beside the percentage means at least one player does not support adjustment. A yellow exclamation mark indicates that a change may not have taken full effect. Tap it to retry.

### Repair notification banners

If a notification makes a sound and appears in the notification shade but no banner appears at the top of the screen, open **Advanced → Runtime and diagnostics → Notification banners** to check the system setting.

- **Off** — Tap **Repair**, then **Turn on**. Once you confirm, NeXtep enables the system banner setting for all apps and checks that the change took effect.
- **On** — Tap **Check** to refresh the status. If banners are missing for one app, check its notification permissions, notification categories, and Do Not Disturb.
- **SystemUI unavailable** — Select SystemUI in NeXtep’s LSPosed scope and restart the device.

The repair only changes how notifications appear. It leaves notification delivery, app permissions, notification categories, and Do Not Disturb settings unchanged.

### Energy monitoring and resource use

Open **Advanced → Runtime and diagnostics → Energy monitor** to view live readings and copy a report.

| Readings | Included information |
|----------|----------------------|
| Device battery | Battery level, temperature and temperature change, charge state, voltage, current, estimated net battery power, average discharge power from unplugged samples, thermal status, and power-saving mode. |
| Workspace runtime | Workspace state, retained slot displays, aggregate slot frame updates, module task queries and preview captures, and overall SystemUI host CPU usage. |

Sampling runs every **5 seconds** while this page is visible and the device is unlocked. Leaving the page or locking the device stops sampling. Unsupported readings appear as **—**.

Battery readings describe the whole device; charging power is not the device's total consumption. CPU usage covers the entire shared SystemUI process, with 100% representing one CPU core. These readings cannot isolate NeXtep's own battery consumption.

The workspace reduces idle task polling, combines pending refreshes, and avoids redundant preview captures. Retained slot displays request **60 Hz** independently of the physical screen's refresh rate. Slot output and task polling are suspended while locked, and the retained workspace resumes after unlocking.

### Appearance and text

The control area and slot backgrounds use the wallpaper, including adaptations for ColorOS live wallpaper. Frosting leaves app content sharp.

| Setting | Options and behavior |
|---------|----------------------|
| Top display content | Choose the NeXtep icon (default), time, date and weekday, blank space or custom text. Two spaces separate the date and weekday. Changes take effect immediately. |
| Clock seconds | Optional, disabled by default; the switch appears beside the time option. |
| Custom text | The editor appears in custom-text mode. Drafts are remembered when switching modes; tap **Save text** to apply edits. |
| Looping text | Disabled by default. Enable continuous scrolling for both short and long text; otherwise text is centered and overflow is ellipsized. Scrolling pauses while the workspace is hidden. |
| Font | Search, preview, and select fonts installed on the device, or choose a generic font family. System default follows the device's font setting. |
| Text size and weight | **10–28 sp**, default **16 sp**, with optional bold styling and an input preview. |
| Frost strength | **0–100**, default **50**. Release the slider to save and apply the value to the control area and slot backgrounds. |
| Launcher icon | Choose default, spring, summer, autumn, winter, or dark artwork, or switch automatically with the season. System dark mode or power-saving mode temporarily uses the dark icon. Icon changes preserve its launcher position. |

### Settings, languages, and updates

- **Settings / Advanced / About:** use bottom navigation to switch between workspace settings, runtime diagnostics and external-control commands, and project information. The settings interface follows the system's light or dark theme and uses a liquid-glass bottom navigation bar.
- **Advanced** — **Runtime and diagnostics** includes the energy monitor and notification banner repair. **Shell commands** lists prerequisites, copy buttons, and setup instructions.
- **Languages:** follow the system or select **Simplified Chinese, Traditional Chinese, English, Japanese, or Korean** for the app and workspace.
- **Settings shortcut:** tap the control area's gear button to open NeXtep settings while keeping workspace mode active.
- **About** — Check the installed version, look for updates, and view licenses and credits. **Open-source acknowledgements** lists each project's purpose and license. Tap an entry to open its GitHub repository. External links open in the default browser when available.
- **Update download:** view available release notes and open the APK download in a browser. Downloaded updates are installed manually.

## Requirements

- **OnePlus PLK110**: previously verified on **Android 16 / API 36, ColorOS 16**; recent partial device testing uses **Android 17 / API 37, ColorOS 17**.
- The minimum installation version is **Android 14 / API 34**. Support for Android 14 and Android 15 is experimental. GPU power readings require Android 15 or later and device support.
- Use a system build and launcher adapted for the device. ColorOS 16 / 17 is the primary target; Xiaomi HyperOS and Honor MagicOS launcher support is experimental.
- **KernelSU** or another compatible root solution.
- **Zygisk and LSPosed** with modern libxposed API support.
- Enable the module for the applicable system components in the bundled [scope list](app/src/main/resources/META-INF/xposed/scope.list), including SystemUI, system framework, launcher, app-clone service, and assistant panel.

This module modifies **SystemUI, Launcher, and system-server behavior**. **Keep a working recovery path**, and disable the module if the device enters a boot loop or core UI becomes unstable.

Testing has not covered every app or edge case. Other devices and ROMs require separate adaptation; untested configurations have no compatibility guarantee.

## Installation

1. Download the APK from [GitHub Releases](https://github.com/lujinxin/NeXtep/releases), or build it using [docs/BUILDING.md](docs/BUILDING.md).
2. Install it on the target device.
3. Enable NeXtep in LSPosed for the applicable system components in the bundled scope list. The Bilibili scope is optional.
4. Reboot the device.
5. Open NeXtep's **Settings** page to configure the workspace and add its Control Center tile.

## Open and close the workspace

After enabling the module and rebooting, unlock the device. Use any of these entry points:

- **Status-bar gesture:** swipe horizontally to the left from the top-right status-bar area. Swiping down still opens the system notification shade or Control Center. The gesture is enabled by default and can be disabled independently.
- **Four-finger gesture:** pinch to enter and spread to exit. The independent switch, game exclusion, and app blacklist are on the **Settings** page.
- **Control Center tile:** in NeXtep's Settings, tap **Add** in the **Control Center entry** row and confirm. Pull down Control Center and tap **NeXtep** to toggle the workspace. If adding it from the app fails, use Control Center's edit screen.
- **External commands:** copy commands from the **Advanced** page into a gesture, shortcut, automation, or terminal tool; see below.
- **Exit button:** tap the exit button in the workspace control area to return to fullscreen.

### External commands

The **Advanced** page provides copy buttons for entering, exiting, and querying workspace mode. The module must be enabled and the device rebooted; run entry and exit commands with **Root privileges while the phone is unlocked**.

Enter the workspace:

```sh
am broadcast -n io.github.lujinxin.nextep/.trigger.WorkspaceControlBrokerReceiver -a io.github.lujinxin.nextep.action.HOST_SET_REQUEST --ez io.github.lujinxin.nextep.extra.REQUESTED_ACTIVE true
```

Exit the workspace:

```sh
am broadcast -n io.github.lujinxin.nextep/.trigger.WorkspaceControlBrokerReceiver -a io.github.lujinxin.nextep.action.HOST_SET_REQUEST --ez io.github.lujinxin.nextep.extra.REQUESTED_ACTIVE false
```

Query the current state:

```sh
settings get global nextep_workspace_active_v1
```

The state is `1` while the workspace layout is active and `0` when inactive. Lock-screen suspension also publishes an inactive state; query after unlocking when using it in an automation.

## Behavior switches

These switches are on the **Settings** page; appearance and app ordering are described in the feature sections above.

| Setting | Default | Behavior |
|---------|---------|----------|
| Status-bar gesture | On | Enable or disable the top-right horizontal gesture. The Control Center tile remains available. |
| Four-finger gesture | On | Pinch four fingers together to enter and spread them apart to exit. |
| Block gestures in games | On | Pause four-finger gestures when a recognized game is visible in the main window, any slot, or the upper App page. App blacklist exclusions can be configured separately. |
| Swipe slot apps to the background | On | Enable or disable outward swipe dismissal. Dragging a slot to the control area remains available. |
| Minimize the main-window app when switching from the top bar | Off | Move the previous app into an empty slot, or send it to the background if all slots are occupied. |
| Automatically capture floating video | On | Show supported floating video windows on the Video page. Turn this off to capture manually. |
| Navigation-button adaptation | Off | Enable for three-button navigation and disable for gesture navigation. Toggle again after changing the system navigation mode. |
| Block system drag suggestions in the workspace | On | Prevent ColorOS from taking over supported content drags inside the workspace. |
| Return to the source app after sharing | On | Restore the source app in the main window when the share flow ends. |

## Architecture

The diagram shows how the NeXtep app works with LSPosed hooks in SystemUI, the stock launcher, the assistant panel, the app-clone service, and system_server. SystemUI manages the main window, three live slots, and the five control-area pages. The **App** page runs an app task on a separate virtual display. The **Video** page embeds a floating window from the source player. A signature permission protects requests to SystemUI to check or manually restore notification banners.

[Architecture details](docs/ARCHITECTURE.md) · [Interactive diagram (download HTML to view)](docs/architecture/nextep-architecture.html) · [Diagram source](docs/architecture/nextep-architecture.json)

<p align="center">
  <a href="assets/nextep-architecture.png">
    <img src="assets/nextep-architecture.png" alt="NeXtep architecture diagram" width="100%">
  </a>
</p>

## Feedback group

QQ group: **1128561895**

<p align="center">
  <img src="assets/qq-group-qrcode.jpg" alt="NeXtep QQ feedback group QR code" width="360">
</p>

## Acknowledgements

Special thanks to **Smartisan OS OneStep** for the product concept and interaction inspiration behind this project.

## License and attribution

NeXtep is licensed under the [Apache License 2.0](LICENSE). See [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md) for third-party attribution and design provenance.

Copyright 2026 lujinxin.
