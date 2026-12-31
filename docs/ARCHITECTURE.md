# NeXtep Architecture

NeXtep keeps the device's launcher and adds a SystemUI workspace with one main region, three live task slots and a five-page control area. An app or game can run in the control area on its own display while the main region remains available.

![NeXtep architecture](../assets/nextep-architecture.png)

The diagram maps the process boundaries and responsibilities of the **2.3.2 implementation**. Explore the standalone [HTML viewer](architecture/nextep-architecture.html) or use the [JSON source](architecture/nextep-architecture.json). Source references point to commit `75d90d1532a03161e023f7199ec091f6be632cff`.

The APK requires Android 14 (API 34) or later. Android 14 and 15 support is experimental. ColorOS 16 and 17 are the primary targets. Device-specific behavior depends on the launcher, SystemUI and window manager supplied by the manufacturer.

## Process ownership

| Process | Responsibilities |
|---------|------------------|
| Ordinary NeXtep APK | Settings, Advanced, About and energy diagnostics, user confirmation for banner repair, update checks, Quick Settings tile, trigger coordination, persisted settings and protected configuration services. |
| `com.android.systemui` | Workspace state, recovery, gestures, recent tasks, monitoring, jump game, drag and drop, task and video presentation, system and per-app media volume, and the protected notification banner handler. |
| Resolved ColorOS HOME package | Launcher transforms and inverse input mapping, return animation targets, app-start redirection, and native Recents card selection and background locking. |
| Xiaomi HyperOS and Honor MagicOS HOME packages (experimental) | Framework-level launcher window adaptation, touch-coordinate mapping, and app-start redirection via `FrameworkLauncherHook`. |
| `com.coloros.assistantscreen` | Separate assistant-panel window transforms, input mapping and restoration based on workspace state. It remains a separate process from HOME. |
| `com.oplus.multiapp` | Handles NeXtep-marked clone launches through the OEM resolver, preserving the requested Android user. Unmarked requests keep the OEM chooser behavior. |
| `tv.danmaku.bili` (optional) | Resizes a supported native mini-player for the video page and restores its size on release. |
| `system_server` | Four-finger touch observation, native video-window docking and restoration, targeted content-share permissions and routing, and window/display policy adaptations. |

[`NeXtepHookEntry`](../app/src/main/kotlin/io/github/lujinxin/nextep/xposed/NeXtepHookEntry.kt) installs hooks by host package or the system-server lifecycle callback. A failed hook returns control to the original host behavior where possible. The ordinary APK does not acquire SystemUI privileges.

## Workspace control

Quick Settings calls [`TriggerCoordinator`](../app/src/main/kotlin/io/github/lujinxin/nextep/trigger/TriggerCoordinator.kt). External commands target [`WorkspaceControlBrokerReceiver`](../app/src/main/kotlin/io/github/lujinxin/nextep/trigger/WorkspaceControlBrokerReceiver.kt), which enters the same coordinator.

The coordinator resolves the current HOME package and uses explicit ordered broadcasts to query or set state. A toggle checks Launcher and SystemUI readiness and protocol compatibility, updates SystemUI first, then synchronizes HOME. If the HOME update fails during a toggle, it attempts to restore the previous SystemUI state. Explicit set requests return the actual HOME result after applying the SystemUI request.

SystemUI observes the status-bar gesture and can drive the local workspace controller directly. Exit and recovery paths also notify HOME and the assistant panel, with the broker available for reconciliation. The exit button closes the workspace. The gear opens NeXtep while keeping the workspace active.

Control broadcasts use `io.github.lujinxin.nextep.permission.CONTROL_WORKSPACE`, a signature permission. The exported broker requires `android.permission.STATUS_BAR_SERVICE`. Host-to-host paths authenticate the expected package or immutable `PendingIntent` identity.

### Four-finger gestures

[`FourFingerGestureHook`](../app/src/main/kotlin/io/github/lujinxin/nextep/systemserver/FourFingerGestureHook.kt) observes the default display's WM pointer stream in system_server without replacing the original dispatcher. The recognizer proposes entry or exit through an explicit ordered broadcast to SystemUI.

