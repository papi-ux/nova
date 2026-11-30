# Changelog

## Unreleased

## 1.5.1 - 2026-11-28

- On Android, Command Center names the active stream reported by Polaris. A Gamescope session now shows “Session controls for Gamescope Stream”.
- On Linux and Steam Deck, Play Setup shows the launch mode Polaris reports for the game, such as Private Stream, before you press Play.
- On Android, Linux and Steam Deck, a Library tile with no poster shows the game’s name before you focus it.
- On Android, Linux and Steam Deck, Artwork Studio keeps your saved artwork in view and shows your draft with it once you change something, so you can compare the two before you apply.
- On Android, **Add games to a launcher** in Library Options puts a PC's games in another launcher app's folder and shows that launcher's setup steps, so picking a game there opens it in Nova. **Update games** adds new ones later.
- On Android, a **Settings Profile** chosen in Play Setup, or picked by a network rule, now sets that launch's resolution and frame rate instead of losing to the mode saved for your device, and your saved settings stay as they were. With the Stability launch preset, Polaris can still choose a steadier mode. Thanks to seph77 for the report and recording in [#378](https://github.com/papi-ux/nova/issues/378).

**Known limits**

- On Nova Beta for Android, with PyroWave and **Request HDR when host supports it** on, a screen that can't show HDR10 through Vulkan can stop at **Launch needs attention** before the game starts, without offering to play that launch in SDR, and **Try Again** stops the same way. Turn off **Request HDR when host supports it**, or pick another **Video Codec** in Play Setup, then press Play again.
- On Nova Beta for Android, if desktop Steam is running on the host, choosing **Use PyroWave in SDR for this launch** and then **Close desktop Steam and start private stream** comes back to **Desktop Steam is active** instead of starting the game. Close desktop Steam on the host first, or turn off **Request HDR when host supports it**, then press Play again.

## 1.5.0 - 2026-11-19

There's a lot in this one, which is why it's 1.5.0 and not 1.4.14. The Library is built around the game you're about to play, Play Setup offers stream choices that fit your device, Command Center explains what Live Tuning and your bitrate are doing, and Nova Linux, Steam Deck and Steam Frame get the same care as Android, now with signed updates. On Android you can launch from the host's console, use a Steam Controller (2026) natively and drive Steam from the couch. When something looks off, you can keep a record of the stream on your device without sending anything anywhere. Your pairings, saved setups and artwork stay yours.

Everything below is new since 1.4.13, including what the 1.4.14-beta.1 and 1.5.0-beta.2 prereleases carried. Polaris's side of these changes is in [its own release notes](https://github.com/papi-ux/polaris/releases).

**Highlights**

- **A Library built around the game.** Stage puts the selected game up front, a game's page takes a tint from its artwork, a PC with a game still running shows it with one-press Resume, and launch shows the real steps as they happen.
- **Know what your stream is doing.** Command Center puts Live Tuning and Bitrate in one place, NovaHUD shows HDR and display-mode chips only when they're true, and Live Tuning says briefly when it eases the bitrate. Polaris 1.5.0 turns Live Tuning on by default.
- **Launch from Host Console** (Android). With Polaris 1.5.0, **Launch** on the console's Mission Control streams the game to the device in your hands.
- **Steam from the couch.** Open Steam, Open Big Picture or Quit Steam on the paired PC, on Android and Linux.
- **Steam Controller (2026) on Android.** A native driver over USB, the Steam Controller Puck and, if you turn it on, Bluetooth, with trackpad modes, grips, motion and rumble.
- **Evidence that stays with you.** Report This Moment, Working Baseline and a Last Stream report on Android, and Report this moment, Working baseline and a Last stream card on Linux, kept on your device and shown in your own time zone. Nothing is sent on its own.
- **Signed updates for Nova Linux, Steam Deck and Steam Frame** (Beta). Install the exact bundle with the guided installer, then choose **Move to signed updates**. Nova Updates installs new versions from there, in Game Mode too.
- **Experiments, off by default.** Pacing video by the host's frame times on Android, Linux and Steam Deck, and PyroWave on Linux and in Nova Beta for Android, where SGSR 1 upscaling joins it.

**The game comes first**

- Stage puts the game up front with its backdrop, title, play time, last played and a wrapping poster row. A opens its game page. A running game keeps its Resume and End actions.
- Regular and Compact show each recent game once in the grid. The old Continue row is gone from both.
- Portrait uses Regular while remembering your Stage choice for landscape. Options and System stay directly available; there's no extra Hide Menu button in the portrait Library. ([#369](https://github.com/papi-ux/nova/issues/369))
- A missing or slow poster keeps the game's name visible. Search and the focused game survive a screen rotation, and the footer names the Library consistently across layouts.
- Hosts, Library and update buttons fit narrow screens. Empty Hosts actions scroll on short screens, so the next step stays reachable by touch and controller.
- Phone menus fill the screen edges, with nearby text and controls kept clear of camera cutouts. Hosts puts its identity and Menu in one bar; portrait Settings puts Menu on the left.
- A game's page takes a faint tint from its own artwork, on Android and Linux, and **Play** carries that artwork into the launch screen. On Android the game's poster expands and fades as the launch progress comes in, or its hero stays faintly behind it; on Linux the hero stays faintly behind the launch status. With animations off on Android, or **Reduce Motion** on Linux, the artwork arrives still. Nothing is downloaded for it, and a game without artwork looks as it did. Console OLED, `< Congratulations, Director >` and High Contrast keep their own backgrounds.
- Launch shows the steps Nova really knows, Contacting host, Starting the game, Waiting for video and Stream connected, with how long it has taken. It never invents a step, and it never covers the game. Nova Linux and Steam Deck list Contacting the PC, Starting the game and Waiting for video in their launch status.
- On Android, when a PC holds a game you can resume, its Hosts card shows a now-playing pill with the game's art and **Resume**, with End beside it behind a confirmation. On Linux and Steam Deck, the PC's card shows the same pill. It clears when the session ends or expires. If the PC takes a while to end the game, Nova checks again before it calls the End a failure.
- On Android, the Last Stream recap sits in the Library's host header in your theme's text colors, with the local time, a short reason and View and Dismiss. It appears as soon as you're back from an End, instead of after you leave the Library and return.
- On Android, the Hosts card and a game's page show how the PC says Nova's connection reaches it over Tailscale: direct, DERP relay, peer relay or route unknown. It comes only from the PC's own fresh answer, never from this device's VPN or an address, and without one there's no chip.

**Make it your size**