[`FourFingerGestureController`](../app/src/main/kotlin/io/github/lujinxin/nextep/systemui/FourFingerGestureController.kt) checks request age, the gesture switch, lock and display readiness, and workspace state. Game exclusions and the app blacklist apply to the foreground task, visible slot tasks and the task on the App page while that page is visible. [`WorkspaceGameClassifier`](../app/src/main/kotlin/io/github/lujinxin/nextep/systemui/WorkspaceGameClassifier.kt) checks app metadata and the package's game mode. SystemUI acknowledges acceptance before scheduling a state change and rechecks the policy when applying it. Only an accepted request can cancel the current touch stream.

## Configuration, language and app catalogue

[`SettingsRepository`](../app/src/main/kotlin/io/github/lujinxin/nextep/config/SettingsRepository.kt) persists behavior switches, enabled header pages and their order, top display content, typography, blur strength and app ordering in the APK process. App language uses Android's persisted application locales. Changes notify SystemUI, whose background executor refreshes configuration without blocking its main thread.

[`WorkspaceConfigClient`](../app/src/main/kotlin/io/github/lujinxin/nextep/config/WorkspaceConfigContract.kt) reads configuration in the following order.

1. Call `WorkspaceConfigProvider` through Binder.
2. If that produces no valid configuration, reuse the last verified local snapshot in SystemUI's device-protected storage.
3. If no snapshot is available, query `WorkspaceConfigReceiver` with an explicit ordered broadcast.

The provider checks the caller's UID or `STATUS_BAR_SERVICE` permission. The manifest protects the receiver with that permission. Runtime state, app-strip configuration and the selected language are applied to the appropriate views without modifying host application resources.

The ordinary settings APK cannot enumerate every user's apps. [`LauncherAppCatalogContract`](../app/src/main/kotlin/io/github/lujinxin/nextep/apps/LauncherAppCatalogContract.kt) queries the privileged catalogue in SystemUI for clone/profile metadata, then reconstructs entries in the settings process. App-catalogue replies carry metadata rather than full-size icons.

### Manual notification banner repair

The Advanced page checks the global banner switch on resume. [`BannerNotificationContract`](../app/src/main/kotlin/io/github/lujinxin/nextep/trigger/BannerNotificationContract.kt) sends separate queries and repair requests to SystemUI using explicit ordered broadcasts. The receiver requires the signature permission and verifies the sending package and UID. The caller cannot supply an arbitrary settings key or value.

Only a disabled result offers **Repair**. After confirmation, SystemUI rereads `Settings.Global` and writes `1` to `heads_up_notifications_enabled` only if the current value is `0` and the three-second deadline has not expired. It reports success after reading back `1`. An unreadable or unrecognized state leaves the setting unchanged. The operation leaves app permissions, notification channels and Do Not Disturb rules intact. Entering or exiting the workspace never triggers a repair.

## Shared runtime state and geometry

[`SystemServerWorkspaceBridge`](../app/src/main/kotlin/io/github/lujinxin/nextep/workspace/SystemServerWorkspaceBridge.kt) publishes workspace activity and geometry through `Settings.Global`, separately from APK configuration. The shared values include active state, sidebar side, screen dimensions, navigation insets, rotation and recorded layout profiles.

SystemUI publishes this state for Launcher, the assistant panel and system-server policy hooks. A `ContentObserver` keeps a local system-server snapshot to avoid repeated SettingsProvider calls during window updates. SystemUI also publishes the drag-sharing preference under its own key. The global banner switch is separate from these workspace keys.

[`WorkspaceViewport`](../app/src/main/kotlin/io/github/lujinxin/nextep/systemui/WorkspaceViewport.kt) and [`WorkspaceLayoutProfile`](../app/src/main/kotlin/io/github/lujinxin/nextep/workspace/WorkspaceLayoutProfile.kt) derive and record the shared layout. Both landscape directions, left/right slot placement and the optional three-button navigation adaptation use that model. After changing the system navigation mode, the user toggles navigation-button adaptation again.

Pure rotation projects the existing panels into display coordinates while retaining their logical layout, slot buffers and wallpaper frame. [`WorkspacePanelHost`](../app/src/main/kotlin/io/github/lujinxin/nextep/systemui/WorkspacePanelHost.kt) stages the window configuration before drawing, and `WorkspacePanelProjection` retains the previous valid frame while dimensions and rotation disagree. `WorkspacePanelRotationHook` applies native seamless handling only to NeXtep's named SystemUI panels. Main-app presentation and the embedded video's canvas follow their own orientation paths.

## Main window and three task slots

[`MainTaskPresentationCoordinator`](../app/src/main/kotlin/io/github/lujinxin/nextep/task/MainTaskPresentationCoordinator.kt) handles foreground tasks on Display 0. HOME remains owned by launcher transforms. An ordinary fullscreen app uses `SurfaceTaskPresenter` and task-leash transforms, with bounds overrides cleared where required. Native freeform, PiP and split-screen surfaces keep their WM Shell ownership. Main-task transforms are restored before migration or workspace exit.

[`NeXtepWindowController`](../app/src/main/kotlin/io/github/lujinxin/nextep/systemui/NeXtepWindowController.kt) owns workspace windows, the viewport, visual transitions and slot coordination. [`ControlAreaPager`](../app/src/main/kotlin/io/github/lujinxin/nextep/systemui/ControlAreaPager.kt) hosts the Tasks, Controls, Video, App and App volume pages. On Controls, [`WorkspaceHeaderPager`](../app/src/main/kotlin/io/github/lujinxin/nextep/systemui/WorkspaceHeaderPager.kt) cycles through the enabled monitoring, media controls, and jump game pages in the saved order. The app strip filters the launcher catalogue by app name or package name while its search field temporarily takes keyboard focus. Sampling pauses while hidden or locked, retains the last displayed values, and takes a short follow-up reading after resuming.

[`RecentTasksView`](../app/src/main/kotlin/io/github/lujinxin/nextep/systemui/RecentTasksView.kt) loads task previews while the Tasks page is visible. It delegates task restoration and drag-and-drop to the workspace coordinator. The ColorOS launcher owns native background locks and checks them again before clearing tasks.

[`SlotTaskCoordinator`](../app/src/main/kotlin/io/github/lujinxin/nextep/display/SlotTaskCoordinator.kt) serializes task movement and exchanges. Each [`VirtualDisplaySlot`](../app/src/main/kotlin/io/github/lujinxin/nextep/display/VirtualDisplaySlot.kt) owns a `TextureView → Surface → VirtualDisplay` lifecycle. Slot resolution and density come from the current layout profile.

The coordinator supports these operations.

- Tapping an empty slot to park the regular foreground app.
- Querying the centered Recents card through an authenticated Launcher contract, then adding it while keeping Recents open.
- Tapping an occupied slot to exchange it with the main task.
- Dragging an app shortcut into a slot, or moving/exchanging an occupied slot with another slot or the main window.
- Swiping a slot outward or dropping it on the control area to move its app to the background.
- Optionally parking the previous main app in a genuinely empty slot when switching from the app strip.

Failed moves retain recovery information. On workspace exit, tasks must leave their slot displays before those displays are released. Eligible tasks can be retained for a later workspace session while they remain available in the system.

### Launcher and task transitions

On ColorOS, [`LauncherRecentTaskSelection`](../app/src/main/kotlin/io/github/lujinxin/nextep/launcher/LauncherRecentTaskSelection.kt) checks whether the overview is visible before resolving its centered card. The adapter handles the concrete Recents view in launcher version 17.6.3. When the native center getter is absent, it compares card bounds in the transformed viewport. Grouped split-screen cards remain ineligible.

When returning from a landscape game, Launcher can lay out its portrait grid before the display and live wallpaper finish rotating. The transform controller fits the grid before drawing and aligns the return animation with the icon position. [`LauncherReturnWallpaper`](../app/src/main/kotlin/io/github/lujinxin/nextep/launcher/LauncherReturnWallpaper.kt) temporarily displays a wallpaper frame from SystemUI until the live wallpaper settles.

[`TaskOrganizerHook`](../app/src/main/kotlin/io/github/lujinxin/nextep/systemui/TaskOrganizerHook.kt) tracks the task surfaces that SystemUI already manages. On Honor devices the experimental hook also observes organizer registration and the initial task list. When the required task token is available, promotion can restore main-display bounds and density in the same transaction as the move.

### Control-area app ownership

On the App page, **Show app here** moves the eligible foreground task onto a dedicated touch-enabled virtual display. [`ControlAreaAppView`](../app/src/main/kotlin/io/github/lujinxin/nextep/systemui/ControlAreaAppView.kt) owns its texture, output surface and display session. `SlotTaskCoordinator` handles task migration and recovery. The three sidebar slots remain available. Portrait apps keep their original layout width and scale into a centered image. Landscape games retain their short-side resolution and density while adapting to the panel aspect ratio.