- Control Size offers distinct Compact, Standard and Large layouts. Nova Text Size starts at 80 percent, can be changed independently, and still respects Android's text scaling. Compact keeps full touch targets.
- Text size and bitrate have small-step buttons alongside touch adjustment and exact entry. The opened editor keeps changes as a draft until Save; Back leaves the saved value alone. ([#368](https://github.com/papi-ux/nova/issues/368))
- Touch opens the Settings search keyboard and filters as you type. Back closes the keyboard before clearing the search or leaving the screen. Settings can hide its supporting menu when the rows need more room.
- Settings, pickers, sheets and Command Center use consistent focus and Back behavior. The Mouse Mode picker takes D-pad focus, and End Session confirmation opens with a focused action.
- Android and Linux add `< Congratulations, Director >` as a separate theme: charcoal with warm white text and red for focus and selection, the same look as the Polaris console's Director theme. Polaris Aurora stays the default, and the theme you already chose is kept.
- Changing themes from Home no longer leaves Nova unresponsive on affected Android handhelds.

**Controller, TV and touch**

On Android:

- After you choose from a list in Settings, such as **Video frame pacing**, focus goes back to the row you came from instead of the header's Back.
- With no saved preset, the first A on Presets opens the editor. A saved preset's **Edit** and **Delete** can be reached with a controller or a TV remote: Right from the preset goes to Edit, then Delete, and Left comes back. A on the preset still makes it the one in use, and Delete still asks first.
- Every control on Network Rules shows Nova's focus ring, so you can tell from the couch what A will press.
- Command Center opens at its top, or on the row you closed it from.
- In Command Center, **HUD position** shows the corner you saved while NovaHUD is off, instead of Custom.
- The update prompt, Working Baseline's comparison, a network test result and other messages that run longer than their panel open with their start in view. The text scrolls in its own area with the buttons still in view under it, and Up and Down scroll it with a controller or a TV remote.
- USB controller changes no longer recreate Library and its game page, which could leave a slow or blank library after ending a stream. The current screen, selection and controller navigation stay in place.

**Play Setup knows the device**

A phone, a handheld and a television shouldn't all start from the same guessed stream settings.

- Stream tiers use the device's display and decoder support to offer Recommended, Max and Custom choices. Custom keeps its own bitrate and automatic setting when you switch to another tier.
- A frame rate you set for a game in Play Setup takes priority over the host's stored automatic profile when the stream starts, while host and device limits still apply.
- Resume follows the running stream's display mode instead of quietly substituting the device's current preference.
- Saved setups keep their numeric overrides and automatic bitrate choice. Changing resolution or frame rate and then entering a manual bitrate keeps that manual choice.
- A host-specific Launch As restriction keeps the host's reason. Spaces use their worker's allowed mode without borrowing the desktop's choices, and an unavailable Space remains unavailable.
- When the PC has something to say about how Steam will start a game, such as Steam asking which version to launch, Play Setup shows the PC's own sentence, on Android and Linux.
- On Android, Play Setup can say how Nova's control connection reaches the host over Tailscale: direct, through a relay or unknown. The answer comes from the host's own Tailscale daemon, never from an address, a hostname or an installed app, and it doesn't cover where video and audio travel. Play Setup also offers Tailscale setup.
- On Android, per-host Network Rules pick one of your saved Settings Profiles for a launch, name the rule that matched, and take a one-launch override. Your active profile and the host's saved settings stay as they are. Network Rules can be found from Play Setup even before you've saved a profile, and then it says why it needs one.

**Command Center, NovaHUD and Doctor**

- On Android and Linux, Command Center brings Live Tuning and Bitrate together in one Stream details page, with a direct bitrate shortcut and a separate, confirmed switch for the host's Live Tuning setting. The overview shows the stream's format and health. Details separate the stream budget, the video target Nova asked for and the target the encoder confirmed, and a short list shows the changes this stream confirmed. A bitrate you set by hand pauses automatic adjustment for this stream only.
- On Android, Stream details shows **Video payload to decoder**, the rate of complete video Nova handed its decoder. It leaves out audio and FEC overhead, and it isn't network traffic or available bandwidth.
- During a stream, the Performance and Debug HUD say briefly when Live Tuning eases the bitrate ("Eased to 14 Mbps") and when it's back to full quality, on Android and Linux. A line names only a bitrate the encoder confirmed, never gives a cause, appears at most once every 30 seconds and fades unless animations are off or Reduce Motion is on. Minimal, Slim and a hidden HUD show nothing new, and PyroWave streams show no Live Tuning line. See [Live Tuning](https://papi-ux.com/docs/live-tuning/).
- NovaHUD shows small chips only when they're true: HDR10 when the host reports it for this device's stream, and the display mode's refresh rate, such as Display mode 120 Hz. A reading that's missing or out of date shows no chip.
- Under Sleep or Wake Host on Android, and in the Library's System menu on Linux, a word says what the PC is doing: Available, Game running, Offline or Status unknown.
- On Android, **Guide button shortcuts** can be turned off to send Guide and held Guide combinations to the host during gameplay. Start + Select still opens Command Center. The option is on by default; it changes Nova's shortcuts, not the controller's host identity. Thanks to timshen91 for [PR #375](https://github.com/papi-ux/nova/pull/375).
- On Android, Doctor's details gain **Explain this reading with AI**. It sends one request, only when you press it, to the AI provider enabled on the paired host, with selected Doctor diagnosis and stream measurements and no names, logs or screenshots. The plain answer sits beside Doctor's own reading and changes no setting. When it isn't available, Doctor says why, from the host's reason: for example that the host's AI provider isn't offered to Nova (try **Explain with AI** in Mission Control), that AI explanations are off on the host, or that the host is busy. It needs Polaris 1.5.0's optional Doctor AI explanation.
- On Linux, Doctor shows the host's own words as they are. **Try first** appears only when the host has a step for you, and the "No verified live fix" line is gone.
- On Linux, Doctor gets fresh host status after Apply instead of relying on a poll that started earlier. A changed session or offer still cancels the action.
- Command Center background opacity works again, independently of the HUD. NovaHUD keeps its corner position, compact readout and sparkline colors. Its numbers tell unavailable or stale measurements apart from healthy ones, and media loss apart from control-channel retries.
- The capture explanation shows GPU encoding alongside CPU capture copies when both are true. A system-memory capture path no longer reads as software encoding, and Doctor's own health verdict stays visible.

**Evidence that stays with you**

- Command Center has **Report This Moment** on Android and **Report this moment** on Linux. It freezes the current client readings into a report on your device. On Android the report adds a short redacted log tail, and only Share Report opens Android's share chooser, which says sharing may pause playback. On Linux, Save writes the readings and a short sampled history to Documents, Nova reports, with no logs.
- Mark a stream you know is good as a **Working Baseline** on Android or a **Working baseline** on Linux, then Compare a later stream against it for the same PC and game. It's a side-by-side of what the client measured, not a verdict, and changes no setting. Clear removes it.
- After a stream ends, Android's **Last Stream** report gives the connection's duration, per-metric averages, missing-frame evidence and why it ended, with a small line of the frame rate over the connection. A Disconnect or Back reads as you leaving the stream, and an End you asked for as yours. The report opens at its top, Up and Down scroll it with a controller or a TV remote, and Save Report keeps it.
- On Linux, after **End Session** or **Disconnect**, a **Last stream** card shows how long the stream was connected at least, frames received and decoded per second, the received video payload rate, missing video frames, and average PC processing and decoder times, with the same frame-rate line. A reading Nova doesn't have says Unknown, never zero. The card never covers play or moves controller focus, and the next stream clears it. See [stream reports](https://github.com/papi-ux/nova/blob/v1.5.0/docs/stream-reports.md#last-stream).
- When a whole stream lost nothing, the report says **0.00% frames missing**, and after an hour with nothing missing it earns a **Clear skies** badge. It still isn't a health grade.
- On Android, moments, baselines and the Last Stream report show the time in this device's time zone, and on Linux, Report this moment and Working baseline do too, as in "Marked 11:00 AM EDT." Saved reports and baselines keep their UTC stamps inside the file.
- Streaming moments record the bitrate the launch really asked for, after metered-network limits, host ceilings and AutoSafe.

**Host Console and Steam from the couch**

- On Android, Host Console opens the host's console in Nova's theme. With Polaris 1.5.0, **Launch** on the console's Mission Control streams the game to this device instead of only starting it on the host. A link to a page outside the console opens in your browser; the console itself never leaves Nova.
- Host Console can take the whole window: Expand at the end of its header, or Y, and Collapse puts it back in its panel. In portrait it takes the full height. Nova opens it the way you last left it on that device. Scrolling or swiping across it no longer moves the panel it's in, and it no longer shows an empty page once you sign in.
- The selected PC menu and Command Center have **Steam**: Open Steam, Open Big Picture and Quit Steam on the paired PC, on Android and Linux. Quit asks again while a game is running. Play Setup shows the chosen mode's Steam policy. It needs Polaris 1.5.0; an older host says so.
- Nova no longer calls Spaces a preview, as in Polaris 1.5.0. What it says about Spaces is otherwise unchanged.

**Steam Controller (2026) on Android**

- Android adds a native Steam Controller (2026) driver over USB, the Steam Controller Puck and Bluetooth LE, with trackpad modes, grip mappings, motion and basic rumble. **System → Set Up Steam Controller** gives a controller or Puck USB access before you start a game, and a USB controller or Puck then moves through the Library, with **Y** to change its layout.
- Bluetooth is off by default. Pair the controller in Android's Bluetooth settings, then turn on **Steam Controller over Bluetooth**, and Nova takes the controller over for each stream.
- On a SHIELD, a cable, the Puck and Bluetooth each passed a hands-on stream. Linux, Steam Deck and Steam Frame keep their existing input paths. See the [Android controller guide](https://github.com/papi-ux/nova/blob/v1.5.0/docs/steam-controller-android.md).
- Command Center takes native controller input while it's open instead of sending menu presses to the game. Held buttons must be released before they can act when the menu closes. Play Setup gets native Steam Controller navigation on its own page.

**Feel**

- On Android, a pairing that finishes says **Paired with** the host's name where it opens, and a stream you start says **Connected to** the host's name as its setup screen clears. A host that was already paired, a failed pairing and a reconnect add nothing, and nothing is shown over a game.
- Nova's haptics each have their own feel: one firm click when a stream connects, one soft long pulse when the host confirms an End, and a short double for an error or refusal you're about to read. A reconnect stays quiet.
- **Settings → Haptic Feedback** really turns Nova's haptics off now. It was there before, but nothing read it. Nova's haptics also follow Android's touch feedback setting, and they're never controller rumble.

**Nova Linux and Steam Deck** (Beta)

The Linux client gets the same attention as the Android one: a quieter Library, controls that fit an 800p handheld, and preferences you can adjust without committing each step.

- Signed updates. Get Nova's guided installer installs an exact Stable or Beta bundle, then **Move to signed updates** puts that Nova, or one it installed earlier, on the matching signed channel. Stable and Beta use the same Nova app, pairing and settings. After that, **Settings → Nova → Nova Updates** checks for a new version, installs it and says when to reopen Nova; automatic installation is optional and waits until Nova is idle. Nova never switches channels by itself. The signed channels and Get Nova's guided installer catch up to 1.5.0 shortly after this release is published, so for a little while they can still offer the previous version. The [Linux update channels](https://updates.papi-ux.com/nova/) page lists the channel installers, if you'd rather install a channel yourself.
- On Steam Deck, Flatpak asks once before Nova may update itself, and Game Mode can't show that question. The guided installer saves that approval for Nova when it moves you to signed updates, so updates work in Game Mode from the start. Without it, Nova now says so instead of claiming the update needs new permissions: switch to Desktop Mode and select **Update Nova** once, and later updates work in Game Mode too. An update that does need new permissions still says so.
- Updates tells an unchecked or failed check from a successful one, clears old progress when a new install starts, and keeps controller focus off Automatic Updates after Check or Update. A copy installed from a downloaded bundle says how to turn on updates, and **Open Nova Downloads** takes you to Get Nova.
- **System → Appearance → Reduce Motion** turns off Nova's interface transitions, including any already under way, and is remembered on the device.
- Hosts, Settings, Library and Play Setup fit landscape handhelds and desktop windows. Smaller resized windows keep actions reachable; Stage uses Regular when the window is taller than it is wide, while keeping the landscape choice. Back clears a Settings search before leaving.
- Appearance offers Compact, Standard and Large controls, the Director theme, and 80 to 130 percent text in one-percent steps. New installations start at 80 percent; existing saved sizes stay as they are. Text and menu-opacity previews apply after Save.
- Command Center has its own background-opacity control and stacks its session actions in narrow windows. HUD text stays readable over video, with debug groups that wrap. NovaHUD follows smaller text settings and reflows Performance readings when space is tight.
- After **Disconnect**, Nova Linux shows that the game is still running: its page has **Resume** and **End Session** where Play was, and the Library header says **Resume your stream** with the game's art.
- End Session outside a stream asks first, the same question Command Center asks, with Keep playing focused, from the Library header, a game's page and the PC's card.
- After End Session, the Library keeps its games while the PC finishes closing the session, instead of showing "Can't load games" until you refresh. If the PC doesn't answer an automatic check, Nova keeps the last list and asks again a few times before it says so.
- View + Menu opens Command Center on the first press, even when the second button lands a moment after the first. Single presses and holds still reach the game.
- When a stream connects, Nova holds your controls back until you hand them to the game, and Command Center's first button now says so: it reads **Continue**, and reopened later it reads Close. The list starts at its top for each new stream.
- Play Setup moves focus to Play when Play becomes available, unless you've already pressed something, and the Library's footer shows B Back only where Back does something. Play Setup names launch modes with the PC's own labels, and Live Tuning reads Unknown, not Unavailable, when the host hasn't reported it.
- Controller navigation supports held-button repeat, the left stick, shoulder paging and Back. First launch opens pairing, and decoder, launch, traffic and capture failures name a cause and a next step.
- Save a PC's MAC address and use Wake PC from its System menu. Nova confirms that it sent the packet; the PC's connection state tells you whether it woke.
- System offers a reviewed Add Nova to Steam action. The first Moonlight handoff explains its limits before launching, and Back cancels it.
- Nova Linux gives a host up to two minutes to finish a SteamOS session switch before launch, and Cancel really cancels. Library focus survives a refresh that lands after you moved.
- Live readings keep coming when the host's session status grows large; Nova reads up to 2 MiB of it.
- Compatible Polaris hosts receive fresh measured video-loss evidence. Decoder refusals and control retries stay separate; missing measurements stay unavailable.
- PipeWire audio recovery no longer occasionally hangs during disconnect when the audio service disappears. Stereo, 5.1 and 7.1 keep the same recovery and shutdown deadlines.
- End Session tells the PC accepting the request apart from verified game shutdown. Space and Select can hold Sleep Host through keyboard repeat, and releasing early still cancels.

**Steam Frame** (Beta)

- v1.5.0 doesn't attach a Steam Frame bundle. Install the Frame Beta from Get Nova with the guided installer, and **Move to signed updates** puts it on the signed Beta channel for ARM64, which carries 1.5.0. Frame stays Beta; it has no Stable channel. It keeps its own pairing and settings, separate from any other Nova on the device.
- On a Frame, H.264, HEVC and PyroWave each streamed 1920×1080 at a requested 60 fps with picture, sound and working controllers. H.264 and HEVC decode through Frame's V4L2 decoder and copy each frame through the CPU; PyroWave decodes with Vulkan and hands frames over as DMA-BUF. That was a short functional check, not a performance result: rates above 60 fps, long sessions, color and clarity are untested. Immersive XR and HDR are separate work, and this isn't Steam Frame Verified support. The [Steam Frame guide](https://papi-ux.com/docs/nova/steam-frame/) covers install, launch and removal.
- Startup and Play Setup use the same backend discovery, so a qualified decoder doesn't appear unavailable just because the device lacks VA-API. The ARM64 route refuses compressed capture layouts it can't safely read.

**Experimental: pacing video by the host's frame times**

- On Linux and Steam Deck, **Host Frame Timing** adds Off, Auto and Source time choices alongside Video Frame Pacing. On Android, **Pace video by host frame times** does the same job. Both are off by default, work with Balanced frame pacing and apply to the next new stream.
- Nova maps the host's frame times onto this device's clock and schedules decoded frames with a bounded buffer at the display's fixed refresh rate. Future frames wait for their time and overdue frames are dropped instead of replaying a backlog. Missing or stale host timing ends the claim with a named reason, and PyroWave on Android keeps its usual presentation.
- NovaHUD and Command Center show the requested timing, the effective mode and any fallback. On Linux and Steam Deck, when Nova paces from the host's frame times and only the host's own pacing is unconfirmed, the HUD says **Host pacing not confirmed** instead of a fallback.
- This is source-time pacing on a fixed refresh display. Neither client requests variable refresh in this version, and **VRR active** needs fresh evidence from the display itself. Short checks ran on a Retroid Pocket 6 and a Steam Deck, both fixed-refresh; variable refresh hasn't been verified on a device.
- The source-clock mapper and bounded playout design draw on [Nonary's VRR18 controller](https://github.com/Nonary/moonlight-qt/blob/1ad5848bd2190ab9dd9eea00d4730740d530ec29/app/streaming/video/ffmpeg-renderers/pacer/vrr/vrrtimingcontroller.cpp). Thanks to Nonary; the retained licence and source revision are recorded in the [acknowledgement](https://github.com/papi-ux/nova/blob/v1.5.0/docs/third-party/source-time-pacing.md).

**Live Tuning and Polaris 1.5.0**

- Polaris 1.5.0 turns Live Tuning on by default. On upgrade, a saved Off is turned on once, including one chosen deliberately before 1.5.0; turn it off again afterwards and it stays off. Command Center's Live Tuning switch changes the host's saved preference, while a bitrate you set by hand turns it off for that stream only.
- With a Polaris 1.5.0 host that asks for them, Nova for Android and Linux report which video packets reached the device and when. The host only watches these reports unless its experimental native step-down is turned on in its config file.
- On such a connection, Nova keeps ENet's own congestion throttle from silently discarding those reports, and no other unreliable control message of Nova's is throttled either. Connections without the reports keep stock ENet behaviour. See [native packet reception](https://github.com/papi-ux/nova/blob/v1.5.0/docs/native-packet-reception-feedback.md).

**PyroWave and SGSR 1** (experimental)

PyroWave still wants a fast local network. It's on Nova Linux, Steam Deck and Steam Frame, and in the separate Nova Beta app for Android; stable Nova for Android doesn't offer it. Auto never picks it.

- Handheld advice uses the calibrated 31 dB target; the room target stays 35 dB. For Android 1080p at 120 fps in 4:4:4, the handheld model suggests about 215 Mbps as a request, rather than the old figure of about 359 Mbps. The scene and network still decide the received rate and quality.
- Automatic raises and Use recommended stay at or below 300 Mbps. Android manual requests can reach 500 Mbps when the host advertises that limit; older hosts keep their 300 Mbps limit.
- With a compatible host, Doctor can offer a reversible PyroWave quality increase on a clean network, or a lower bitrate after sustained measured media loss. Verify checks the result; Undo restores the previous bitrate and Live Tuning state.
- Android Command Center uses ten-percent bitrate steps for PyroWave and 5 Mbps steps for H.264 and HEVC. Devices missing PyroWave's Vulkan features get a reason instead of an unusable choice.
- PyroWave on Android no longer reports the time its CPU call took as decode and end-to-end latency, which it never measured. That reading is unavailable now, and the HUD and counters say frames were submitted, not rendered.
- The standard `Nova-Linux-x86_64-alpha.flatpak` includes PyroWave and checks the device only when you choose that codec. The separate PyroWave bundle is retired; install the standard bundle over it, keeping app data, pairing and preferences.
- Linux PyroWave supports SDR 8-bit 4:2:0. HDR, 4:4:4 and Spaces stay outside this route. Play Setup names an incompatible build, GPU, host or size before launch, can use the host's recommended rate, and offers 10 Mbps live steps with the measured received video rate.
- Nova Beta for Android adds **SGSR 1 upscaling (experimental, PyroWave SDR)** under Settings, Client Stream Defaults, off by default. When an 8-bit PyroWave SDR stream is smaller than your screen and shown in Fit or Stretch, a spatial filter sharpens edges as the picture is scaled up. If it can't run for a stream, the picture is still scaled smoothly and the log says why. SGSR 1 is Qualcomm's Snapdragon Game Super Resolution 1 under the BSD 3-Clause licence, adapted after RubyLight's Vulkan port; the app carries the full notice.
- A new guide, [PyroWave on Android](https://github.com/papi-ux/nova/blob/v1.5.0/docs/pyrowave-android.md), explains stream size against screen size, the bitrate you ask for against what the encoder and the network carry, and how to compare two choices on the same scene.

**TalkBack**

- On a Hosts card, **Open Library** is spoken once instead of again about every second and a half while the card has focus.
- The Last Stream report is read with the frame-rate graph's caption after it.
- **Moment Saved** is announced by its title, then its message.
- Network Rules with no saved profile says why the switch can't do anything yet when the switch takes focus.
- Launch steps are announced as they arrive.

**More fixes**

- Homescreen shortcuts to Steam games launch with the same display mode as Play, so a host set to Windowed Stream no longer refuses the shortcut while in-app Play works. ([#371](https://github.com/papi-ux/nova/issues/371))
- After the host ends a stream, Nova goes back to the Library instead of reconnecting and starting the game again. An automatic reconnect only resumes the stream the host still holds, so a real network drop still resumes.
- **Trusted Pair** shows the PC as paired right away, instead of after you leave Hosts and come back.
- On Android, a PC's menu has **Wake-on-LAN address**, for the MAC address of the PC's network adapter when the host doesn't report a usable one. Leave it empty to use the host's. ([discussion #14](https://github.com/papi-ux/nova/discussions/14))
- An empty or malformed RTSP Session reply no longer crashes the client, and oversized responses are bounded, on Android and Linux. Carried over from moonlight-common-c, with thanks to its authors.
- Shield controller motion during stream startup and malformed decoder packets are handled safely. Older Android versions can open the new panels without loading newer platform Back APIs.
- Android build tools resolve Bouncy Castle 1.85 consistently. Nova's runtime cryptography was already on 1.85; this doesn't change it or add app permissions.

**Side note:** there are a few secrets in About. Tap the version line a few times and see what happens.

**Known limits**

- Nova Linux, Steam Deck and Steam Frame are in Beta, with feature and device coverage still growing. A successful build or automated check doesn't establish every device's performance, audio and controller response or HDR support.
- With TalkBack, some buttons and Command Center rows are spoken with their name twice, like "Close. Close. Button". When a panel opens, TalkBack can put its first focus on the hint bar instead of where Nova put focus, so the Last Stream report isn't read until you move down and back up, and speech can run on for a few seconds after a panel closes. Both are planned for 1.5.1.
- On an Android TV box with little memory, like a 3 GB SHIELD, browsing the Library takes more memory than it should, because Nova decodes each game's hero artwork at full size. It's freed when you leave the Library. A fix is planned for 1.5.1.
- A Steam Controller over Bluetooth works during a stream, Command Center included, but doesn't navigate Nova's Library; use USB or the Puck for that.
- The Tailscale readout and the connection chip describe Nova's control connection as the host's Tailscale daemon reports it, not where video and audio travel. Play Setup's readout was checked on a local network and over cellular. The chip's Tailscale states haven't been seen on a device yet, and peer relay and split-tunnel cases haven't been tried on real networks.
- **Explain this reading with AI** needs an AI provider the host offers to Nova. Its request hasn't been seen from Nova on a device yet.
- SGSR 1 had one hands-on look, on a Retroid Pocket 6 with one scene of Control: to the player, 720p with the usual scaling and 720p upscaled by SGSR 1 looked alike, and native 1080p looked nicer. It doesn't show SGSR 1 improving the picture, matching native resolution, or lowering latency or bandwidth.
- Native packet reception reports were checked on a Retroid Pocket 6, where the throttle never held a report back. Whether they make a stream play better isn't measured.
- A Heroic game in Host Virtual Display may keep running after End Session. Prefer Private Stream for Heroic games.

**Before you update**

- Stable Android APKs keep their names and install over Nova 1.4.13. The separate Nova Beta app (`com.papi.nova.pre`) keeps its own pairing and settings; installing stable Nova doesn't change it.
- Keep in Step starts on for new pairings.
- Nova Linux keeps the same app ID when replacing an older bundle. Keep its app data and never uninstall with `--delete-data`.
- The Steam controls, the Tailscale readout and chip, Launch from Host Console to this device and Explain this reading with AI need Polaris 1.5.0. An older host says so; Host Console opens as before there, and Launch starts the game on the host.

**Thank you**

Thank you to everyone who ran the betas and sent logs, screenshots and reports, you really shaped this one. These are the people whose code, reports and work are in 1.5.0. If something's off, just hit me up on [Matrix](https://matrix.to/#/#papi-ux:papi-ux.com) or open an [issue](https://github.com/papi-ux/nova/issues)!

*Code*

- [timshen91](https://github.com/timshen91): the Guide button shortcuts setting, from [PR #375](https://github.com/papi-ux/nova/pull/375).

*Reports and testing*

- [fish1917](https://github.com/fish1917): asked for a Wake-on-LAN address you can type in, in [discussion #14](https://github.com/papi-ux/nova/discussions/14).
- [JL-Partridge](https://github.com/JL-Partridge): the bitrate dialog whose Save a TV remote couldn't reach, in [#368](https://github.com/papi-ux/nova/issues/368).
- [JPT62089](https://github.com/JPT62089): how much of a phone's screen the menus took in portrait, in [#369](https://github.com/papi-ux/nova/issues/369), then tried the fix in the beta.
- [mnofrizal](https://github.com/mnofrizal): homescreen shortcuts to Steam games that the host refused, with the host's logs, in [#371](https://github.com/papi-ux/nova/issues/371).

*Built on*

- [Antoniscool123](https://github.com/Antoniscool123)'s [moonlight-android PR #1619](https://github.com/moonlight-stream/moonlight-android/pull/1619), which the Steam Controller (2026) USB transport adapts.
- [Granite](https://github.com/Themaister/Granite), which PyroWave is built with.
- [moonlight-android](https://github.com/moonlight-stream/moonlight-android), which Nova for Android grew from, and [moonlight-common-c](https://github.com/moonlight-stream/moonlight-common-c), which every Nova build streams through, including its [RTSP hardening](https://github.com/moonlight-stream/moonlight-common-c/commit/7b026e77be62175104640e7e722b758df6d3d0d7).
- [Nonary](https://github.com/Nonary)'s [VRR18 controller](https://github.com/Nonary/moonlight-qt/blob/1ad5848bd2190ab9dd9eea00d4730740d530ec29/app/streaming/video/ffmpeg-renderers/pacer/vrr/vrrtimingcontroller.cpp), which source-time pacing draws on.
- [PyroWave](https://github.com/Themaister/pyrowave) and the bitrate model its author published.
- [Qualcomm's Snapdragon Game Super Resolution 1](https://github.com/SnapdragonGameStudios/snapdragon-gsr), the SGSR 1 upscaler.
- [RubyLight](https://github.com/RamazanKara/Rubylight), for its Vulkan port of SGSR 1 and the PyroWave bitrate measurements in the PyroWave on Android guide.
- [SDL](https://github.com/libsdl-org/SDL)'s Steam Triton driver, which the Steam Controller (2026) protocol layout adapts.

**Downloads**

| Your device | File |
| --- | --- |
| Most Android phones, handhelds, tablets and TVs | `Nova-Android-arm64-v8a.apk` |
| 32-bit Android, including Shield models with a 32-bit app ABI | `Nova-Android-armeabi-v7a.apk` |
| Android x86_64 devices and emulators | `Nova-Android-x86_64.apk` |
| Linux and Steam Deck (Beta) | The guided installer from [Get Nova](https://papi-ux.com/downloads/?product=nova) for signed updates, or `Nova-Linux-x86_64-alpha.flatpak` |
| Steam Frame (Beta) | The guided installer from [Get Nova](https://papi-ux.com/downloads/?product=nova); no Frame bundle is attached to this release |

Each attached file has a `.sha256` checksum beside it. Choose Android by its app ABI, not the processor name. The Linux bundle keeps its old `alpha` filename for compatibility; the client is Beta.

## 1.4.13 - 2026-09-24

A Desktop entry that answers for itself and a Command Center that stays where you left it. Nova 1.4.13 is matched with Polaris 1.4.13. Experimental PyroWave is available in Android beta builds and the separate Linux bundle described below; the stable Android APKs do not enable it.

**PyroWave on Android (experimental, beta builds only)**

- Nova can decode PyroWave, an intra only wavelet codec that runs as plain Vulkan compute rather than on a hardware video decoder. A lost packet costs one frame instead of everything up to the next keyframe.
- In an Android beta, pick it under Video codec in Play Setup or the client stream defaults in Settings. The beta installs beside stable Nova with separate pairing and preferences. Use a compatible Polaris host with the PyroWave encoder, such as the official Polaris 1.4.13 Linux packages; custom builds can omit it.
- It wants a wired link at a couple of hundred megabits. It is not a codec for wifi, and it is not a replacement for HEVC or AV1.
- The Android decoder supports 4:4:4 and HDR10, but HDR also needs compatible client presentation and host capture delivering ten-bit frames with HDR metadata. End-to-end PyroWave HDR has not been validated here. Ordinary KDE/GNOME desktop portal capture cannot satisfy the HDR request; on a KDE HDR display, KMS capture can also deliver FP16 frames that PyroWave cannot read, even for an SDR request. Start with a supported SDR capture path.
- The HUD reports the network's loss rather than your device's, and it tells you the bitrate this codec wants rather than judging it at a setting it cannot meet.
- A damaged frame can still be drawn when both lowest-frequency bands are intact and at least 90 percent of its blocks are present. Frames below the decoder's minimum are dropped; packet loss can still cause visible freezes.

**Desktop, and the screen it runs on**

- Desktop opens from a client that has picked a display mode of its own. Nova used to be refused by the host for asking, and the refusal now says what it was about.
- The Desktop entry answers for itself. It mirrors the screen on the desk by default, whatever the host's default display is, and its picker offers only what can actually happen.
- **Screen To Add** and **Screen Scale** are per device, in Play Setup. A screen the host creates is sized from this device rather than from the stream, and the scale decides whether it can be read: a 2560x1600 desktop is comfortable on a monitor and unusable on a ten inch tablet.

**Command Center**

- It stays open when you change a setting, instead of closing and making you find your way back.
- The Play Setup legend follows the card you are on by name rather than by position.

**Nova Linux (Alpha)**

- Releases built with the separate-asset workflow include `Nova-Linux-PyroWave-x86_64-alpha.flatpak` and its checksum for explicitly testing PyroWave. It replaces the standard Linux app under the same ID; reinstall `Nova-Linux-x86_64-alpha.flatpak` from the same release to return, keeping your app data. Older releases, including beta.3, did not attach this experimental bundle.
- Choose **PyroWave · Experimental** in **Play Setup → Video Codec**, with a compatible Polaris host and the normal Desktop destination. This Linux route supports SDR 8-bit 4:2:0; HDR, 4:4:4 and Spaces are not supported. Auto does not choose the codec. Vulkan device compatibility, sustained performance and real stream quality still need device testing. The bundle has no automatic stable/beta feed.


- It says what the host said. A refused launch now carries the host's own reason instead of a generic failure.
- It ships Nova's own icon.

**Beta releases**

- A beta is published as a prerelease, tagged `v1.4.13-beta.N`. On Android it installs beside stable Nova with separate pairing and preferences. Linux Flatpak bundles use the same app ID and replace the installed Nova bundle; they are not separate beta apps. Testing is opt-in.
- A beta's APKs are named `Nova-Beta-Android-<abi>.apk`, so an updater watching the stable filenames never picks one up by accident. To follow the beta channel, add it to Obtainium as its own app: [add Nova Beta to Obtainium](https://apps.obtainium.imranr.dev/redirect?r=obtainium://app/%7B%22id%22%3A%22com.papi.nova.pre%22%2C%22url%22%3A%22https%3A%2F%2Fgithub.com%2Fpapi-ux%2Fnova%22%2C%22author%22%3A%22papi-ux%22%2C%22name%22%3A%22Nova%20Beta%22%2C%22additionalSettings%22%3A%22%7B%5C%22apkFilterRegEx%5C%22%3A%5C%22Nova-Beta-Android-arm64-v8a%5C%5C%5C%5C.apk%24%5C%22%2C%5C%22versionExtractionRegEx%5C%22%3A%5C%22v%28.%2B%29%5C%22%2C%5C%22matchGroupToUse%5C%22%3A%5C%221%5C%22%2C%5C%22includePrereleases%5C%22%3Atrue%7D%22%7D). It tracks `com.papi.nova.pre`, which is the package a beta installs as.

## 1.4.12 - 2026-09-22

Nova comes to the Steam Deck as an Alpha, Spaces open Heroic and Lutris beside Steam, and Watch works whatever size your screen is. Nova 1.4.12 is matched with Polaris 1.4.12.

**Nova for Steam Deck (Alpha)**

- A native SteamOS client, attached to this release as `Nova-Deck-x86_64-alpha.flatpak`. It pairs on its own with a PIN or Trusted Pair, browses the Library with its artwork, runs Play Setup, and streams with native video and audio, Command Center and NovaHUD.
- Controllers get players, rumble and deadzones, and keyboard and mouse work from the first build.
- Add it to Game Mode once and launch it like any game. The [Steam Deck guide](https://papi-ux.com/docs/nova/steam-deck/) has the three commands.
- It is an Alpha, for anyone who wants to try it early: the mouse follows the pointer on screen, relative aiming and touch modes are not in yet, and some Android features are still partial. Try it and tell us what breaks, on GitHub or in the Matrix room.

**Spaces With Heroic and Lutris**

- A Space can open Heroic Games Launcher or Lutris beside Steam. Its library loads, and Change Space says which launcher each Space opens.
- A game with no artwork gets a poster with its name on it, so a Heroic or Lutris library is no longer a row of identical tiles.
- A library that cannot be read says which entry and what was wrong with it.

**Watch Stream**

- Watch works whatever resolution this device would ask for. Nova takes the running stream's mode, codec and depth before it asks, so the host does not refuse it.
- Watch is offered only when there is a stream to watch, so a game left open on the host no longer turns every card into Watch Stream.
- A watcher refused an HDR stream is told which reason holds: this device cannot decode it, or Request HDR is off in Settings.

**Hosts**

- A host's card has a state lamp and badges, uses the width of the screen, and no longer cuts what it says.
- Manage opens a rebuilt sheet, and Wake Host reads Sleep Host when the machine is already awake.
- Deleting a PC asks it to forget this device, so pairing again no longer leaves a second entry on the host.
- A sheet's actions scroll, so Delete PC can be reached on a landscape handheld.

**Play Setup, the Game Page and Artwork Studio**

- Play Setup plans resolutions from this device rather than from the host.
- Play Setup keeps its legend in sight and explains the row the cursor is on, and shows text it had to cut when you ask for it.
- Artwork Studio and the game page use the whole screen, and the keyboard stays down until you pick a search field.
- Every screen follows the device when it is turned or resized.

**Under the Hood**

- BouncyCastle 1.85 closes two advisories in the library that signs Nova's pairing certificate.
- A Space's Command Center shows its health line once, and Live Tuning says Fixed there.

Spaces with Heroic and Lutris, and Watch knowing the mode up front, need Polaris 1.4.12. An older host's Watch refusal is read and the watch asked again once.

## 1.4.11 - 2026-09-19

Retroid handhelds look and play like a console, NovaHUD reads at a glance in every layout, and couch co-op shows who is who. Nova 1.4.11 is matched with Polaris 1.4.11.

**Handhelds**

- Hide System Bars takes the clock and navigation bar away from Nova's screens, on by default on gaming handhelds. Sheets and dialogs keep them hidden too, and so does End Session over a game.
- Artwork runs edge to edge behind the status bar.
- The Retroid D-pad works right after a touch, without pressing A first.
- 4:3 screens get layouts that fit: the game page action row, the welcome screen and the game details.

**NovaHUD**

- Minimal, Performance and Debug read the way Slim does: each number glued to its label, and nothing boxed.
- Made transparent, the HUD no longer shows a faint box behind each number.
- Debug groups its numbers under HOST, NET and CLIENT, each headed by that layer's health, so the part that went amber and the numbers that explain it line up. It takes half the height it did.

**Couch Co-op**

- Players in Command Center lists who is player 1, 2 and so on, and names a controller that has not pressed a button yet.
- Reassign lets everyone press a button again in the order you want, without ending the stream.
- On a handheld whose own controls are built in, those controls stay player 1, and a paired controller becomes player 2 instead of merging with them.

**Clearer Answers**

- Play Setup describes the place you picked for a game, not the host's reason for its default.

Players and Reassign work with any host. The rest of couch co-op on the host side, and Host Virtual Display on KDE Plasma, need Polaris 1.4.11.

## 1.4.10 - 2026-09-18

Sleep your host from the couch, and stay in the game when the connection hiccups. Nova 1.4.10 is matched with Polaris 1.4.10.

**Sleep Host**

- The host power button reads the host now. A host that can sleep offers Sleep Host, and you press and hold to use it.
- A short countdown with Cancel runs before anything is sent, and leaving the screen during it calls the sleep off.
- The button reads Sleeping… until the host answers, and only one request goes out.
- Nova says the host is asleep only once it really is, and shows the host's own reason when it stayed awake.
- Hold Wake Host on a host that is not offering sleep, and Nova tells you why and where to change it.
- Sleep Host works with a controller's A button and as a TalkBack action. The button shows an open eye to wake and a closed eye to sleep.

**Stay in the Game**

- A dropped connection reconnects by itself instead of freezing on the last frame.
- A USB or Bluetooth mouse controls the game again.
- An open library picks up host changes, such as a new cover saved in the Polaris console, within about half a minute.

**Clearer Answers**

- Command Center's Doctor says when a Display Mode Override on the host replaced the resolution you asked for, and where to clear it.
- Touch targets on the dashboard's top buttons are larger, and the collapsed rail shows icons only.

**Steam Deck Preview**

- The D-pad works again, touch can pick a game, long libraries fit on screen, and focus is easy to see.
- A launches, B goes back, and the host picker moves into the top bar.

Sleep Host and the Display Mode Override notice need Polaris 1.4.10 with Allow Clients To Sleep This Host turned on for sleep. Automatic reconnect needs a Polaris host, and the library refresh works with Polaris 1.4.9 too. The mouse fix works with any host, Sunshine included.

## 1.4.9 - 2026-09-16

A calmer library and a Play Setup that says where your game opens. Nova 1.4.9 is matched with Polaris 1.4.9, bringing a tidier top bar, Steam Big Picture that moves with you between Desktop and your Spaces, and more room for your posters.

**A Calmer Top Bar**

- The landscape top bar keeps two groups: the host on the left, and your Space, Options and System together on the right. The Space control sits directly left of Options instead of floating in the middle.
- Your Space is always a button. The chooser always lists Desktop, and when Desktop Access is off for this device it says so and points to the Spaces page in Polaris. A device with only one place to play is told that plainly.
- Desktop reads as This computer rather than Your Space, and Space initials ignore symbols in a name.
- The bar never scrolls sideways. On a narrow screen or with larger text it lets the least important details go first, and Options and System always keep their full size.
- The result count and layout name leave the bar. The Options sheet already shows the count beside its title and offers the layout.
- A card appears in the bar only for something to do right now: a live game, with Resume Stream highlighted and End Session beside it, or a library that is empty or hidden by filters.

**A Clearer Play Setup**

- Steam Big Picture in a Space and Steam Big Picture on Desktop count as the same place to play, so Play Setup can move between them. This needs Polaris 1.4.9, which marks its Desktop Big Picture entry.
- A place you cannot choose says why and where to go instead, such as Change Space in the Library.
- A game in a Space says once that it runs there with its own Steam sign-in and saves, and shows what the Space resolved, without a fallback warning or a profile label.
- Where a game opens is one set of cards at the top of Play Setup, and the place it opens in takes focus first.
- The plan column fits the screen, so its last lines are no longer cut off on 1920x1080 handhelds.

**Room for Your Posters**

- Posters sit directly on the backdrop, lined up with the top bar, with no box around them and more room for your library.
- A focused poster has room to rise without touching the top bar, including after scrolling.
- The backdrop uses a game's real hero artwork. Entries without one, such as Desktop, show the ambient background instead of a stretched poster.
- The backdrop no longer fades out and back in when the library refreshes play times, and the bottom of the poster wall fades without a darker band.

**For Testers**

- Nova builds installed beside the release app, such as Nova Debug, pair under their own name, for example RetroidPocket6 Debug, so a host lists them apart.

Steam Big Picture pairing in Play Setup needs Polaris 1.4.9. Everything else works with the Polaris you already run, and the Spaces pieces with any Polaris host that offers Spaces. Spaces remains an early preview for configured Polaris hosts.

## 1.4.8 - 2026-09-16

More of your library, right where you play. Nova 1.4.8 is matched with Polaris 1.4.8, bringing a familiar game library to Spaces, more frame-rate choices and controller settings that fit each game.

**Your Space, Your Library**

- Browse game posters in your selected Space, or open Steam Big Picture to sign in and choose a game.
- Your Space sits with the library controls: beside the host name in landscape, on its own row under the header in portrait, with its status and Change Space next to it.
- Every Space status reads the same everywhere, in Nova and in the Polaris console: Ready, Starting, Playing, In use, Stopping, Unavailable, and Status unknown while a check is failing. The chooser marks your current Space, shows a status chip on each row, and lets you browse a Space that is starting, stopping or in use.
- A device with no Space assigned, or a host that cannot offer its Spaces right now, says so and points at the Spaces page in Polaris instead of showing an empty library.
- Resume a session or leave it with a clear explanation of what will stop.
- Keep touch and controller navigation within reach, including on smaller screens and with larger text.

**Play Your Way**

- Choose 144, 165 or 240 FPS when your display and host support them.
- Match face buttons by label or position for each game, especially useful when switching between console layouts.
- See the console and emulator alongside supported emulator games in your library.

**Less Guesswork, More Playing**

- Launch problems now show the host's explanation and suggested fix instead of a bare error code.
- Play Setup explains why a stream is using SDR and points out when Request HDR is switched off.
- Changing Spaces cancels an unfinished connection check, so a late reply cannot overwrite your new selection.
- A Space that cannot start shows the host's reason, with Try Again and Back to Library; a tap beside the sheet no longer ends the attempt.
- Nova asks a host about Spaces only when that host has them, waits no more than twelve seconds on a Space check before offering Cancel, and keeps its stars still while a screen covers them or the device is saving power.
- Play Setup checks where a game can play in one pass, offers a Space's Steam when the game is not installed there, and turns Play into Retry Space Check when a check fails.

**Before You Try Spaces**

Spaces is an early preview for configured Polaris hosts. The public Docker runtime download is not available yet, and guided setup allows one active Space. Handheld audio remains under investigation. The [Spaces Guide](https://github.com/papi-ux/polaris/blob/v1.4.8/docs/spaces.md) explains setup and current limits. Ordinary streaming works as usual.

Higher frame rates are targets, not performance guarantees. Update Polaris and Nova together for the new library and launch guidance.

## 1.4.7 - 2026-09-12

Matched client for Polaris 1.4.7: the landscape library gives its screen back to the games.

- The library in landscape was spending more than half its height on chrome, and the wall of games got one row and a sliver of the next. The host name, the game you were last playing and the menu buttons now share one strip instead of two stacked bars that were each about half empty, and the controller hints are drawn over the grid rather than on a slab of their own.
- The grid measures the space it actually has and picks a column count that fits whole rows in it, instead of taking a fixed number and letting the leftover fall where it may. Compact shows two full rows and a peek of the third where it used to show one row; Grid keeps larger artwork and takes a real peek instead. On a Retroid Pocket 6 that is fourteen covers where there were six. (#300)
- Compact means something now. It described itself as a materially denser browser while only ever adding a single column, so it showed the same one row Grid did.

## 1.4.5 - 2026-09-10

Matched client for Polaris 1.4.5: Live Tuning that follows the host, a Launch button that says what it will do, a library card whose focus you cannot miss, and a Steam Deck shell that reads real hosts and hands games to Moonlight-Qt.

- Live Tuning is one host setting now. Command Center and NovaHUD show the state the host confirmed, tell the requested bitrate from the applied one, and say Saving while a change is on its way instead of guessing. The row stays under your controller cursor while it saves; disabling it mid-press used to wash the whole screen until the menu closed. (#293, #296)
- The Launch button on a game's page now reads the frame rate you chose in Play Setup, so a 120 FPS choice says 120 FPS before you press it. The A badge is gone from that button, and the focused button gets a clearer ring and fill so the controller highlight is easy to see.
- The library's Review & Launch button drops its A badge and lights up clearly when focused, the same treatment the game page's Launch button got.
- Launching on a Sunshine host works again. Since 1.4.0 the launch gate identified the host by probing a Polaris-only route and treating anything it could not read as a reason to refuse with "Update Polaris before launching". Sunshine answers an unknown route with a malformed reply that Android reads as a protocol error, so every Sunshine host was blocked. Nova now reads the host family from GameStream serverinfo, the route every host answers the same way, and launches a stock host with local settings. Polaris hosts are identified exactly as before. (#291)
- Steam Deck shell (Linux, experimental): reads your paired hosts and the Polaris library through Moonlight's own pairing, hands the highlighted game to Moonlight-Qt from the launch card, ships as a Flatpak that registers itself with Steam for Game Mode, forwards the display it is on when launching from inside the sandbox, probes hosts concurrently, and keeps an authenticated fallback when a probe fails. (#287, #288, #289, #290, #294)

## 1.4.4 - 2026-09-06

Matched client for Polaris 1.4.4: Wake Host, a Command Center that leads with the verdict's explanation, a MangoHud-style Slim HUD, decode time and a network row in Debug, and labels that say what they do.

- The library's Start Polaris button is now Wake Host, which is what it does. It tells a sleeping host apart from one that is awake with Polaris down: the first gets a wake packet, the second gets told to start Polaris on the host or enable headless boot. The timeout message says that a wake packet only reaches a sleeping host from its own network.
- The library's Continue card says Play when the host is not running the game, and Resume only while it is.
- Command Center puts the Doctor's reading and the Stream card right under the session strip, where the verdict they explain lives, then Overlays, Controls, Session, and the full Quick Keys grid. Esc, Meta, and Alt + Enter stay pinned under the strip, one reach from the top.
- Command Center picks the HUD layout with four buttons instead of cycling blind, keeps Close, Disconnect, and End Session fixed above the scrolling sections, folds the two opacity preset strips behind their rows, and slides out on Close, B, and Back the way it already did on scrim and drag.
- Command Center's Doctor card no longer opens its advice by repeating its own title, and the subtitle reads "Session controls for…" instead of promising Quick Keys first.
- NovaHUD gains a Slim layout, a one-line bar in the MangoHud spirit: the health bar, the frame rate with its last minute drawn beside it, then decode time, round trip, and bitrate with inline labels. Guide + Y now cycles Minimal, Performance, Debug, Slim.
- NovaHUD Debug shows decode time (DEC), graded against the frame budget at the target rate, plus host processing latency (HOST) and incoming against rendered frame rate (IN / OUT). That is the rest of what the legacy stats text knew, inside the HUD.
- NovaHUD Debug gains a network row: packet loss in the current window (LOSS), graded so zero is the only green, round-trip jitter (JIT), and frames lost this session (DROPS).
- Stats Overlay toggled from Command Center works on a stream that started with it off, and the toggle is remembered in Settings. Turning it on turns Nova HUD off for the next stream too, and the reverse.
- NovaHUD reads the decoder's structured sample only. The decoder no longer builds the legacy overlay text while just the HUD is showing, and the HUD updates once per sample instead of twice.
- The HUD Position setting is gone. It never did anything; drag the HUD to place it.
- versionName 1.4.4, versionCode 46; installs cleanly over 1.4.3.
- Publishes signed ARM64, ARMv7, and x86_64 APKs plus SHA-256 sidecars.

## 1.4.3 - 2026-09-05

Matched client for Polaris 1.4.3: a launch crash fix, honest artwork search errors, complete resolution lists, and a tidier Command Center and NovaHUD.

- The modern Settings resolution and FPS lists now offer the device's native modes and your custom resolution or refresh rate, the way the legacy view always did.
- Starting a stream with the device held in portrait no longer crashes Nova.
- Artwork search failures say what is wrong: no SteamGridDB key, a rejected key, or rate limiting, using the codes Polaris 1.4.3 and newer send.
- Command Center puts Quick Keys, Controls, and Session first; Doctor, Stream, Sync, and Advanced follow. The session strip still carries the health verdict at the top.
- Close is the primary Command Center button. Disconnect stays quiet and End Session reads as destructive.
- The Doctor card leads with the finding, keeps one action, and shows evidence only when Doctor graded something as actionable. It no longer repeats under Overlays.
- The Stream card (formerly Launch preset) drops the sentence the strip and Doctor already show. The session pill names the mode and encoder; capture path, mode source, and role move to the detail line.
- Overlays gain a HUD Mode row that cycles Minimal, Performance, and Debug, and Stats Overlay says it is the legacy Moonlight text.
- The host safe profile card moves under Advanced and says it is observational.
- NovaHUD: recovery reads SAFE instead of REC, the 1% low tile shows the number once, control channel retries read Link retries, bitrate and codec drop the accent color, and the Debug header shows the short mode name.
- versionName 1.4.3, versionCode 45; installs cleanly over 1.4.2.
- Publishes signed ARM64, ARMv7, and x86_64 APKs plus SHA-256 sidecars.

## 1.4.2 - 2026-09-04

Matched client for Polaris 1.4.2.

- Pick the encoder per game in Play Setup. Auto can fall back; an explicit NVENC, VA-API, Vulkan, VideoToolbox, or software choice fails closed instead of switching.
- The choice is remembered per game and carried through pinned shortcuts.
- NovaHUD treats SHM capture as stream topology, not a health failure, so healthy streams stay green while Doctor, sync, HDR, decoder, and pacing evidence still raise attention when needed.
- Polaris owns encoder probing, fallback, and launch policy; Nova only carries the per-game request. Older hosts keep their configured default.
- Steam Input remains manual and read-only.
- versionName 1.4.2, versionCode 44; installs cleanly over 1.4.1.
- Publishes signed ARM64, ARMv7, and x86_64 APKs plus SHA-256 sidecars.

## 1.4.1 - 2026-09-03

Nova 1.4.1 is the matched client for Polaris 1.4.1. It makes the selected host encoder understandable in Play Setup, keeps capability-only Doctor evidence informational, adds the typed Hyprland Desktop Takeover choice, and tightens controller focus on Android TV.

Android TV Command Center now takes focus as soon as it opens, starting on a safe session-status anchor while host diagnostics load so a remote or controller can navigate instead of sending input back into the stream. Gamepad A activates the focused control and B closes the drawer without leaking either press to the game. Closing Command Center explicitly returns Android window and controller focus to the live stream, so the game accepts input immediately without restarting Nova. Xbox-style controllers that report View/Select as Android Back can open it with Start + Back, and consumed Command Center chords no longer fall through into long-Start mouse emulation. Resolution choices show dimensions only; the separate Frame Rate row remains the source of the actual launch cadence instead of every resolution displaying a stale `x60` suffix. Debug builds now carry an amber bug badge on both the launcher icon and Android TV banner, keeping test installations visibly distinct from release Nova. Play Setup accepts Polaris' Hyprland-only Desktop Takeover mode as typed host authority, carries it unchanged through deterministic preflight, and names its temporary display and restore behavior explicitly.

Play Setup now presents Polaris' detected GPU driver, automatic encoder policy, preferred encoder, selected encoder, fallback, and reason as player-readable rows. Profile summaries no longer expose raw `height: paired_client`-style provenance; they describe what will happen while retaining the typed host evidence for diagnostics. NVIDIA remains on NVENC by default, Intel remains on VA-API, and compatible AMD private-stream hosts can surface Polaris' live-validated experimental Vulkan choice without requiring Nova-side tuning.

Doctor now consumes the host's authoritative overall `status`, `severity`, and `traffic_light`. An exact healthy verdict is not turned into **Needs attention** by the informational `live_bitrate_control` Watch capability, while a partial verdict or contradictory hard failure still fails closed. Auto Quality and NovaHUD share that classifier so the same payload cannot appear Stable in one surface and unhealthy in another.

The Android build-tool graph pins Netty 4.1.137.Final across its constrained modules, closing the CORS `Vary` header advisory. Kotlin 2.3.21 remains in place until a stable 2.4.20-or-newer toolchain is qualified; Gradle build caching and KAPT incremental cache deserialization remain disabled as the existing mitigation. Steam Input remains manual and read-only.

### Release packaging

- Bumps the Android app to versionName 1.4.1 and versionCode 43 so it installs cleanly over Nova 1.4.0/42.
- Publishes signed ARM64, ARMv7, and x86_64 APKs plus portable SHA-256 sidecars through the GitHub release workflow.

### Validation notes

- The exact release-prep candidate must pass JVM tests, strict lint, public hygiene, and three-ABI release assembly before merge.
- Final publication remains gated on exact signed-artifact identity and signer continuity, a preserved-data install and launch on the Retroid Pocket 6, the Control 120 FPS smoke, accurate encoder/Doctor presentation, and clean teardown with the host restored.
- Nova does not enable experimental Vulkan on its own; Polaris owns detection, probing, fallback, and launch policy.

## 1.4.0 - 2026-09-01

Nova 1.4.0 starts a matched product line with Polaris 1.4.0. Doctor stays evidence-first: frame-pacing observations remain visible without a contradictory Stable state or network blame when media loss and RTT are clean. Raw counters are sampled independently of HUD visibility and streamed only to a capable paired Polaris under the exact active-owner session identity; Nova sends no derived loss percentage, diagnosis, action, or setting. While a stream is active, Nova polls Polaris once per second—faster than the host's two-second live-evidence window—so Command Center and NovaHUD can show the diagnosis associated with a current adaptive-bitrate change instead of a 15-second-old view. Duplicate-only or static content is not promoted into a pacing diagnosis without source-cadence evidence.

Launch presets are deterministic and carry field-level provenance, including separate width, height, and FPS sources when High FPS locks only cadence. Choosing a resolution now changes width and height only, preserving the resolved stream FPS unless the player explicitly chooses a different FPS target. Nova sends the resolved launch envelope directly with an exact resolved HDR value, preserves a metered bitrate as a one-launch lock, and never consumes history, AI output, or an old recovery record. AI output is informational explanation only and cannot replace measured evidence, confidence, actions, or settings.

Play Setup keeps host-wide choices such as Headless Dongle visible without presenting them as selectable per-game overrides. A stale per-game Headless Dongle choice from an older Nova is retired on upgrade. Pressing a host-only card opens the matching Polaris settings surface, while launch-mode and capture-path descriptions lead with display, privacy, and performance impact before backend terminology; Headless Dongle Privacy blanks the real panel after one-time portal approval is saved, keeps it on during that approval, and Off leaves it active.

Play Setup now remembers each game's explicit resolution and offers frame rate as an independent row, so choosing one no longer silently rewrites the other. The saved choices are revalidated against the current display and panel capabilities, and unrepresentable pins are retired instead of being applied invisibly. Thanks to Fabian Zettl for contributing the resolution and frame-rate work in #265 and #266.

Every optimize result is bound to the canonical app UUID or ID and the exact topology that will launch. Host default remains distinct from an explicit Desktop choice, and a later mirror/private Steam decision forces re-resolution instead of reusing a different topology's preflight. Duplicate app titles no longer share a launch-preset preference.

Nova rejects malformed resolved-field provenance and legacy Polaris optimization responses that do not provide both the deterministic resolved-profile and versioned topology-assertion contracts. Host identity is scoped to the launch attempt and fails closed on timeout or ambiguity; only a positively identified stock host may launch without the marker. This prevents Nova 1.4.0 from launching through a Polaris version that could still apply historical or AI-derived settings or ignore a changed host topology.

Pacing offers **Recheck** or manual guidance. **Auto Fix** is reserved for authenticated, reversible same-stream bitrate changes backed by measured loss or RTT evidence, with host-side verification and rollback. Legacy next-launch recovery records are deprecated, non-applicable, and cancellable only; they cannot change optimization or launch.

Live Doctor actions and paired bitrate/adaptive controls carry the exact app-session token and numeric stream generation. Nova rejects missing, malformed, stale-generation, or mismatched responses, and a newer singleTask launch intent replaces a validated pre-surface connection instead of inheriting the previous intent's host, app, or resolved profile.

The HUD is observational and never changes bitrate merely because it is open. Nova does not request or apply an automatic MangoHud, DXVK, VKD3D, or game-process FPS limiter. User-authored host/game settings remain untouched. Steam Input remains manual and read-only.

Game detail keeps Launch as the primary action and gives Play Setup and Reset Game Profile the stronger text treatment. Pin to Home Screen and Artwork Studio are compact, state-aware icon actions, so secondary tools remain available without competing with getting back into the game. Pinned shortcuts now use the selected game's artwork, loading it off the UI thread and cancelling duplicate requests.

### Release packaging

- Bumps the Android app to versionName 1.4.0 and versionCode 42 so it installs cleanly over the accepted 1.3.9/41 candidate.
- Publishes signed ARM64, ARMv7, and x86_64 APKs plus portable SHA-256 sidecars through the GitHub release workflow.

### Validation notes

- The exact release-prep candidate must pass JVM tests, strict lint, public hygiene, and three-ABI release assembly before merge.
- Final publication remains gated on the exact signed ARM64 artifact: package/version identity, signer continuity, preserved-data install and launch on the Retroid Pocket 6, the Control 120 FPS frame-pacing case, read-only Recheck, verified live bitrate Auto Fix/rollback, unchanged relaunch settings, and clean teardown with the host restored.
- Steam Input mutation and hidden game-process limiting remain unavailable.

## 1.3.8 - 2026-08-25

Nova 1.3.8 makes high-FPS launches match what Play Setup says, keeps handheld controls inside the viewport, and makes recovery status honest instead of leaving stale warnings behind.

Play Setup now sends one composed launch-tuning request for High FPS, shows the difference between what Nova requested and what Polaris granted, and keeps Settings presets from silently rewriting FPS or share-panel culling choices (#245-#247). Compact Handheld touch controls stay fully inside the viewport on narrow devices (#250).

Command Center and NovaHUD now distinguish active recovery from fallback, retire stale recovery breadcrumbs, and keep authenticated Doctor receipt ownership across stream resume (#249, #252-#254). Steam Input evidence remains visible as manual guidance in this release. Automatic Steam profile Fix, Apply, and Undo are not offered.

Android TV banner branding is refreshed to match the current Nova identity.

### Release packaging

- Bumps the Android app to versionName 1.3.8 and versionCode 40.
- Publishes signed ARM64, ARMv7, and x86_64 APKs plus portable SHA-256 sidecars through the GitHub release workflow.

### Validation notes

- The exact release-prep candidate must pass JVM tests, strict lint, public hygiene, and three-ABI release assembly before merge.
- Final publication remains gated on the exact signed ARM64 artifact: package/version identity, signer continuity, in-place install and launch on the Retroid Pocket 6, controller-first focus, one Control stream, Command Center Doctor read-only behavior, and clean teardown with the host restored.
- Steam Input profile mutation and Undo remain deliberately unavailable in this release. Doctor continues to report evidence and manual guidance without changing Steam files.

## 1.3.7 - 2026-08-19

Nova 1.3.7 adds a user-controlled problem-report handoff, stops offering a per-session display choice the host cannot honor, and adds the two Steam Big Picture chords that were still unreachable from many streaming controllers.

**Report a problem** is available from both Settings implementations and after a recorded crash. Nova now keeps a bounded rotating log, records an uncaught-crash marker without replacing Android's own handler, applies the same credential-name redaction cases as Polaris, and opens Android's system share sheet so the user chooses the destination every time (#241). The client transport for posting a report to a capable paired Polaris host is present, but the user-facing report action is not wired to it and does not automatically upload a report; the share sheet is the shipped path.

Play Setup reads Polaris' `session_overridable` field and disables a topology-changing mode such as Headless Dongle for a one-session choice while leaving it available under Every Game/default host configuration. Older Polaris hosts omit the field and remain fully selectable (#239). Command Center Quick Keys and the classic More Keys sheet add Ctrl+1 and Ctrl+2, providing the Steam Big Picture menu and Quick Access Menu chords that many controllers cannot otherwise send; both paths were exercised during a live AYN Thor session (#237, #238).

The System sheet adds compact Matrix community and GitHub Sponsor actions, and the README carries the same canonical public Space invite. CI also disables Gradle build caching and KAPT incremental annotation-processing cache paths until the Kotlin deserialization advisory can be removed by an upstream upgrade (#243, #244).

The public README refreshes its exact-release Aurora showcase, provenance pointer, store links, AI transparency, community and acknowledgments material without relabeling older captures as this release (#233-#236).

### Release packaging

- Bumps the Android app to versionName 1.3.7 and versionCode 39.
- Publishes signed ARM64, ARMv7, and x86_64 APKs plus portable SHA-256 sidecars through the GitHub release workflow.

### Validation notes

- The exact release-prep candidate must pass JVM tests, strict lint, public hygiene, and three-ABI release assembly before merge.
- Final publication remains gated on the exact signed ARM64 artifact: package/version identity, signer continuity, an in-place install and launch on the Retroid Pocket 6, controller-first focus, the restricted per-session Headless Dongle choice while Every Game remains valid, a secret-safe manual report opening the Android share sheet, one live stream, and clean teardown with the host restored.
- Automatic upload from the user-facing report action to Polaris is not claimed in this release. Gyro/motion sensors remain open under #181, and Polaris' known 4K dummy-plug SHM performance ceiling remains a host limitation rather than a Nova regression.

## 1.3.6 - 2026-08-12

Nova 1.3.6 makes host intent visible and recoverable instead of making the player infer it from side effects. Doctor v2 actions now run from Command Center with evidence gating, confirmation, live verification, and Undo: Nova can recheck a suspected network condition, lower bitrate by one guarded step, or gradually restore a clean stream that an older recovery profile left capped (#230).

Play Setup and Polaris Sync now share one server-authoritative launch-mode catalog, including all private and host-display modes, availability, disable reasons, and controller-selectable grouped cards (#212, #213, #221). Explicit per-game choices travel on the launch request for that session only; a game without an override follows the host default, and launching no longer rewrites Polaris' persistent stream mode (#222, #223, #224). Nova also shows one host-served display fallback warning per session and includes the resolved mode in optimization requests while keeping the AI pick advisory (#214, #215).

Reliability work fixes false network/decoder HUD warnings, retries idempotent Polaris actions once after transient TLS failures, and converts malformed host launch responses into recoverable checked errors instead of app crashes (#210, #211, #225). Cached game detail, cold-start Library, and return-from-detail flows settle before requesting focus, declare controller intent, and retry placement so the visible ring and first action agree (#226, #228). Play Setup's explanatory copy now leads with the resolved action rather than a different app default (#229).

A separate benchmark-only build records bounded T3-T4 decode-stage evidence, supports controlled ADB start/stop/export, and remains structurally outside normal release runtime (#209, #216-#220). The public roadmap is refreshed in #227.

### Release packaging

- Bumps the Android app to versionName 1.3.6 and versionCode 38.
- Publishes signed ARM64, ARMv7, and x86_64 APKs plus portable SHA-256 sidecars through the GitHub release workflow.

### Validation notes

- The exact release-prep candidate must pass JVM tests, strict lint, public hygiene, and three-ABI release assembly before merge.
- Final publication remains gated on the exact signed ARM64 artifact: package/version identity, signer continuity, install/launch on the Retroid Pocket 6, controller focus, one explicit per-game launch override without host-default mutation, one Doctor apply/verify/undo flow, and clean stream teardown.
- Gyro/motion sensors remain open under #181. The Thor audio-device inventory is diagnostic evidence, not a claimed routing fix.

## 1.3.5 - 2026-08-08

Performance and polish. The library keeps its poster cache warm across visits, decodes
artwork to per-surface size buckets (a poster-res bitmap can never serve the full-screen
hero slot), runs image loads three-wide with cancellation of superseded requests, and
reuses TLS state over pooled artwork connections instead of paying a handshake and an RSA
client-cert exchange per image (#202, #203). The frame-pacing preference now actually
reaches the renderer — the latency-profile selector had been overwriting it to Balanced
since the setting shipped (#201) — and stream setup logs the effective mode so it is
verifiable from logcat. The decode path stops building perf-overlay text nobody is
displaying (including four TrafficStats kernel calls per second), hoists a per-frame
BufferInfo allocation, and caches the per-frame vsync-offset lookup (#204). Debug builds
now run under StrictMode.

The connection-failure dialog now offers Reconnect instead of dead-ending with only OK
(#206); it relaunches the same stream in place. First controller focus lands somewhere useful: the
Command Center opens on the diagnosis card instead of Close, Grid/Compact cold starts
focus the first card with the ring visible immediately, and the welcome screen pre-focuses
its primary button (#206). The pad gets a shared haptic vocabulary — focus ticks and
action confirms — across posters, buttons, and Command Center rows; the in-stream lock
overlay is themed, controller-worded ("Unlock host"), and pre-focused; an unrecognized
session-progress state can no longer print its raw protocol token as the headline; pairing
snackbars stop saying "TOFU"; and the Material You theme-preview tile reads the real
dynamic palette on Android 12+ (#207). The androidTest suite compiles again
after the #195–#200 signature churn (#205).

Known issue: gyro/motion sensors are not detected on some devices (#181) — under
investigation. The audio output-device inventory added in #196 remains a diagnostic
awaiting an AYN Thor capture, not an audio fix. Deliberately deferred: moving the library
mapper's recovery/hero copy and the full session-stage table into resources continues the
#200 i18n lineage as its own follow-up.

## 1.3.4 - 2026-08-07

Nova 1.3.4 rebuilds the game detail window as a destination of its own and then holds the rest of the app to the standard it set. It replaces the launch-path modals with a single Play Setup screen, puts Nova on the Polaris brand palette and typeface, makes Portable Chrome mean what its contract always said, and fixes a set of controller defects that compiled and tested cleanly while being unusable in the hand.

### Highlights

- Rebuilds the **game detail window** around its artwork and opens it as its own window rather than a bottom sheet, with the launch path collapsed into a single **Play Setup** destination — the last three modals become a contextual strip, and the host's answer is shown beside the game's so a per-game override and the host default are no longer a screen apart.
- Puts Nova on the **Polaris brand palette and typeface**, adding Space Grotesk as the chrome face with a subset that keeps tabular figures, and takes Title Case app-wide for names while leaving prose in sentence case.
- Makes **Portable Chrome** literal. The contract has said "smoked graphite / dim moonlight grey / silver shell chrome" since it was written; what shipped was an `#A2ADBA` window with dark text, the only always-light theme in Nova. The reference is a silver PSP-1000: the shell is silver, the screen is not. Every contrast ratio is measured rather than judged by eye.
- Reduces **thirteen corner values to three steps and a pill**, and moves sixteen uppercase chrome labels onto one typeface — they had been spelling out eleven trackings across three units, seven of them with no font family at all and so rendering in Roboto beside Space Grotesk.
- **Separates focus from selection.** Six components drew them identically, and the damage ran the direction that is easy to miss: an unfocused *selected* item was painted with the focus fill, so two things on screen claimed to be where you are.
- Fixes controls that **watched focus but could never receive it**. The Polaris Sync stream display selector could not be reached with a controller at all — changing it required touching the screen, on a handheld.
- Gives surfaces that opened with **focus left behind** somewhere to land: Polaris Sync opens on the stream display modes, Settings on the category rail rather than on Back, where the first press used to leave the screen you had just opened.
- Fixes the **settings search field trapping the d-pad**: it was a plain text field, so once focused the direction keys went into the text and there was no way off it without a touchscreen.
- Keeps the **companion window focusable** instead of clearing focus from the companion display, which had left Android's input dispatcher with no focused window and timing out on controller input, and adds a reversible Hide Companion action driven from the notification.
- Makes a **wrong completion estimate correctable** and guards the gauge that shows it.
- Replaces the raw toasts drawn **over a running game** with themed, differentiated feedback, so a failure no longer looks exactly like a success.

### Compatibility and behavior

- Preserves every Library mode, the theme set, minSdk 21, targetSdk 36, existing database and routing authorities, Moonlight-compatible hosts, Polaris integration, and signed in-place upgrades.
- Portable Chrome changes polarity from light to dark. Its surfaces, focus alphas, particle density and error colour all move with it; the previous error colour was a dark maroon that fails the 4.5:1 gate on dark cards, where the fallback is silent.
- Sheets keep their own 26dp corner: a sheet reads as an edge of the screen rather than as a card on it.
- Six sentences that had been hardcoded English became string resources. Three of them were also assigned to the library's on-screen error state, so the same untranslated sentence was appearing twice at once.
- The dashboard theme picker now reads the shared theme array instead of keeping a second copy in Kotlin, so a theme added to the array can no longer appear in Settings and silently not on the dashboard.

### Release packaging

- Bumps the Android app to versionName 1.3.4 and versionCode 36.
- Publishes signed ARM64, ARMv7, and x86_64 APKs plus portable SHA-256 sidecars through the GitHub release workflow.

### Validation notes

- Verified on a Retroid Pocket 6 against a Polaris host: library, game detail, Play Setup, artwork studio, Settings, the System and Options drawers, the theme picker, the Polaris Sync sheet, and the in-stream Command Center.
- `connectedNonRoot_gameDebugAndroidTest` passes 36/36 on that device; the JVM suite is green, as are `lintNonRoot_gameRelease` with `-PlintFailOnError=true`, both release and androidTest assembles, and the helper and onboarding tests.
- Two changes are **not** verified on hardware and are called out rather than implied: the drawer-anchored snackbar placement inside the in-stream Command Center, and HUD theming under the graphite Portable Chrome. Both need a live stream to observe, and both fall back to previously shipped behaviour.
- The first-focus request lands after a settle delay, so an input arriving inside that window is overwritten when the request completes. This is a race between the delay and the user rather than a wrong destination, and it wants measuring on hardware.
- Roughly ninety raw toasts remain, all in files that host dialogs. Each needs the same question answered individually — is a window above the activity when this fires — because a naive conversion hides the message rather than restyling it. Three of them pass an application context and cannot become snackbars without moving where the message is raised.
- Issues #177 and #178 stay open until physical AYN Thor results are captured; the companion focus lifecycle work here is not itself proof of that validation.

## 1.3.3 - 2026-07-30

Nova 1.3.3 turns the Library and dual-screen experience into a controller-first command surface. It adds Spotlight Row, explicit Follow / Stream / Companion display roles, the Thor companion command deck, broader Material You semantics, and focused navigation, lifecycle, and API 33 reliability fixes.

### Highlights

- Adds **Spotlight Row** as a fourth persisted Library mode beside Grid, Compact Grid, and List, with centered artwork, adjacent-card peeks, stable-ID focus restoration, touch snapping, readable offline fallbacks, and adaptive controller guidance.
- Adds a visual **Follow / Stream / Companion** role composer that previews display assignments, applies changes explicitly, survives hotplug safely, and reuses Nova's existing display-routing authority.
- Ships the **Thor companion command deck** on the non-stream display while preserving keyboard, Quick Menu, touchpad, controller-focus, lifecycle, and teardown behavior.
- Applies **Material You** and OLED-aware semantic surfaces across system bars, dialogs, settings, Library chrome, focus states, and companion controls.
- Keeps controller focus stable while server state refreshes, fixes the API 33 codec-settings dialog crash, and strengthens display-ID reconciliation, stream geometry, server removal, polling, manual-add, and active-session cleanup.
- Adds a distinct **Modern** Settings action and clearer **Manage** server action without changing card activation semantics.

### Compatibility and behavior

- Preserves Grid, Compact Grid, and List; Spotlight Row remains optional.
- Preserves Android scaled text rather than shrinking source typography at large font scales, including a two-line Spotlight title and complete accessibility semantics.
- Keeps Android focus/navigation as the only movement authority; adaptive chrome observes successfully handled input without consuming or duplicating navigation.
- Preserves minSdk 21, targetSdk 36, existing database and routing authorities, Moonlight-compatible hosts, Polaris integration, artwork fallbacks, and signed in-place upgrades.
- Issue #127 remains separate; its current workaround is **Screen Launch → Top Screen**, not Auto.

### Release packaging

- Bumps the Android app to versionName 1.3.3 and versionCode 35.
- Publishes signed ARM64, ARMv7, and x86_64 APKs plus portable SHA-256 sidecars through the GitHub release workflow.

### Validation notes

- Final publication requires the exact tagged ARM64 APK to pass package/version and signer continuity checks plus physical AYN Thor validation for OLED appearance, real D-pad/shoulder/touch behavior, both Stream/Companion directions, reconnect/focus, active-session command-deck lifecycle, teardown, and recovery.
- Roadmap issue #115 remains the release hardware-evidence umbrella until that physical matrix is recorded; merged child issues #169, #170, and #171 are not themselves proof of release validation.

## 1.3.2 - 2026-07-19

Nova 1.3.2 adds adjustable menu and drawer glass, sharpens controller focus rendering, and delivers focused reliability fixes for companion displays, updater recovery, launch diagnostics, and verified host endpoint mobility.

### Highlights

- Adds an independent **Menu & Drawer Opacity** control from 0–100%, with live Settings and Command Center previews, readable 0% focus states, and automatic adaptive backdrop blur on Android 12 and newer.
- Preserves the intended opacity of D-pad artwork instead of flattening asset transparency during rendering.
- Keeps external-display companion controls owned by the active Game session through Android `Presentation` and removes stale controls after teardown.
- Hardens APK download, validation, staging, and retry recovery without weakening package identity or signer verification.
- Enriches launch diagnostics and classifies near-target stream health without presenting healthy small FPS variance as a failure.
- Preserves certificate- and UUID-validated host routes across LAN and private-overlay address changes while keeping endpoint and host identity semantics separate.

### Release packaging

- Bumps the Android app to versionName 1.3.2 and versionCode 34.
- Publishes signed ARM64, ARMv7, and x86_64 APKs plus portable SHA-256 sidecars through the GitHub release workflow.

### Validation notes

- Final publication validation must use the tagged ARM64 release APK for package identity, Library, Menu & Drawer Opacity at 100%/25%/0%, adaptive-blur cleanup, preflight, live stream, physical controller and D-pad focus, Command Center, NovaHUD, updater, reconnect, and cleanup proof.
- Physical Thor audio routing remains tracked separately and is not claimed fixed by this release.

## 1.3.1 - 2026-07-11

Nova 1.3.1 is a focused follow-up to the matched Polaris 1.3 client release. It tightens Watch-stream ownership, keeps NovaHUD readable at Retroid-class widths, and makes the published checksum files portable for normal download-and-verify workflows.

### Highlights

- Shows **Watch active stream** only when a foreign-owned session has a live owner stream, and derives Watch launch resolution and FPS from the owner's active capture/encoder profile instead of the viewer's local display preference.
- Refines NovaHUD Performance and Debug layouts so the headline FPS remains prominent, detail metrics stay visually separate, and the 0% opacity preset removes panel chrome without hiding the text.
- Preserves complete three-digit headline FPS values in the compact Debug HUD by constraining lower-priority stream metadata before the FPS lane is allowed to ellipsize.

### Release packaging

- Bumps the Android app to versionName 1.3.1 and versionCode 33.
- Writes portable SHA-256 sidecars for the signed ARM64, ARMv7, and x86_64 APK assets so `sha256sum -c` works from a clean download directory.

### Validation notes

- The Watch-stream fix was exercised with an independently paired owner emulator and Retroid Pocket 6 viewer using the owner's live `1920x1080 60fps` profile.
- NovaHUD Minimal, Performance, and Debug modes were verified during a physical RP6 live stream, including a complete `114 TGT 120` Debug headline without FPS clipping.
- Final publication validation must use the tagged ARM64 release APK for package identity, Library, preflight, live stream, physical controller, Command Center, NovaHUD, and cleanup proof.

## 1.3.0 - 2026-07-11

Nova 1.3.0 is the matched Polaris 1.3 client release. It adds a self-service stream doctor, display planning, a signature-validating in-app updater, and a denser controller-friendly dashboard across portrait, landscape, Android TV, and external-display use.

### Highlights

- Adds **Diagnose This Stream** with HOST / NET / CLIENT findings and actionable recovery guidance backed by Polaris session diagnostics.
- Adds display-resolution planning and launch presets so requested modes, host capabilities, and stream-display choices are visible before launch.
- Adds an in-app Update Center that checks GitHub release metadata, validates package identity, signing certificate, and version before handing installation to Android's package installer.
- Refines Private Headless Stream, Host Virtual Display, Mirror Desktop, Steam Launch, and Direct launch wording while preserving Polaris display-mode intent.
- Reworks the server dashboard for denser one-screen portrait use, stronger landscape hierarchy, and predictable DPAD focus across cockpit actions.
- Hardens Command Center initial and follow-up focus so controllers and Android TV remotes land on useful actions consistently.
- Improves post-session recovery and terminal-event handling so stale events do not hijack a resumed or newly launched session.
- Preserves the selected app language across reconnects and refreshed host sessions.
- Surfaces AMD host and capture-path truth alongside the existing Polaris diagnostics.
- Routes Thor companion controls and stream audio to the selected external display while retaining safe handheld fallbacks.

### Release packaging

- Bumps the Android app to versionName 1.3.0 and versionCode 32.
- Publishes signed ARM64, ARMv7, and x86_64 APKs plus SHA-256 checksum files through the GitHub release workflow.
- Targets Polaris v1.3.0 while retaining standard Moonlight-compatible host support.

### Validation notes

- Current master CI is green across APK build, CodeQL, public hygiene, and dependency submission before this release-prep branch.
- Final publication validation uses the tagged ARM64 release APK for Library, preflight, live stream, Command Center, Update Center, and cleanup smoke evidence.

## 1.2.1 - 2026-07-04

Nova 1.2.1 is a focused post-1.2 polish patch. It keeps the Polaris 1.2 streaming contract intact while tightening the public theme language, Library option persistence, README showcase assets, and Retroid smoke diagnostics for handheld dogfooding.

### Highlights

- Keeps the theme picker and settings copy centered on Portable Chrome, with smoked graphite, dim silver, and PlayStation-symbol accent language instead of transitional PSP slash labels.
- Preserves Miami Nebula as flamingo-pink first, with cyan and aqua as supporting neon-water contrast.
- Persists Library Options choices so sorting, layout, poster-title visibility, and source filtering survive app restarts and controller shortcut changes.
- Refreshes the GitHub README showcase media with lighter WebP/GIF assets and clearer Nova positioning.
- Improves Retroid UI dump diagnostics so automation failures report whether the device, package, or accessibility dump path is the actual problem.

### Release packaging

- Bumps the Android app to versionName 1.2.1 and versionCode 31.
- Publishes fresh release APK assets for ARM64, ARMv7, and x86_64 through the GitHub release workflow.
- Intended as the small Nova companion patch for Polaris v1.2.x users.

### Validation notes

- Current master CI is green across APK build, CodeQL, public hygiene, and dependency submission before this release-prep branch.
- Final publication should use the tagged ARM64 release APK for a fresh Retroid Pocket 6 smoke: Library, saved Library Options, preflight, live stream, Command Center, and cleanup.

## 1.2.0 - 2026-07-03

Nova 1.2.0 is the matched Polaris 1.2 handheld release. It focuses on the PSP / Portable Chrome visual pass, clearer Polaris-backed launch choices, display-target handling, live-session recovery, and stream UI polish for Retroid-class handhelds and Android TV devices.

### Highlights

- Adds the PSP / Portable Chrome theme and removes legacy Polaris-purple accent leaks from XML, views, focus rings, sheets, and Compose surfaces.
- Deepens the handheld shell into a smoked-graphite / dim silver visual style with readable text, restrained steel highlights, and less washed-out panel chrome.
- Clarifies Polaris launch modes so Private Headless Stream, Host Virtual Display, Mirror Desktop, Steam Launch, and Direct choices read as explicit user intent instead of mystery buttons from the swamp.
- Adds Android display target selection plumbing for external-display workflows while preserving safe fallbacks on handheld-only devices.
- Suppresses false host-lock overlays on owned headless streams and improves session/terminal-event cleanup so Nova exits stale Game surfaces more reliably.
- Improves Polaris API parsing, session truth, preflight copy, HUD/Command Center state, and high-FPS recovery messaging.

### Release packaging

- Bumps the Android app to versionName 1.2.0 and versionCode 30.
- Publishes fresh release APK assets for ARM64, ARMv7, and x86_64 through the GitHub release workflow.
- Intended as the Nova companion release for Polaris v1.2.0.

### Validation notes

- CI on current master is green across APK build, CodeQL, public hygiene, and dependency submission before this release bump.
- Final handheld confidence should include a matched Nova v1.2.0 APK against Polaris v1.2.0 with Library, preflight, live stream, Command Center, stop/cleanup, and real physical-controller proof.

## 1.1.3 - 2026-06-12

Nova 1.1.3 is the public APK publishing patch for the 1.1.2 confidence build. It preserves the same handheld Library, Command Center, NovaHUD, Insert-key, stale-session recovery, input, crash, and dependency hardening work from 1.1.2, while bumping the Android package version so GitHub Releases / Obtainium installs can update cleanly.

### Release packaging

- Bumps the Android app to versionName `1.1.3` and versionCode `29`.
- Publishes fresh signed release APK assets for ARM64, ARMv7, and x86_64 through the release workflow.
- Keeps the 1.1.2 device-validation story intact: Retroid ARM64 Library → stream → Command Center → NovaHUD diagnostics → non-destructive disconnect.

### Upgrade notes

- Users on `1.1.2` or earlier should receive this as a normal Android update because the package versionCode increases to `29`.

## 1.1.2 - 2026-06-12

Nova 1.1.2 is a confidence patch for the 1.1 line. It makes the Polaris-backed Library cleaner on handhelds, adds a plain-artwork poster option, turns NovaHUD into a useful stream-health explainer, adds the requested Insert key affordance, and rolls in current crash/input/dependency hardening.

### Highlights

- **Cleaner Polaris Library**
  - Polishes hero artwork, card readability, compact grid density, landscape footer spacing, and selected-game context so Retroid-style layouts feel less cramped.
  - Adds **Poster titles** in Library Options: keep readable title/caption overlays by default, or choose **Plain artwork** for clean cover-art posters.
  - Prevents incomplete fallback app-list data from showing up as reliable Library entries when Polaris metadata is not available.
  - Keeps fallback failures in-app with clearer provenance instead of confusing legacy wording.
  - Adds a first-screen **End session** escape hatch next to **Resume stream** for owned active sessions, so stale streams can be cleared without resuming into a dead surface.

- **Command Center, NovaHUD, and special keys**
  - Adds **Insert** to Command Center Quick Keys and More Keys / Send special keys for overlays and tools that use Insert, including OptiScaler-style workflows.
  - Adds actionable NovaHUD diagnostics: health reasons such as **Host capped**, stream-truth copy such as **Stream 30 • Host capped**, debug **HOST / NET / CLIENT** chips, and a privacy-safe **Copy HUD Diagnostics** row.
  - Lets long-press on NovaHUD reopen Command Center, while HUD position is persisted and clamped inside the safe zone.
  - Updates high-FPS launch copy to say **High FPS stream**, making 120 FPS read as a stream target instead of a guaranteed game-render promise.

- **Input, crash, and dependency hardening**
  - Sends stylus pen events before pointer-capture mouse gates so pressure-capable touch/stylus paths are not swallowed.
  - Avoids app-grid null crashes on malformed or incomplete app data.
  - Updates Netty and Wire runtime dependency pins and keeps the release build checks green.

### Device validation

- Verified the current `master` ARM64 debug APK on Retroid Pocket 6:
  - populated Polaris Library grid returned after cleanup,
  - Steam Big Picture resumed into the stream Activity,
  - Command Center exposed **Disconnect**, **End session**, **Nova HUD**, **Stats Overlay**, and **Copy HUD Diagnostics**,
  - NovaHUD toggled on, cycled into debug mode, showed **HOST / NET / CLIENT**, dragged safely, and long-pressed back into Command Center,
  - non-destructive **Disconnect** returned to the populated Library,
  - bounded logcat scan found no Nova fatal / ANR / native crash signatures.

### Caveats

- The Retroid smoke reached the stream/control surfaces, not a gameplay movement pass.
- Retroid shell clipboard readback reported `No shell command implementation`; diagnostic-copy behavior is covered by visible UI/tap-no-crash evidence plus unit tests for privacy-safe formatting.
- No fresh MagicPad / MagicOS / Apollo device logcat was collected in this release pass.

## 1.1.1 - 2026-05-28

Nova 1.1.1 is the public release candidate for the 1.1 line. It keeps the 1.1 feature set intact and focuses on release readiness, contributor build guardrails, and current-surface smoke stability instead of rewriting the older `v1.1.0` tag.

### Release hardening

- Prepared the public 1.1 release candidate from the current `master` branch instead of rewriting the older `v1.1.0` tag.
- Added an actionable Gradle preflight for missing `moonlight-common-c` submodule sources before Android native build errors cascade.
- Hardened Compose smoke assertions around the settings refactor so the release line tracks the current settings/library surfaces.
- Kept release workflow checks green across lint, unit tests, CodeQL, public hygiene, dependency submission, and release APK assembly.

## 1.1.0 - 2026-05-20

Nova 1.1.0 is a major handheld-focused polish release for Polaris-backed play. It upgrades the Library, launch flow, Command Center, NovaHUD, stream startup states, controller behavior, and release validation path so Nova feels less like a generic Moonlight-style grid and more like a purpose-built Android console client for real couch and handheld sessions.

### Highlights

- **Richer Polaris Library experience**
  - Refined the Polaris-backed Library into a more console-like browsing surface with stronger game cards, clearer launch context, better focus behavior, and more useful session state.
  - Improved game detail and launch sheets so Headless, Virtual Display, active-session, watch/resume, and host recommendation states are easier to understand before launching.
  - Added more explicit launch-profile summaries so Nova can explain what the host is about to do instead of hiding launch-mode decisions behind generic buttons.

- **Command Center and NovaHUD polish**
  - Improved the in-stream Command Center as the main operations surface for tuning, overlays, session actions, and disconnect behavior.
  - Routed structured stream performance samples from the video renderer into NovaHUD while preserving the legacy overlay text path.
  - Reworked NovaHUD sparkline sampling around a fixed primitive ring buffer to reduce stream-loop allocation pressure.
  - Improved HUD state handling for target FPS, host-render-limited state, stream health, and Polaris-backed tuning/session context.

- **Better stream startup and recovery states**
  - Normalized raw stream progress states so users see readable startup language instead of internal labels like `idle`.
  - Improved lock-screen/unlock retry behavior by only treating Polaris unlock responses as successful when the host reports a real success.
  - Improved reconnect/resume confidence for active Polaris sessions.
  - Added saved-host port recovery so Nova can retry a stale local address on the default Polaris HTTP port and persist the corrected port after a successful poll.

- **Direct launch and shortcut reliability**
  - Improved Polaris preflight handling for direct launches and shortcut-driven flows.
  - Strengthened launch behavior when Nova enters through launcher shortcuts, host grids, or Library detail flows.
  - Added regression coverage around launch profile summaries, Polaris API parsing, stream sync, and shortcut state.

- **Focus, motion, and handheld UX**
  - Added Nova's focus motion system for clearer controller/D-pad navigation.
  - Improved focus visibility across Compose and legacy Android views.
  - Refined handheld-first Library, detail, overlay, and settings surfaces with more consistent Nova visual language.
  - Added source guards and tests to prevent polished surfaces from regressing back into cramped generic Android layouts.

- **Performance hardening**
  - Expanded Baseline Profile coverage for startup, Library detail, settings, and launch-adjacent Compose journeys.
  - Reduced hot-path HUD allocation overhead during streams.
  - Documented a measured JNI bridge policy for future `@FastNative` and `@CriticalNative` work instead of applying risky annotations before profiling proves they help.
  - Kept stream-loop work focused on measured improvements rather than speculative native/JNI changes.

- **Settings and release polish**
  - Refined settings copy, version display, and profile/default state handling.
  - Updated public release notes, reliability notes, and 1.1 release documentation.
  - Added/hardened tests for settings definitions, settings UI state, theme resources, HUD state, launch summaries, Library state, quick menu state, focus drawables, and stream overlays.

- **Build, CI, and contributor guardrails**
  - Added actionable Gradle/native-build preflight behavior for missing `moonlight-common-c` submodule sources before opaque NDK errors cascade.
  - Bounded emulator smoke runtime in CI.
  - Kept release workflow checks aligned across lint, unit tests, CodeQL, dependency submission, public hygiene, and release APK assembly.
  - Added/updated Retroid smoke tooling for repeatable handheld validation.

### Device validation

- Verified the ARM64 debug APK on Retroid hardware over ADB with:
  - Polaris Library launch
  - HEVC stream resume
  - NovaHUD enablement from Command Center
  - Command Center disconnect back to the Library
  - bounded logcat/crash-buffer checks

### Upgrade notes

- Nova 1.1.0 keeps compatibility with Moonlight/GameStream-style hosts, but the richest new Library, launch, tuning, session, and HUD states require a recent Polaris host.
- Existing installs that already received the 1.0.10 stream-resolution migration keep those repaired stream defaults.
- Contributors building from source should initialize submodules with:

  ```bash
  git submodule update --init --recursive
  ```

  Nova now fails earlier with a clearer message when required native submodule sources are missing.

## 1.0.10 - 2026-05-19

- Migrated upgraded installs that still carried the old Balanced 720p stream resolution so Shield, Retroid, and Android TV clients request 1080p after updating.
- Preserved the explicit Performance preset at 720p while repairing only legacy Balanced defaults.
- Kept cached Auto Safe launch profiles from forcing 1080p-capable clients down to 720p unless Polaris reports a confirmed recovery profile.
- Added regression coverage for the upgraded-install resolution migration and the cached Auto Safe 1080p floor.

## 1.0.9 - 2026-05-19

- Cleared stale Active Session UI after a confirmed local End request for Polaris-backed streams.
- Deferred local End markers until quit confirmation so canceling the dialog does not hide a still-active session.
- Scoped local End markers by host/PC and expired them quickly to avoid stale state affecting future launches.
- Consumed Polaris' terminal idle lifecycle event from `v1.0.17` so direct launches and quick-menu End stay aligned.
- Aligned first-run stream defaults with the Balanced preset so new Android TV/Shield installs request 1080p instead of silently staying at 720p.
- Added regression coverage for marker scoping, expiration, confirmed quit, and stale Active Session clearing.

## 1.0.8 - 2026-05-18

- Strengthened controller and TV focus states in the dashboard, library game grid, and launch affordances so selected items stand out more clearly.
- Tuned Nova Library density for handheld landscape devices with a 4-card Continue rail, 3-column default grid, shorter game cards, and smaller HDR/Recent badges.
- Explicitly syncs the selected MangoHUD state before Polaris-backed library launches so headless launches do not inherit stale host overlay settings.
- Pointed the Help/GitHub menu action at Nova's GitHub repository instead of Moonlight.
- Routed dashboard Polaris startup and app metadata refresh work through Nova's lifecycle-aware runtime task helpers.
- Added Baseline Profile generation infrastructure for startup and library flows, with release dry-run coverage in the build.
- Reduced library filtering allocations and added stable Lazy layout content types for the library surface.
- Added Kotlin domain ID value classes plus a build guard that keeps kapt out of Nova's Kotlin build.

## 1.0.7 - 2026-05-18

- Added a public `armeabi-v7a` APK split for Chromecast with Google TV, Google TV Streamer, and other Android TV devices that expose only 32-bit ARM app support.
- Recognized common Steam Controller 2026 Bluetooth keyboard/mouse HID shapes across Android devices as controller input so Nova advertises a host gamepad and routes compatible D-pad/button events through the controller path.
- Added controller shortcuts for in-stream control: Guide/Mode + Start/Menu opens Nova's quick menu, and Guide/Mode + Y shows or cycles NovaHUD.
- Added a Start Polaris action that sends Wake-on-LAN to a paired host, waits for the Polaris Library API to become available, then opens Nova Library.
- Updated the release workflow to name, upload, and verify the 32-bit ARM APK plus checksum alongside the existing ARM64 and x86_64 assets.
- Refreshed README install guidance so users can choose the correct APK for ARM64 Android TV, Chromecast/32-bit ARM Android TV, and x86_64 Android devices.

## 1.0.6 - 2026-05-18

- Completed the Kotlin migration for the Android client runtime, UI/support layers, streaming contracts, and regression tests.
- Hardened stream lifecycle handling around runtime task cleanup, cursor visibility sync, controller button release scheduling, disconnect/resume, and video diagnostics.
- Aligned Polaris-backed launches with the paired RTSP profile Nova receives from the host before stream start.
- Improved HUD and Auto Quality evidence with independent latency samples, sanitized session summaries, target FPS, 1% low FPS, and video metric guard coverage.
- Refreshed dependency submission, CodeQL path guard, Gradle task wiring, release-readiness docs, and public README notes for the `v1.0.6` release line.

## 1.0.5 - 2026-05-13

- Merged adaptive bitrate into Nova's AI Auto Quality controls so users have one primary quality automation surface.
- Added richer Polaris launch sync, applied settings reporting, presentation status, and stream policy feedback.
- Improved the in-stream HUD with target FPS, 1% low FPS, pacing/host-limit indicators, Auto Quality state, and optimizer sync status.
- Added per-game profile controls, including clearing learned AI profile data from Nova.
- Improved Polaris-backed library, quick-menu, sync sheet, reconnect, and lock-screen flows for handheld use.

## 1.0.3 - 2026-05-09

- Added manual Wake-on-LAN MAC entry for hosts that do not report a MAC address.
- Normalized common MAC address formats before sending Wake-on-LAN packets.
- Updated public README guidance for Wake-on-LAN, VPN, and remote-host setup.

## 1.0.2 - 2026-04-28

- Hardened externally supplied host, URI, and cache path handling found during CodeQL/security review.
- Made stream notification actions use explicit immutable PendingIntents.
- Updated public README and F-Droid/IzzyOnDroid notes with the current packaging, scan, and inclusion status.

## 1.0.1 - 2026-04-25

- Added Fastlane metadata, screenshots, and F-Droid/IzzyOnDroid packaging notes for public store review.
- Added the `novaFdroid` build switch so F-Droid-style builds can hide GitHub and Obtainium update shortcuts.
- Renamed public APK release assets to `Nova-Android-arm64-v8a.apk` and `Nova-Android-x86_64.apk`, with stable latest-download links through GitHub Releases.

## 1.0.0 - 2026-04-20

- Prepared Nova for the first public `v1.0.0` release line with refreshed public-facing docs, repo hygiene checks, and release metadata.
- Tightened the public repo surface rules so maintainer-local files and session checkpoint notes are blocked from the tracked tree.
- Landed the current Polaris-aware Android client surface:
  richer session guidance, launch-mode awareness, reliability feedback, library polish, and live quick-menu controls.

## 2026-04-17

### Release and repo hygiene

- Tightened the public Obtainium configuration so it resolves directly to `app-nonRoot_game-arm64-v8a-release.apk` and tracks `v*` GitHub tags cleanly.
- Refreshed the public docs around the multi-platform repo layout, Steam Deck planning notes, and release/install guidance.
- Updated the Android CI workflows to use the current `setup-android` action and restored the emulator smoke test's hosted-runner KVM setup.

### Polaris-aware library and AI surfaces

- Added clearer Polaris-backed session labels across the library, quick menu, HUD, and detail surfaces:
  `Baseline`, `AI tune`, `Cached AI`, `Recovery tune`, and `Host adjusted`.
- Improved the host-specific Polaris library screen with a stronger featured `Continue` card:
  live/watch state, cover art, summary text, and a clearer primary action.
- Exposed richer Polaris session metadata in Nova so launch and in-stream UI can reflect source, confidence, freshness, and host-side normalization more accurately.

### Session reporting and grading alignment

- Extended Nova's Polaris reporting path so end-of-session data includes the target FPS used for host-side grading.
- Updated Polaris parsing coverage in Nova tests to keep the newer host metadata contract stable.