[`ControlAreaAppInput`](../app/src/main/kotlin/io/github/lujinxin/nextep/systemui/ControlAreaAppInput.kt) maps each pointer and its movement history from the visible picture into the virtual display coordinates. Touch input must be available before the task moves. A gesture that starts in the picture stays with the app, leaving the paging handle and margins available for page changes. Switching pages cancels outstanding input and retains the session.

The app menu returns the task to the main window or sends it to the background. [`ControlAreaAppTransition`](../app/src/main/kotlin/io/github/lujinxin/nextep/systemui/ControlAreaAppTransition.kt) coordinates preview frames across the two regions during a move. Locking disconnects the output surface until unlock. Workspace exit moves the app to the background and releases its display once empty.

### Glass controls and gestures

[`WorkspaceGlassDrawable`](../app/src/main/kotlin/io/github/lujinxin/nextep/systemui/WorkspaceGlassDrawable.kt) uses Qyin Liquid Glass to render interactive controls. The search field, media and video controls, volume sliders and empty-slot buttons share the same material and motion system. Backdrops sample aligned wallpaper or the displayed picture where available. The sidebar selector accepts taps or a horizontal drag. Its lens tracks the finger and hands the selected side to the workspace controller on release.

### Cross-window sharing

[`SlotContentDragController`](../app/src/main/kotlin/io/github/lujinxin/nextep/display/SlotContentDragController.kt) handles text and file drops from the main window onto an occupied slot. After a valid drop, the coordinator exchanges the target and opens its share activity with access to the selected content. When enabled, the share-return policy restores the source app after the share screen closes.

### Control-area video ownership

[`ControlAreaVideoView`](../app/src/main/kotlin/io/github/lujinxin/nextep/systemui/ControlAreaVideoView.kt) owns the video page and an ephemeral SurfaceControl host in SystemUI. [`ControlAreaVideoContract`](../app/src/main/kotlin/io/github/lujinxin/nextep/workspace/ControlAreaVideoContract.kt) carries the session, surface capability, dimensions, fit/fill mode and commands to system_server, with host permission and creator-identity checks. These handles are never persisted in shared settings.

[`ControlAreaVideoController`](../app/src/main/kotlin/io/github/lujinxin/nextep/systemserver/ControlAreaVideoController.kt) borrows a supported non-secure native PiP or app video window, reparents its surface through a dock, and applies the shared `ControlAreaVideoGeometry`. Playback and audio remain in the source app. The picture is uniformly scaled and centered. Fill mode crops to the viewport. The display-aligned video canvas remains independent of the phone-aligned panel, and transparent unused space reveals its frosted wallpaper.

The video page exposes previous/next, seeking and return-to-player controls when the source provides the corresponding capabilities. Automatic floating video capture is configurable. The controller checks the current playback session before applying playback commands and restores the native PiP surface before the system starts a full-screen transition.

An already embedded, valid source stays docked through a rotation transition. Acquisition of a new source waits for transition completion. Locking, exit, source or host invalidation, and an explicit return restore the native parent. The SystemUI host waits for a restoration acknowledgement before releasing the borrowed ancestor. It retries a failed restoration and retains the isolated ancestor if restoration remains unconfirmed. Source-player black bars are not detected or removed.

The optional [`BilibiliVideoWindowHook`](../app/src/main/kotlin/io/github/lujinxin/nextep/bilibili/BilibiliVideoWindowHook.kt) negotiates the native mini-player size. If resizing is unavailable, the dock uses the original window. During a move into a sidebar slot, [`BilibiliSlotOverlayGuard`](../app/src/main/kotlin/io/github/lujinxin/nextep/systemserver/BilibiliSlotOverlayGuard.kt) briefly defers newly created Bilibili overlays to keep an automatic mini-player from interrupting the transition or entering the video dock.

### System and per-app media volume

The App volume page keeps the system media slider fixed while individual app sliders scroll horizontally. SystemUI reads and adjusts `AudioManager.STREAM_MUSIC`, listens for external volume changes and provides mute and restore actions even when the list of active apps is empty. Fixed-volume devices disable system adjustment.

[`AppVolumeController`](../app/src/main/kotlin/io/github/lujinxin/nextep/systemui/AppVolumeController.kt) observes Android playback configurations in SystemUI. [`AppVolumeApps`](../app/src/main/kotlin/io/github/lujinxin/nextep/systemui/AppVolumeApps.kt) resolves the full UID and package name before loading labels and icons asynchronously. [`AppVolumeLevels`](../app/src/main/kotlin/io/github/lujinxin/nextep/systemui/AppVolumeLevels.kt) keeps the app level and mute restore value in SystemUI's device-protected preferences. Individual player adjustments are scoped to the current boot and pruned when the player disappears. [`AppVolumeView`](../app/src/main/kotlin/io/github/lujinxin/nextep/systemui/AppVolumeView.kt) groups numbered player sliders beside their app slider. Player numbers carry no task or display identity.

[`AppVolumeDelivery`](../app/src/main/kotlin/io/github/lujinxin/nextep/systemui/AppVolumeDelivery.kt) multiplies the app and player levels through a dedicated `VolumeShaper` on compatible [player proxies](../app/src/main/kotlin/io/github/lujinxin/nextep/systemui/AppVolumePlayback.kt). A proxy call reports dispatch only. Playback restarts and task changes trigger a fresh check. Transient failures prompt short retries followed by slower checks. Android's shaper mute flag can indicate a lost mute, but cannot identify which shaper silenced a player.

[`AppVolumeGlass`](../app/src/main/kotlin/io/github/lujinxin/nextep/systemui/AppVolumeGlass.kt) uses the shared liquid-glass renderer for the sliders and clips the flat-topped volume fill to the rounded track. The volume page observes playback while visible, and the controller continues tracking adjusted players as needed to preserve their gain.

## Energy diagnostics and runtime cost

[`EnergyMonitorActivity`](../app/src/main/kotlin/io/github/lujinxin/nextep/config/EnergyMonitorActivity.kt) runs in the ordinary APK. It samples only while visible, resumed and physically unlocked, at five-second intervals, and stops on page exit or screen lock. `BatterySample` reads whole-device battery and thermal APIs on its worker. [`WorkspaceEnergyContract`](../app/src/main/kotlin/io/github/lujinxin/nextep/monitoring/WorkspaceEnergyContract.kt) separately queries a signature-protected, read-only SystemUI snapshot. No continuously sampling monitor service is involved.

SystemUI supplies workspace state, retained-display and frame counts, task-query and preview-capture counters, and shared-host CPU time. Battery power is net power at the battery. CPU covers the whole SystemUI process. Neither measurement isolates NeXtep's own energy use, and charging power is not total device consumption. The workspace GPU power metric requires Android 15 or later and a supported device.

Task changes trigger a short fast-recovery interval. Idle slot polling falls back to a slower interval. Refresh requests are coalesced, redundant preview work is avoided, and retained virtual displays request 60Hz independently of the physical display's mode. Lock suspension stops slot output and related polling while keeping the workspace recoverable.

## System-server policy adaptations

[`SystemServerHook`](../app/src/main/kotlin/io/github/lujinxin/nextep/systemserver/SystemServerHook.kt) installs independently guarded adaptations in the following areas.

- Workspace input-method targets and navigation-bar layout.
- Slot native layout and workspace task surfaces.
- Display hierarchy and native floating-window layers.
- Fixed-orientation aspect ratios and size-compat display insets.
- Both landscape directions.
- Video fullscreen exit during display migration and slot display configuration.
- Native rotation-buffer handling restricted to NeXtep's own SystemUI panels.

Four-finger observation and control-area video docking are separately installed responsibilities in the same process.

These hooks complement SystemUI presentation. They do not move workspace UI ownership into system_server, and the main-window and slot engines still call Android task, surface and display APIs through checked compatibility wrappers.

## Lock, unlock and recovery

`WorkspaceState` includes `Disabled`, `Entering`, `Active`, `Suspended`, `Exiting` and `Faulted`. Transitions run on the host main thread, with cleanup or rollback when an operation cannot complete.

Locking suspends slot output and temporarily restores main-display presentation while retaining tasks. Keyguard and physical-display callbacks, with broadcast/polling fallbacks, coordinate restoration after unlock. The saved layout and last valid wallpaper frame can be reused before a refreshed frame arrives. Stale inactive reconciliation must not undo a newer entry. The published shared active value is `0` while suspended, so external state queries should be interpreted after unlock. Configuration changes can reconfigure the existing workspace in place.

A workspace exit stops related observation and restores owned surfaces. Opening settings preserves the workspace. The module remains a normal APK activated by LSPosed. External root commands are optional entry points. NeXtep runs without a separate root daemon.
