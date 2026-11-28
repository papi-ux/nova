"""Drive the real library with keyboard input and two isolated mTLS PCs."""
import argparse
import faulthandler
import hashlib
from contextlib import ExitStack
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
import secrets
from pathlib import Path
import ssl
import socket
import subprocess
import tempfile
import threading
import time
from urllib.parse import urlsplit, parse_qs
from xml.sax.saxutils import escape
from deck_artwork_fixture import artwork_png
from deck_ui_input import attach_settling_failure_note, wait_for_app_exit, wait_for_ui_observations

# One compact JSON record per app phase, on stdout, so CTest keeps it in LastTest.log and
# JUnit output even when the test passes. Measurement only: nothing here waits, decides or
# changes the run. Times are time.monotonic() seconds relative to the phase's own spawn.
ROUTE_TIMING_PREFIX = "NOVA_DECK_ROUTE_TIMING_V1 "
ROUTE_MODES = ("automatic", "experience", "filters", "stage", "play_setup", "artwork", "polish", "spaces",
               "setup_parity", "host_scope", "profile_sync", "keep_in_step", "background_sync", "readability",
               "launch_modes", "stream_plan", "audio_settings", "appearance", "host_power", "paging",
               "wake_pc", "steam_app", "handoff_limits")


class RouteTimings:
    def __init__(self, route):
        self.route = route
        self.phase = None

    def begin(self, name):
        # Taken immediately before the app process is created.
        self.phase = {"name": name, "spawn": time.monotonic(), "ready": None, "navigated": None,
                      "soaked": None, "quitRequested": None, "watchdogMs": None}

    def started(self, process):
        arguments = list(getattr(process, "args", []) or [])
        if "--frontend-smoke-exit-after-ms" in arguments:
            index = arguments.index("--frontend-smoke-exit-after-ms")
            if index + 1 < len(arguments):
                self.phase["watchdogMs"] = int(arguments[index + 1])

    def mark(self, point):
        # "ready": the first state wait after spawn passed. "navigated": every navigation step
        # and assertion of the phase passed. "soaked": the explicit post-navigation refresh
        # observation passed. "quitRequested": the quit request was written. Navigated-to-exit
        # therefore includes any soak and quit, and is not pure idle time.
        if self.phase is not None and self.phase[point] is None:
            self.phase[point] = time.monotonic()

    def exited(self, returncode, outcome="exited"):
        # Called only after the exit was actually observed (app.wait / subprocess.run returned).
        self._emit(outcome, returncode, time.monotonic(), None)

    def abandon(self, process):
        # The phase did not reach its observed exit (an assertion or timeout raised). Record
        # what is known, never a completion: an exit noticed only now has no exit time.
        if self.phase is None:
            return
        try:
            code = process.poll() if process is not None else None
        except Exception:
            code = None
        if process is None:
            outcome = "failed"
        elif code is None:
            outcome = "running-at-cleanup"
        else:
            outcome = "exited-unobserved"
        self._emit(outcome, code, None, time.monotonic())

    def _emit(self, outcome, returncode, exit_time, noticed_time):
        phase, self.phase = self.phase, None
        if phase is None:
            return
        spawn = phase["spawn"]

        def since(moment):
            return None if moment is None else round(moment - spawn, 3)

        record = {
            "schema": 1, "route": self.route, "phase": phase["name"], "outcome": outcome,
            "returncode": returncode, "watchdogMs": phase["watchdogMs"],
            "spawnToReadyS": since(phase["ready"]), "spawnToNavigatedS": since(phase["navigated"]),
            "spawnToExitS": since(exit_time),
            "navigatedToExitS": None if exit_time is None or phase["navigated"] is None else round(exit_time - phase["navigated"], 3),
            "spawnToCleanupS": since(noticed_time),
            "spawnToSoakedS": since(phase["soaked"]), "spawnToQuitRequestedS": since(phase["quitRequested"]),
            "quitRequestToExitS": None if exit_time is None or phase["quitRequested"] is None else round(exit_time - phase["quitRequested"], 3),
        }
        print(ROUTE_TIMING_PREFIX + json.dumps(record, separators=(",", ":"), sort_keys=True), flush=True)


# Nova #276: the eight audited single-flag routes end on an observed, requested clean exit
# instead of their long fixed idle tail. The artwork route joins them: it already ends on an
# asserted browsing focus with automatic refresh, which readability exercises on this path.
# Every other route keeps its watchdog-timed exit.
OBSERVED_EXIT_ROUTES = ("filters", "readability", "spaces", "setup_parity", "host_scope", "profile_sync",
                        "keep_in_step", "polish", "artwork")
SMOKE_QUIT_ACCEPTED = "NOVA_DECK_SMOKE_QUIT_ACCEPTED "
APP_LOG_ERRORS = ("ReferenceError", "TypeError", "failed to load", "is not a type", "Cannot assign")


def smoke_quit_arguments(path, token):
    return ["--frontend-smoke-quit-file", str(path), "--frontend-smoke-quit-token", token]


def request_smoke_quit(path, pid, token):
    # Atomic: the app reads the request on its 50 ms observation tick and must never see a
    # partial file. It quits only for this exact process and token.
    staging = path.with_name(path.name + ".staging")
    staging.write_text(json.dumps({"pid": pid, "token": token}))
    os.replace(staging, path)


def quit_acknowledged(log_text, token):
    return any(line.strip() == SMOKE_QUIT_ACCEPTED + token for line in log_text.splitlines())


def expected_destination(snapshot):
    # The library's own destination observation. A host without Spaces reports "desktop";
    # an empty id is accepted as desktop only while the destination is not yet known.
    destination = snapshot.get("destination") or {}
    selected = destination.get("selectedId") or ""
    if selected:
        return selected
    assert not destination.get("known"), f"a known destination has no selected id: {destination}"
    return "desktop"


def resume_browsing_for_refresh(wait, keys, state):
    # Route assertions can intentionally end on a filter/destination control or
    # inside game details. Automatic refresh pauses there, even with no popup.
    # Return through real keyboard input after those assertions, preserving the
    # selected PC/game/destination and every library constraint.
    checkpoint = state()
    if checkpoint.get("detailOpen"):
        keys("Escape")
        wait(lambda s: not s.get("detailOpen"))
    for _ in range(3):
        current = state()
        if current.get("focus") == current.get("game"):
            break
        keys("Down")
    browsing = wait(lambda s: s.get("focus") == s.get("game") and not s.get("detailOpen")
                    and not s.get("busy") and "smokeRefresh" in s)
    for key in ("host", "game", "query", "filter", "filterValue", "sort", "layout"):
        assert browsing.get(key) == checkpoint.get(key), f"returning to browsing changed {key}: {checkpoint}, {browsing}"
    assert expected_destination(browsing) == expected_destination(checkpoint), "returning to browsing changed destination"
    return browsing


def observe_automatic_refreshes(wait, baseline, after_each, cycles=2, timeout=6):
    """Wait for `cycles` automatic refreshes that Qt completed after `baseline`, one at a time.

    `baseline` must be a post-navigation observation taken while no refresh was in flight, so
    every counted completion belongs to a request that started after navigation. Each cycle's
    completion and success are observed separately: the controller consumed the result, it
    succeeded, and the selected host, destination, game and focus did not move.
    """
    assert not baseline.get("busy") and "smokeRefresh" in baseline, f"no idle post-navigation baseline: {baseline}"
    refresh = baseline["smokeRefresh"]
    completed, successful = refresh["completed"], refresh["successful"]
    host, focus, game = baseline.get("host"), baseline.get("focus"), baseline.get("game")
    destination = expected_destination(baseline)
    observed = []
    for cycle in range(1, cycles + 1):
        current = wait(lambda s: s.get("smokeRefresh", {}).get("completed", -1) > completed, timeout=timeout)
        refresh = current["smokeRefresh"]
        assert refresh["completed"] == completed + 1, f"refresh {cycle} was not observed on its own: {refresh}"
        assert refresh["successful"] == successful + 1, f"automatic refresh {cycle} did not succeed: {refresh}"
        assert refresh["host"] == host and refresh["destination"] == destination, \
            f"automatic refresh {cycle} changed host/destination: {refresh}, expected {host}/{destination}"
        assert current.get("host") == host and current.get("focus") == focus and current.get("game") == game, \
            f"automatic refresh {cycle} moved the selection: {current}"
        assert expected_destination(current) == destination, f"automatic refresh {cycle} changed destination: {current}"
        after_each()
        completed, successful = completed + 1, successful + 1
        observed.append(dict(refresh))
    return observed


def command(*args):
    return subprocess.run(args, check=True, capture_output=True, text=True, timeout=15).stdout.strip()


def paging_navigation(wait, keys, state):
    before = state()
    index = before["visibleGames"].index(before["game"])
    count = before["columns"] * max(1, before["rowsVisible"])
    expected = before["visibleGames"][min(len(before["visibleGames"]) - 1, index + count)]
    keys("Page_Down")
    wait(lambda s: s.get("game") == expected and s.get("focus") == expected and s.get("selectionVisible"))
    keys("Page_Up")
    wait(lambda s: s.get("game") == before["visibleGames"][max(0, min(len(before["visibleGames"]) - 1, index + count) - count)])
    selected = state()["game"]
    keys("Return")
    wait(lambda s: s.get("detailOpen"))
    keys("Page_Down")
    assert state()["game"] == selected, "shoulder paged behind details"
    keys("Escape")
    wait(lambda s: not s.get("detailOpen") and s.get("focus") == selected)
    keys("Up", "Up", "Up", "Return")
    wait(lambda s: s.get("optionsOpen"))
    keys("Escape")
    wait(lambda s: not s.get("optionsOpen"))


def experience_navigation(wait, keys, state, save_capture, window):
    keys("Return")
    focus_game_play(wait, keys)
    save_capture("android-game-details.png")
    keys("Return")
    wait(lambda s: s.get("nativePreviewOpen"))
    keys("Escape")
    wait(lambda s: not s.get("nativePreviewOpen") and s.get("detailOpen") and s.get("focus") == "game-detail-play")
    keys("Escape")
    wait(lambda s: not s.get("detailOpen") and s.get("focus") == "gamestream-app-42")

    # A touch/click enters the same details flow as A/Enter.
    command("xdotool", "mousemove", "--window", window, "100", "360", "click", "1")
    wait(lambda s: s.get("detailOpen") and s.get("game") == "gamestream-app-7")
    keys("Escape")
    wait(lambda s: not s.get("detailOpen") and s.get("focus") == s.get("game"))
    keys("Up", "Up")
    wait(lambda s: s.get("focus") == "library-search")
    command("xdotool", "type", "--clearmodifiers", "orbit")
    wait(lambda s: s.get("visibleGames") == ["gamestream-app-42"] and s.get("focus") == "library-search")
    save_capture("android-library-search.png")
    keys("Return", "Return")
    wait(lambda s: s.get("detailOpen") and s.get("game") == "gamestream-app-42")
    keys("Escape")
    wait(lambda s: not s.get("detailOpen") and s.get("focus") == "gamestream-app-42")
    keys("Up", "Up")
    wait(lambda s: s.get("focus") == "library-search")
    keys("ctrl+a")
    command("xdotool", "type", "--clearmodifiers", "no matching title")
    wait(lambda s: s.get("visibleGames") == [] and not s.get("launchEnabled") and s.get("focus") == "library-search")
    keys("Escape")
    wait(lambda s: s.get("query") == "" and s.get("focus") == "gamestream-app-7")

    keys("Up", "Up", "Up", "Return")
    wait(lambda s: s.get("optionsOpen") and s.get("focus") == "library-layout-option")
    keys("Return", "Down", "Return")
    wait(lambda s: s.get("sortChoicesOpen") and s.get("focus") == "library-choice-sort-0")
    keys("Down", "Down", "Return")
    wait(lambda s: s.get("layout") == "compact" and s.get("sort") == "name")
    save_capture("android-library-options.png")
    keys("Escape", "Down", "Down", "Down")
    wait(lambda s: s.get("focus") == "gamestream-app-7")
    save_capture("android-library-compact.png")
    # Compact is now a real poster grid: two rows, more columns than Grid,
    # with controller movement following those columns rather than list indices.
    assert state()["columns"] >= 6 and state()["rowsVisible"] >= 2
    command("xdotool", "windowsize", window, "960", "600")
    keys(*(["Down"] * 8))
    wait(lambda s: s.get("scroll", 0) > 0 and s.get("focus") == s.get("game") and s.get("selectionVisible"))
    saved = state()["game"]
    keys("Return", "Escape")
    wait(lambda s: not s.get("detailOpen") and s.get("focus") == saved and s.get("scroll", 0) > 0)
    save_capture("android-library-small.png")


def polish_navigation(wait, keys, state, fixtures, save_capture, window):
    # A late logo cannot replace the settled title or move the launch action.
    keys("Return")
    wait(lambda s: s.get("detailOpen") and s.get("overview", {}).get("played") == "8 h 20 min")
    before = state()["overview"]
    assert before["estimates"] == ["Main story 10 h", "Main + extras 15 h", "Completionist 20 h"]
    assert not before["usesLogo"] and before["titleVisible"]
    fixtures["a"]["logo_release"].set()
    wait(lambda s: s.get("artwork", {}).get("logoReady"))
    assert not state()["overview"]["usesLogo"] and state()["overview"]["playY"] == before["playY"]
    save_capture("overview-title-duration-1280.png")
    activate_game_review(wait, keys)
    keys("Escape")
    wait(lambda s: s.get("detailOpen") and s.get("focus") == "game-detail-play")
    keys("Escape")
    wait(lambda s: not s.get("detailOpen") and not s.get("nativePreviewOpen") and s.get("focus") == s.get("game"))
    keys("Return")
    wait(lambda s: s.get("detailOpen") and s.get("overview", {}).get("usesLogo"))
    keys("Down")
    wait(lambda s: s.get("focus") == "game-detail-play" and s.get("launchEnabled"))
    save_capture("overview-logo-duration-1280.png")
    keys("Escape")
    wait(lambda s: not s.get("detailOpen") and s.get("focus") == "game-42")
    time.sleep(.25)
    assert state()["focusOutlineVisible"]
    save_capture("library-posters-1280.png")

    # Desktop/older hosts omit durations; a known zero is shown, never inferred.
    keys("Left", "Return")
    wait(lambda s: s.get("detailOpen") and s.get("overview", {}).get("played") == "0 min")
    assert state()["overview"]["estimates"] == []
    keys("Escape", "Right", "Right", "Return")
    wait(lambda s: s.get("detailOpen") and s.get("game") == "game-103")
    assert state()["overview"]["played"] == "" and state()["overview"]["estimates"] == []
    assert state()["overview"]["titleVisible"]
    save_capture("overview-missing-artwork-1280.png")
    keys("Escape", "Right", "Return")
    wait(lambda s: s.get("detailOpen") and s.get("game") == "game-110")
    assert state()["overview"]["played"] == "" and state()["overview"]["estimates"] == ["Main story 1 h"]
    keys("Escape", "Left")
    appearance_navigation(wait, keys, state, save_capture, window)
    # appearance_navigation leaves the large-text library in Portable Chrome.
    wait(lambda s: not s.get("systemOpen") and s.get("fontScale") == 1.3)
    keys("Down", "Return")
    wait(lambda s: s.get("detailOpen") and s.get("focusVisible"))
    assert state()["overview"]["playY"] + state()["overview"]["playHeight"] < 600
    save_capture("overview-long-title-large-960.png")
    keys("Escape")
    # At large text, dense details scroll independently while Play stays fixed.
    keys("Left", "Up", "Up", "Up", "Right", "Return", *(["Down"] * 6), "Return")
    wait(lambda s: s.get("appearanceOpen") and s.get("focus") == "appearance-theme-portable_chrome")
    keys("Down", "Down", "Down", "Down", "Return", "Escape", "Escape", "Down")
    wait(lambda s: s.get("theme") == "high_contrast" and s.get("focus") == "game-42" and s.get("launchEnabled"))
    save_capture("library-high-contrast-large-960.png")
    keys("Return")
    focus_game_play(wait, keys)
    action_y = state()["overview"]["playY"]
    save_capture("overview-high-contrast-large-960.png")
    assert not state()["overview"]["contentFits"]
    keys("Up")
    wait(lambda s: s.get("focus") == "game-detail-reading" and s["overview"]["scroll"] > 0)
    assert state()["overview"]["playY"] == action_y
    save_capture("overview-scrolled-large-960.png")
    keys("Down")
    wait(lambda s: s.get("focus") == "game-detail-play")
    command("xdotool", "mousemove", "--window", window, "400", "250")
    # Wheel distance depends on the Qt/font configuration. Require every tick
    # to move upward, and reach the top without assuming two ticks cover it.
    for _ in range(8):
        previous_scroll = state()["overview"]["scroll"]
        if previous_scroll <= 0:
            break
        command("xdotool", "click", "4")
        wait(lambda s: s["overview"]["scroll"] < previous_scroll)
    wait(lambda s: s["overview"]["scroll"] <= 0)
    command("xdotool", "click", "--repeat", "2", "5")
    wait(lambda s: s["overview"]["scroll"] > 0)
    assert state()["overview"]["playY"] == action_y
    keys("Escape", "Up", "Up", "Up", "Right", "Return", *(["Down"] * 6), "Return")
    wait(lambda s: s.get("appearanceOpen"))
    keys("Up", "Up", "Up", "Up", "Return", "Escape", "Escape", "Down")
    wait(lambda s: s.get("theme") == "portable_chrome" and s.get("focus") == "game-42")
    # Explicit pointer activation must return the controller to that same card.
    card = state()["cards"][0]
    command("xdotool", "mousemove", "--window", window, str(int(card["x"])), str(int(card["y"])), "click", "1")
    wait(lambda s: s.get("detailOpen") and s.get("game") == card["id"])
    keys("Escape")
    wait(lambda s: s.get("focus") == card["id"])
    for layout in ("compact", "stage", "grid"):
        keys(*(["Up"] * (4 if state()["layout"] == "stage" else 3)), "Return", "Return", "Escape", "Down", "Down", "Down")
        wait(lambda s: s.get("layout") == layout and s.get("focus") == s.get("game") and s.get("selectionVisible"))
        time.sleep(.25)  # Check the final 180 ms scale/lift, not its starting frame.
        assert state()["focusOutlineVisible"], (layout, state())
        save_capture("library-" + layout + "-large-960.png")
        if layout == "stage":
            command("xdotool", "windowsize", window, "1280", "800")
            wait(lambda s: s.get("selectionVisible"))
            time.sleep(.25)
            assert state()["focusOutlineVisible"], "Stage clips the first focused poster at 1280x800"
            save_capture("library-stage-large-1280.png")
            keys(*(["Right"] * 20))
            wait(lambda s: s.get("game") == "game-122" and s.get("selectionVisible"))
            time.sleep(.25)
            assert state()["focusOutlineVisible"], "Stage clips the last focused poster at 1280x800"
            keys(*(["Left"] * 20))
            wait(lambda s: s.get("game") == "game-7")
            command("xdotool", "windowsize", window, "960", "600")
            wait(lambda s: s.get("selectionVisible"))
    keys(*(["Down"] * 5))
    wait(lambda s: s.get("scroll", 0) > 0 and s.get("selectionVisible"))
    saved = state()["game"]
    keys("Return", "Escape")
    wait(lambda s: s.get("focus") == saved and s.get("scroll", 0) > 0)
    time.sleep(.25)
    assert state()["focusOutlineVisible"]
    save_capture("library-final-row-large-960.png")


def appearance_navigation(wait, keys, state, save_capture, window):
    keys("Up", "Up", "Up", "Right", "Return", *(["Down"] * 6), "Return")
    wait(lambda s: s.get("appearanceOpen") and s.get("focus") == "appearance-theme-polaris")
    for index, theme in enumerate(("polaris", "portable_chrome", "oled", "miami", "director", "high_contrast")):
        if index:
            keys("Down")
        keys("Return")
        wait(lambda s: s.get("theme") == theme and s.get("focus") == "appearance-theme-" + theme and s.get("focusVisible"))
        save_capture("appearance-" + theme + ".png")
    # Three density choices precede the draft-and-save text editor.
    keys("Down", "Down", "Down", "Down", "Return")
    wait(lambda s: s.get("focus") in ("text-size-settings-popup-decrease", "text-size-settings-popup-increase"))
    keys("Right" if state()["focus"].endswith("decrease") else "Left")
    wait(lambda s: s.get("focus") == "text-size-settings-popup-value")
    keys("ctrl+a")
    command("xdotool", "type", "--clearmodifiers", "130")
    keys("Return")
    wait(lambda s: s.get("focus") == "text-size-settings-popup-save")
    keys("Return")
    wait(lambda s: s.get("fontScale") == 1.3 and s.get("focus") == "appearance-text-size" and s.get("focusVisible"))
    command("xdotool", "windowsize", window, "960", "600")
    wait(lambda s: s.get("focusVisible"))
    save_capture("appearance-large-text-960.png")
    # Follow the controls after Text Size, including Reduce Motion, and
    # observe Done before activating it so a new row cannot toggle a setting.
    for target in ("appearance-reduce-motion", "appearance-command-center-button",
                   "appearance-menu-opacity", "appearance-shortcut-hint", "appearance-done"):
        keys("Down")
        wait(lambda s: s.get("focus") == target and s.get("focusVisible"))
    keys("Return")
    wait(lambda s: not s.get("appearanceOpen") and s.get("focus") == "library-appearance" and s.get("focusVisible"))
    keys("Escape", "Down")
    wait(lambda s: s.get("focus") == s.get("game") and s.get("launchEnabled"))
    open_game_review(wait, keys)
    wait(lambda s: s.get("nativePreviewOpen") and s.get("focus") == "native-preview-action" and s.get("focusVisible"))
    save_capture("appearance-play-setup-large-960.png")
    keys("Escape", "Escape", "Up", "Up", "Up", "Right", "Return", *(["Down"] * 6), "Return")
    wait(lambda s: s.get("appearanceOpen"))
    # Every choice remains reachable at large text. Choose Portable Chrome for
    # the restart check; switching theme must not reset the larger font.
    keys(*(["Up"] * 4), "Return")
    wait(lambda s: s.get("theme") == "portable_chrome" and s.get("fontScale") == 1.3)
    keys("Escape", "Escape")


def stage_navigation(wait, keys, state, fixtures, save_capture, window):
    # Observe each focus target before sending a command whose meaning depends on it.
    # X11 delivery and fresh frames do not prove the popup has claimed keyboard focus.
    for target in ("library-filter-all", "library-search", "library-options"):
        keys("Up")
        wait(lambda s: s.get("focus") == target and s.get("focusVisible"))
    keys("Return")
    wait(lambda s: s.get("optionsOpen") and s.get("focus") == "library-layout-option")
    for layout in ("compact", "stage"):
        keys("Return")
        wait(lambda s: s.get("layout") == layout and s.get("optionsOpen")
             and s.get("focus") == "library-layout-option")
    keys("Escape", "Down", "Down", "Down")
    wait(lambda s: s.get("focus") == "gamestream-app-42" and s.get("stageVisible")
         and s.get("stageTitle") == s.get("title") and s.get("selectionVisible"))
    save_capture("android-stage-library.png")

    # The complete library remains reachable; neither edge wraps or exits the rail.
    keys(*(["Right"] * 25))
    wait(lambda s: s.get("focus") == "gamestream-app-123" and s.get("selectionVisible") and s.get("scrollX", 0) > 0)
    keys("Right", "Down")
    assert state()["game"] == "gamestream-app-123"
    command("xdotool", "windowsize", window, "960", "600")
    wait(lambda s: s.get("focus") == "gamestream-app-123" and s.get("selectionVisible"))
    save_capture("android-stage-long-title.png")
    command("xdotool", "windowsize", window, "1280", "800")
    wait(lambda s: s.get("focus") == "gamestream-app-123" and s.get("selectionVisible"))
    keys("Return")
    focus_game_play(wait, keys)
    keys("Escape")
    wait(lambda s: s.get("focus") == "gamestream-app-123" and s.get("selectionVisible") and s.get("scrollX", 0) > 0)
    save_capture("android-stage-scrolled.png")
    keys(*(["Left"] * 28))
    wait(lambda s: s.get("focus") == "gamestream-app-7" and s.get("selectionVisible"))

    # Review opens the existing detail/launch review route, never starts a stream.
    keys("Up")
    wait(lambda s: s.get("focus") == "library-stage-review")
    save_capture("android-stage-review.png")
    keys("Return")
    wait(lambda s: s.get("detailOpen") and s.get("game") == "gamestream-app-7")
    activate_game_review(wait, keys)
    keys("Escape", "Escape")
    wait(lambda s: s.get("focus") == "gamestream-app-7" and not s.get("detailOpen"))
    review = state()["stageReviewCenter"]
    command("xdotool", "mousemove", "--window", window, str(int(review["x"])), str(int(review["y"])), "click", "1")
    wait(lambda s: s.get("detailOpen") and s.get("game") == "gamestream-app-7")
    keys("Escape")
    card = next(card for card in state()["cards"] if card["id"] == "gamestream-app-42")
    command("xdotool", "mousemove", "--window", window, str(int(card["x"])), str(int(card["y"])), "click", "1")
    wait(lambda s: s.get("detailOpen") and s.get("game") == "gamestream-app-42")
    keys("Escape", "Left")
    wait(lambda s: s.get("focus") == "gamestream-app-7")

    command("xdotool", "windowsize", window, "960", "600")
    keys(*(["Right"] * 15))
    wait(lambda s: s.get("focus") == "gamestream-app-113" and s.get("selectionVisible"))
    save_capture("android-stage-small.png")
    # Reorder and remove entries while browsing; hero and Play must track the current game.
    a = fixtures["a"]
    a["games"].reverse()
    a["games"] = [(app_id, title + " refreshed") for app_id, title in a["games"]]
    wait(lambda s: s.get("title", "").endswith("refreshed") and not s.get("busy")
         and s.get("game") == s.get("focus") == "gamestream-app-113" and s.get("selectionVisible"))
    a["games"] = [(app_id, title) for app_id, title in a["games"] if app_id != 113]
    wait(lambda s: "gamestream-app-113" not in s.get("visibleGames", []) and not s.get("busy")
         and s.get("game") == s.get("focus") and s.get("stageTitle") == s.get("title") and s.get("selectionVisible"))
    keys("Up", "Up", "Up")
    wait(lambda s: s.get("focus") == "library-search")
    command("xdotool", "type", "--clearmodifiers", "no matching stage game")
    wait(lambda s: s.get("visibleGames") == [] and not s.get("stageVisible") and not s.get("launchEnabled"))
    keys("Return")
    wait(lambda s: s.get("focus") == "game-empty-state")
    save_capture("android-stage-empty.png")
    keys("Escape")
    wait(lambda s: s.get("query") == "" and s.get("selectionVisible") and s.get("stageVisible"))
    # A PC change keeps the chosen layout and replaces both the hero and rail.
    keys("Up", "Left", "Return")
    wait(lambda s: s.get("pickerOpen"))
    keys("Down", "Return")
    wait(lambda s: s.get("host") == "b" and not s.get("busy") and s.get("game") == "gamestream-app-7"
         and s.get("layout") == "stage" and s.get("stageTitle") == "Moonlit Harbor b" and s.get("selectionVisible"))


def audio_settings_navigation(wait, keys, state, save_capture, window, settle):
    def tap(point):
        command("xdotool", "mousemove", "--window", window, str(point["x"]), str(point["y"]), "click", "1")

    defaults = {"channels": 2, "playHostAudio": False}
    surround = {"channels": 8, "playHostAudio": True}
    keys("Up", "Up", "Up", "Right", "Return", "Down", "Down", "Down", "Down", "Return")
    wait(lambda s: s.get("audio", {}).get("opened") and s.get("focus") == "audio-channels-2")
    assert state()["audio"]["settings"] == defaults
    keys("Down", "Return")
    wait(lambda s: s["audio"]["settings"]["channels"] == 6)
    keys("Down", "Escape")
    wait(lambda s: not s["audio"]["opened"] and s.get("focus") == "library-audio-settings")
    keys("Return")
    wait(lambda s: s["audio"]["opened"] and s.get("focus") == "audio-channels-6")
    tap(state()["audio"]["channels"][2])
    tap(state()["audio"]["host"])
    wait(lambda s: s["audio"]["settings"] == surround)
    save_capture("audio-settings-1280.png")
    command("xdotool", "windowsize", window, "960", "600")
    wait(lambda s: s.get("width") == 960 and s.get("height") == 600)
    # Window dimensions can update before the popup's controls finish moving.
    settle()
    save_capture("audio-settings-960.png")
    tap(state()["audio"]["reset"])
    wait(lambda s: s["audio"]["settings"] == defaults)
    tap(state()["audio"]["channels"][2])
    tap(state()["audio"]["host"])
    wait(lambda s: s["audio"]["settings"] == surround)
    tap(state()["audio"]["done"])
    wait(lambda s: not s["audio"]["opened"] and s.get("focus") == "library-audio-settings")
    keys("Down", "Return")
    wait(lambda s: s.get("rumble", {}).get("opened") and s.get("focus") == "rumble-enabled")
    assert state()["rumble"]["enabled"], "rumble default differs from Android"
    keys("Return", "Down", "Escape")
    wait(lambda s: not s["rumble"]["opened"] and s.get("focus") == "library-rumble-settings")
    assert not state()["rumble"]["enabled"], "focus movement changed the rumble preference"
    keys("Return")
    wait(lambda s: s["rumble"]["opened"] and s.get("focus") == "rumble-enabled")
    save_capture("rumble-settings-960.png")
    tap(state()["rumble"]["reset"])
    wait(lambda s: s["rumble"]["enabled"])
    tap(state()["rumble"]["toggle"])
    wait(lambda s: not s["rumble"]["enabled"])
    command("xdotool", "windowsize", window, "1280", "800")
    wait(lambda s: s.get("width") == 1280 and s.get("height") == 800)
    settle()
    save_capture("rumble-settings-1280.png")
    assert state()["audio"]["settings"] == surround, "rumble reset changed audio"
    tap(state()["rumble"]["done"])
    wait(lambda s: not s["rumble"]["opened"] and s.get("focus") == "library-rumble-settings")
    save_capture("rumble-system-1280.png")
    command("xdotool", "windowsize", window, "960", "600")
    time.sleep(.2)
    save_capture("rumble-system-960.png")
    keys("Up")
    keys("Escape", "Down", "Down", "Down", "Return", "Return")
    wait(lambda s: s.get("nativePreviewOpen") and s.get("playSetup", {}).get("audio", {}).get("channels") == 8)
    assert state()["playSetup"]["audio"]["playHostAudio"]
    save_capture("audio-review-960.png")
    command("xdotool", "windowsize", window, "1280", "800")
    time.sleep(.2)
    save_capture("audio-review-1280.png")
    # Another saved PC/game inherits device audio without a per-game override.
    keys("Escape", "Escape", "Up", "Up", "Up", "Left", "Return", "Down", "Return")
    wait(lambda s: s.get("host") == "b" and not s.get("busy"))
    keys("Return", "Return")
    wait(lambda s: s.get("nativePreviewOpen") and s.get("playSetup", {}).get("audio", {}).get("channels") == 8)
    assert state()["playSetup"]["audio"]["playHostAudio"]


def play_setup_navigation(wait, keys, state, save_capture, window):
    defaults = {"width": 1280, "height": 800, "fps": 60, "bitrateKbps": 20000, "faceButtonLayout": "default", "launchMode": "default", "videoCodec": "h264", "profilePreference": "auto", "encoderBackend": ""}
    chosen = {"width": 1920, "height": 1080, "fps": 30, "bitrateKbps": 30000, "faceButtonLayout": "positions", "launchMode": "default", "videoCodec": "h264", "profilePreference": "auto", "encoderBackend": ""}

    keys("Up", "Up", "Up", "Right", "Return", "Down", "Down", "Down", "Return")
    wait(lambda s: s.get("faceDefaultsOpen"))
    keys("Down", "Return")
    wait(lambda s: s.get("defaultFaceButtonLayout") == "positions" and s.get("focus") == "library-face-default")
    save_capture("play-setup-device-face-default.png")
    keys("Return", "Up", "Escape")
    wait(lambda s: not s.get("faceDefaultsOpen") and s.get("defaultFaceButtonLayout") == "positions")
    keys("Escape", "Down", "Down", "Down")
    wait(lambda s: s.get("focus") == "gamestream-app-42")

    def review(expected):
        keys("Return", "Return")
        wait(lambda s: s.get("nativePreviewOpen") and s.get("focus") == "native-preview-action"
             and s.get("playSetup", {}).get("configuration") == expected)

    def customize():
        keys("Down", "Return", "Down", "Down", "Return", "Down", "Return", "Up", "Return", "Down", "Return", "Down", "Return")
        keys("Down", "Return", "Down", "Down", "Return")
        wait(lambda s: s.get("playSetup", {}).get("configuration") == chosen and s.get("focus") == "play-setup-face-buttons")

    review(defaults)
    assert state()["playSetup"]["effectiveFaceButtonLayout"] == "positions", "device default was not inherited"
    save_capture("play-setup-library-defaults.png")
    customize()
    save_capture("play-setup-library-custom.png")
    # Escape from a picker must discard only the highlighted choice.
    keys("Return", "Up", "Escape")
    wait(lambda s: s.get("nativePreviewOpen") and not s.get("playSetup", {}).get("choicesOpen")
         and s.get("focus") == "play-setup-face-buttons" and s["playSetup"]["configuration"] == chosen)
    # A game can override the inherited swap without changing the device default.
    point = state()["playSetup"]["controls"]["faceButtons"]
    command("xdotool", "mousemove", "--window", window, str(point["x"]), str(point["y"]), "click", "1")
    wait(lambda s: s.get("playSetup", {}).get("choicesOpen"))
    point = state()["playSetup"]["choiceCenters"][1]
    command("xdotool", "mousemove", "--window", window, str(point["x"]), str(point["y"]), "click", "1")
    wait(lambda s: s.get("playSetup", {}).get("effectiveFaceButtonLayout") == "labels")
    assert state()["defaultFaceButtonLayout"] == "positions", "game choice changed the device default"
    keys("Return", "Down", "Return")
    wait(lambda s: s.get("playSetup", {}).get("configuration") == chosen)
    keys("Escape", "Escape", "Left")
    wait(lambda s: s.get("focus") == "gamestream-app-7")
    review(defaults)
    # Pointer selection follows the same persisted route, then reset only this game.
    point = state()["playSetup"]["controls"]["resolution"]
    command("xdotool", "mousemove", "--window", window, str(point["x"]), str(point["y"]), "click", "1")
    wait(lambda s: s.get("playSetup", {}).get("choicesOpen"))
    keys("Down", "Return")
    wait(lambda s: s.get("playSetup", {}).get("configuration", {}).get("height") == 720)
    keys("Down", "Down", "Down", "Down", "Down", "Down", "Return")
    wait(lambda s: s.get("playSetup", {}).get("configuration") == defaults and not s["playSetup"]["custom"])
    assert state()["playSetup"]["effectiveFaceButtonLayout"] == "positions", "game reset lost device inheritance"
    keys("Escape", "Escape", "Right")
    review(chosen)
    keys("Escape", "Escape", "Up", "Up", "Up", "Left", "Return")
    wait(lambda s: s.get("pickerOpen"))
    keys("Down", "Return")
    wait(lambda s: s.get("host") == "b" and not s.get("busy") and s.get("focus") == "gamestream-app-7")
    keys("Right")
    review(defaults)  # Same numeric game ID on another PC must not inherit choices.
    keys("Escape", "Escape", "Up", "Up", "Up", "Left", "Return")
    wait(lambda s: s.get("pickerOpen"))
    keys("Up", "Return")
    wait(lambda s: s.get("host") == "a" and not s.get("busy") and s.get("focus") == "gamestream-app-7")
    review(defaults)
    customize()
    command("xdotool", "windowsize", window, "960", "600")
    save_capture("play-setup-library-small.png")
    keys("Return")
    wait(lambda s: s.get("playSetup", {}).get("choicesOpen"))
    save_capture("play-setup-library-small-picker.png")
    keys("Escape", "Escape", "Escape")
    wait(lambda s: s.get("focus") == "gamestream-app-7" and not s.get("nativePreviewOpen"))


def open_game_review(wait, keys):
    keys("Return")
    wait(lambda s: s.get("detailOpen") and s.get("focus") in ("game-detail-play", "game-detail-back"))
    activate_game_review(wait, keys)


def activate_game_review(wait, keys):
    focus_game_play(wait, keys)
    keys("Return")
    wait(lambda s: s.get("nativePreviewOpen"))


def focus_game_play(wait, keys):
    ready = wait(lambda s: s.get("detailOpen") and not s.get("busy") and s.get("launchEnabled"))
    # A background refresh can disable Play as details open. Completion preserves
    # Back focus; a second Return there would close details instead of reviewing.
    if ready.get("focus") == "game-detail-back":
        keys("Right")
    wait(lambda s: s.get("focus") == "game-detail-play")


def stream_plan_navigation(wait, keys, state, fixtures, save_capture, window, settle, pyrowave_built):
    host = fixtures["a"]

    def review():
        open_game_review(wait, keys)

    def close():
        keys("Escape", "Escape")
        wait(lambda s: not s.get("nativePreviewOpen") and not s.get("detailOpen"))

    def resolution():
        # Opening the popup can precede the editor's deferred layout.
        settle()
        point = state()["playSetup"]["controls"]["resolution"]
        command("xdotool", "mousemove", "--window", window, str(point["x"]), str(point["y"]), "click", "1")
        wait(lambda s: s.get("playSetup", {}).get("choicesOpen"))

    # Actual standalone HTTP->backend->Main model->Play Setup, beyond the
    # direct QML/worker fixture. This host hint must not disable ordinary codecs.
    capture_words = "PyroWave cannot read this HDR desktop. Choose HEVC or use a supported SDR capture route."
    host["capture"]["pyrowave_unavailable"] = {"reason": "fp16_capture", "message": capture_words}
    wait(lambda s: s.get("streamCapabilities", {}).get("pyrowaveUnavailableReason") == "fp16_capture")
    assert state()["streamCapabilities"]["pyrowaveUnavailableMessage"] == capture_words
    review()
    plan = state()["playSetup"]["streamPlan"]
    assert state()["playSetup"]["playEnabled"], "capture refusal disabled ordinary H.264"
    codecs = {choice["videoCodec"]: choice for choice in plan["codecs"]}
    assert "pyrowave" in codecs, "standalone hid the PyroWave choice"
    pyro = codecs["pyrowave"]
    assert pyro["label"] == "PyroWave · Unavailable", pyro
    if pyrowave_built:
        assert pyro["detail"] == capture_words, "standalone lost the PC's exact PyroWave refusal"
    else:
        assert pyro["available"] is False, pyro
        assert pyro["detail"] == "This Nova build does not include PyroWave. Install the standard Nova Linux package or choose another codec.", pyro
    for key, label in (("auto", "Auto"), ("h264", "H.264"), ("hevc", "HEVC")):
        assert codecs[key]["label"] == label and codecs[key].get("available", True), codecs[key]
    assert [rate["fps"] for rate in plan["rates"]] == [30, 60], "host rate became unsupported client rate"
    assert plan["videoLabel"] == "H.264 · SDR" and plan["resolutions"][-1]["recommended"], "effective format/recommendation missing"
    resolution()
    keys("Down", "Down", "Down")
    save_capture("stream-plan-resolution.png")
    keys("Return")
    wait(lambda s: s["playSetup"]["configuration"]["height"] == 1200)
    assert state()["playSetup"]["configuration"]["fps"] == 60, "resolution adopted the host planner's 90 fps"
    save_capture("stream-plan-review.png")
    close()
    host["capture"]["max_fps"] = 30
    wait(lambda s: s.get("streamCapabilities", {}).get("maxFps") == 30 and not s.get("busy"))
    review()
    plan = state()["playSetup"]["streamPlan"]
    assert plan["configuration"]["fps"] == 30 and state()["playSetup"]["configuration"]["fps"] == 60
    assert state()["playSetup"]["playEnabled"] and plan["adjustment"] and len(plan["rates"]) == 1
    save_capture("stream-plan-adjusted.png")
    command("xdotool", "windowsize", window, "960", "600")
    save_capture("stream-plan-adjusted-small.png")
    close()
    host["capture"]["codecs"] = ["hevc"]
    wait(lambda s: s.get("streamCapabilities", {}).get("h264") is False and not s.get("busy"))
    review()
    assert not state()["playSetup"]["playEnabled"] and "This PC does not offer the selected video codec" in state()["playSetup"]["streamPlan"]["reason"]
    save_capture("stream-plan-codec-unavailable.png")
    close()
    host["capture"]["codecs"] = ["h264", "hevc"]
    host["capture"]["max_fps"] = "60"
    wait(lambda s: s.get("streamCapabilities", {}).get("valid") is False and not s.get("busy"))
    review()
    assert not state()["playSetup"]["playEnabled"], "malformed capabilities left Play enabled"
    close()
    host["capture"]["max_fps"] = 240
    for game in host["metadata"]:
        game["display_planner"]["choices"][0]["target_mode"] = "3840x2400x90"
    wait(lambda s: s.get("streamCapabilities", {}).get("maxFps") == 240 and not s.get("busy"))
    review()
    plan = state()["playSetup"]["streamPlan"]
    assert plan["configuration"]["fps"] == 60 and state()["playSetup"]["configuration"]["height"] == 1200
    assert any(choice["recommended"] and choice["width"] == 3840 for choice in plan["resolutions"]), "advanced host recommendation missing"
    close()
    keys("Left")
    review()
    assert state()["playSetup"]["configuration"]["width"] == 1280, "display preferences crossed games"
    resolution()
    keys("Down", "Down", "Down", "Return")
    wait(lambda s: s["playSetup"]["configuration"]["height"] == 1200)
    close()
    keys("Up", "Up", "Up", "Left", "Return", "Down", "Return")
    wait(lambda s: s.get("host") == "b" and not s.get("busy"))
    review()
    plan = state()["playSetup"]["streamPlan"]
    assert plan["playable"] and plan["configuration"]["width"] == 1280 and len(plan["rates"]) == 2
    assert not any(choice["recommended"] for choice in plan["resolutions"]), "PC recommendations crossed hosts"
    close()
    keys("Up", "Up", "Up", "Left", "Return", "Up", "Return")
    wait(lambda s: s.get("host") == "a" and not s.get("busy"))


def launch_mode_navigation(wait, keys, state, fixtures, save_capture, window, settle):
    host = fixtures["a"]

    def review():
        open_game_review(wait, keys)

    def close():
        keys("Escape", "Escape")
        wait(lambda s: not s.get("nativePreviewOpen") and not s.get("detailOpen"))

    def choose(index):
        settle()
        before_click = state()
        point = before_click["playSetup"]["controls"]["launchMode"]
        command("xdotool", "mousemove", "--window", window, str(point["x"]), str(point["y"]), "click", "1")
        try:
            wait(lambda s: s.get("playSetup", {}).get("choicesOpen"))
        except AssertionError as error:
            # The timeout state only shows the final layout. Retain the state used
            # to aim the click, without adding another observation or input delay.
            diagnostics = {"window": window, "point": point,
                "beforeClick": {key: before_click.get(key) for key in
                    ("width", "height", "windowActive", "focus", "nativePreviewOpen", "playSetup")}}
            for name, args in (("pointerAfterTimeout", ("getmouselocation", "--shell")),
                               ("windowAfterTimeout", ("getwindowgeometry", "--shell", window))):
                try:
                    diagnostics[name] = command("xdotool", *args)
                except (OSError, subprocess.SubprocessError) as probe_error:
                    diagnostics[name] = f"Unavailable: {probe_error}"
            raise AssertionError(f"Launch-mode click diagnostics: {json.dumps(diagnostics)}\n{error}") from error
        keys("Up", "Up", "Up")
        for _ in range(index):
            keys("Down")
        keys("Return")
        wait(lambda s: not s.get("playSetup", {}).get("choicesOpen"))

    review()
    assert state()["playSetup"]["launchChoices"] == ["default", "headless_stream", "desktop_display"], "picker ignored host/game intersection"
    choose(1)
    wait(lambda s: s.get("playSetup", {}).get("configuration", {}).get("launchMode") == "headless_stream")
    save_capture("launch-mode-private.png")
    close()
    host["catalog"]["capabilities"]["modes"][0]["available"] = False
    wait(lambda s: s.get("launchPolicy", {}).get("allowed") == ["desktop_display"] and not s.get("busy"))
    review()
    wait(lambda s: s.get("playSetup", {}).get("configuration", {}).get("launchMode") == "default"
         and s["playSetup"]["notice"])
    save_capture("launch-mode-retired.png")
    close()
    host["catalog"]["capabilities"]["modes"][0]["available"] = True
    wait(lambda s: "headless_stream" in s.get("launchPolicy", {}).get("allowed", []) and not s.get("busy"))
    review()
    assert state()["playSetup"]["configuration"]["launchMode"] == "default", "retired choice silently returned"
    choose(1)
    close()
    host["catalog_status"] = 503
    wait(lambda s: not s.get("launchPolicy", {}).get("known", True) and not s.get("busy"))
    review()
    wait(lambda s: not s.get("playSetup", {}).get("launchModeAllowed", True))
    assert not state()["playSetup"]["playEnabled"], "unverified saved mode left Play enabled"
    assert state()["playSetup"]["configuration"]["launchMode"] == "headless_stream", "temporary outage erased the saved mode"
    save_capture("launch-mode-unverified.png")
    choose(0)
    wait(lambda s: s.get("playSetup", {}).get("launchModeAllowed"))
    close()
    host["catalog_status"] = 200
    wait(lambda s: s.get("launchPolicy", {}).get("known") and not s.get("busy"))
    keys("Left")
    review()
    assert state()["playSetup"]["configuration"]["launchMode"] == "default", "mode crossed game boundary"
    choose(2)
    command("xdotool", "windowsize", window, "960", "600")
    save_capture("launch-mode-small.png")
    keys("Return")
    wait(lambda s: s.get("playSetup", {}).get("choicesOpen"))
    save_capture("launch-mode-picker-small.png")
    keys("Escape")
    close()
    for mode in host["catalog"]["capabilities"]["modes"]:
        mode["available"] = mode["session_overridable"] = True
    wait(lambda s: len(s.get("launchPolicy", {}).get("allowed", [])) == 6 and not s.get("busy"))
    review()
    assert len(state()["playSetup"]["launchChoices"]) == 7, "full catalog lost a selectable mode"
    settle()
    point = state()["playSetup"]["controls"]["launchMode"]
    command("xdotool", "mousemove", "--window", window, str(point["x"]), str(point["y"]), "click", "1")
    wait(lambda s: s.get("playSetup", {}).get("choicesOpen"))
    keys("Down", "Down", "Down")
    save_capture("launch-mode-all-options-small.png")
    keys("Escape")
    close()
    keys("Up", "Up", "Up", "Left", "Return", "Down", "Return")
    wait(lambda s: s.get("host") == "b" and not s.get("busy"))
    review()
    assert state()["playSetup"]["launchChoices"] == ["default"] and state()["playSetup"]["configuration"]["launchMode"] == "default", "standard host inherited Polaris modes"
    close()
    keys("Up", "Up", "Up", "Left", "Return", "Up", "Return")
    wait(lambda s: s.get("host") == "a" and not s.get("busy"))


def artwork_navigation(wait, keys, state, fixtures, save_capture):
    a = fixtures["a"]
    wait(lambda s: s.get("game") == "game-42" and s.get("artwork", {}).get("heroReady"))
    save_capture("artwork-grid.png")
    for target in ("library-filter-all", "library-search", "library-options"):
        keys("Up")
        wait(lambda s: s.get("focus") == target)
    keys("Return")
    wait(lambda s: s.get("optionsOpen") and s.get("focus") == "library-layout-option")
    for layout in ("compact", "stage"):
        keys("Return")
        wait(lambda s: s.get("layout") == layout and s.get("optionsOpen")
             and s.get("focus") == "library-layout-option")
    keys("Escape")
    wait(lambda s: not s.get("optionsOpen") and s.get("focus") == "library-options")
    for target in ("library-search", "library-filter-all", "game-42"):
        keys("Down")
        wait(lambda s: s.get("focus") == target)
    wait(lambda s: s.get("layout") == "stage" and s.get("focus") == "game-42" and s.get("artwork", {}).get("iconReady"))
    keys("Left")
    wait(lambda s: s.get("focus") == "game-7" and s.get("artwork", {}).get("heroReady") and s["artwork"]["iconReady"])
    save_capture("artwork-stage.png")
    keys("Return")
    wait(lambda s: s.get("detailOpen") and s.get("artwork", {}).get("logoReady") and s["artwork"]["posterReady"])
    save_capture("artwork-details.png")
    keys("Escape")
    wait(lambda s: s.get("focus") == "game-7" and s.get("artwork", {}).get("iconReady"))
    previous = state()["artwork"].copy()
    game = a["metadata"][0]
    before_requests = len([path for path in a["artwork_requests"] if "/game-7/" in path])
    game["last_launched"] = 1718200000
    wait(lambda s: s.get("metadata", {}).get("lastLaunched") == 1718200000 and not s.get("busy"))
    assert state()["artwork"]["hero"] == previous["hero"] and state()["artwork"]["poster"] == previous["poster"], "metadata refresh replaced artwork"
    assert len([path for path in a["artwork_requests"] if "/game-7/" in path]) == before_requests, "metadata refresh refetched cached art"
    game["artwork"]["revision"] = "two"
    wait(lambda s: s.get("artwork", {}).get("key") != previous["key"] and s["artwork"]["heroReady"]
         and s.get("focus") == "game-7" and not s.get("busy"))
    assert state()["artwork"]["hero"] != previous["hero"], "new manifest revision retained old hero"
    save_capture("artwork-stage-refreshed.png")
    game["artwork"]["revision"] = "three"
    for kind in ("hero", "logo", "icon"):
        game["artwork"]["assets"][kind]["cached"] = False
    wait(lambda s: s.get("artwork", {}).get("hero") == "" and not s["artwork"]["heroReady"] and not s.get("busy"))
    keys("Return")
    wait(lambda s: s.get("detailOpen") and s.get("artwork", {}).get("posterReady") and not s["artwork"]["logoReady"])
    save_capture("artwork-details-fallback.png")
    keys("Escape")
    wait(lambda s: not s.get("detailOpen") and s.get("focus") == "game-7")
    keys("Right", "Right")
    wait(lambda s: s.get("game") == "game-103" and any("/game-103/artwork/hero" in p for p in a["artwork_requests"]))
    assert not state()["artwork"]["heroReady"], "denied hero retained the previous game's pixels"
    keys("Return")
    wait(lambda s: s.get("detailOpen") and any("/game-103/artwork/logo" in p for p in a["artwork_requests"]))
    assert not state()["artwork"]["logoReady"], "denied logo suppressed the title fallback"
    save_capture("artwork-denied-fallback.png")
    keys("Escape")
    wait(lambda s: not s.get("detailOpen") and s.get("focus") == "game-103")
    keys("Up")
    wait(lambda s: s.get("focus") == "library-stage-review")
    keys("Up", "Up", "Up")
    wait(lambda s: s.get("focus") == "library-options")
    keys("Left")
    wait(lambda s: s.get("focus") == "library-host-button" and not s.get("busy"))
    keys("Return")
    wait(lambda s: s.get("pickerOpen"))
    keys("Down", "Return")
    wait(lambda s: s.get("host") == "b" and not s.get("busy") and s.get("focus") == "gamestream-app-7")
    assert state()["artwork"]["hero"] == "" and state()["artwork"]["logo"] == "", "artwork crossed PC boundary"


def automatic_navigation(wait, keys, state, fixtures, save_capture, window):
    a, b = fixtures["a"], fixtures["b"]
    other_requests = len(b["requests"])
    a["entered"].clear()
    a["release"].clear()
    wait(lambda s: s.get("busy") and s.get("automatic") and not s.get("launchEnabled"))
    assert a["entered"].wait(3), "automatic check did not request the app list"
    # Navigation remains usable while the background response is pending. The
    # completion must retain the current choice, not the choice at request time.
    keys("Left")
    wait(lambda s: s.get("game") == "gamestream-app-7")
    a["games"] = [(42, "Orbit & Beyond — live"), (7, "Moonlit Harbor — live"), (103, "Northern Lights")]
    a["release"].set()
    wait(lambda s: not s.get("busy") and s.get("title") == "Moonlit Harbor — live"
         and s.get("focus") == "gamestream-app-7")
    save_capture("library-auto-updated.png")
    previous = len(a["requests"])
    wait(lambda s: len(a["requests"]) >= previous+4 and not s.get("busy"))
    assert state()["game"] == "gamestream-app-7" and state()["focus"] == "gamestream-app-7", "unchanged check moved focus"

    a["games"] = [(42, "Orbit & Beyond — live"), (103, "Northern Lights")]
    wait(lambda s: s.get("game") == "gamestream-app-103" and s.get("focus") == "gamestream-app-103"
         and not s.get("busy"))
    keys("Up", "Up", "Up", "Left", "Return")
    wait(lambda s: s.get("pickerOpen") is True)
    paused = len(a["requests"])
    a["games"] = [(42, "Orbit & Beyond — live"), (103, "Northern Lights — refreshed")]
    time.sleep(1.05)
    assert len(a["requests"]) == paused and state()["pickerOpen"], "PC picker did not pause polling"
    keys("Escape")
    wait(lambda s: s.get("title") == "Northern Lights — refreshed" and s.get("focus") == "gamestream-app-103"
         and not s.get("busy"))

    open_game_review(wait, keys)
    paused = len(a["requests"])
    time.sleep(1.05)
    assert len(a["requests"]) == paused, "native review did not pause polling"
    keys("Escape", "Escape")
    wait(lambda s: not s.get("nativePreviewOpen") and s.get("focus") == "gamestream-app-103" and not s.get("busy"))
    command("xdotool", "windowunmap", window)
    wait(lambda s: s.get("windowActive") is False and not s.get("busy"))
    paused = len(a["requests"])
    a["games"] = [(42, "Orbit & Beyond — live"), (103, "Northern Lights — welcome back")]
    time.sleep(1.05)
    assert len(a["requests"]) == paused, "inactive window polled its PC"
    command("xdotool", "windowmap", window)
    command("xdotool", "windowfocus", "--sync", window)
    wait(lambda s: s.get("title") == "Northern Lights — welcome back" and s.get("focus") == "gamestream-app-103"
         and not s.get("busy"))

    a["unavailable"] = True
    wait(lambda s: s.get("failed") and s.get("games") == [] and not s.get("busy"))
    a["unavailable"] = False
    a["games"] = [(103, "Northern Lights — reconnected")]
    wait(lambda s: s.get("title") == "Northern Lights — reconnected" and not s.get("busy") and not s.get("failed")
         and s.get("focus") == "gamestream-app-103")
    save_capture("library-auto-recovered.png")
    a["denied"] = True
    wait(lambda s: s.get("failed") and s.get("games") == [] and not s.get("busy"))
    rejected = len(a["requests"])
    a["denied"] = False
    time.sleep(1.8)
    assert len(a["requests"]) == rejected and not state()["launchEnabled"], "auth rejection retried automatically"
    keys("Up", "Up", "Up", "Right", "Return")
    wait(lambda s: s.get("focus") == "library-refresh-button")
    keys("Return")
    wait(lambda s: s.get("title") == "Northern Lights — reconnected" and not s.get("busy") and s.get("launchEnabled"))
    assert len(b["requests"]) == other_requests, "automatic refresh contacted a different PC"


def filter_navigation(wait, keys, state, fixtures, save_capture):
    def filter_focus(index):
        for _ in range(8):
            previous = state().get("focus")
            if previous.startswith("library-filter-"):
                break
            keys("Up")
            wait(lambda s: s.get("focus") != previous)
        assert state()["focus"].startswith("library-filter-"), state()
        keys(*(["Left"] * 4 + ["Right"] * index))
        expected = ["all", "recent", "source", "more"][index]
        wait(lambda s: s.get("focus") == "library-filter-"+expected)

    def visible(ids, **expected):
        wait(lambda s: s.get("visibleGames") == ["game-"+str(value) for value in ids]
             and all(s.get(key) == value for key, value in expected.items()))

    def choose(index, kind):
        wait(lambda s: (s.get("filterChoicesOpen") or s.get("sortChoicesOpen"))
             and s.get("focus", "").startswith("library-choice-"))
        keys(*(["Up"] * 8 + ["Down"] * index))
        wait(lambda s: s.get("focus") == f"library-choice-{kind}-{index}")
        keys("Return")
        wait(lambda s: not s.get("filterChoicesOpen") and not s.get("sortChoicesOpen"))

    def sort(index, mode):
        selected = state()["game"]
        filter_focus(0)
        keys("Up", "Up", "Return")
        wait(lambda s: s.get("optionsOpen") and s.get("focus") == "library-layout-option")
        keys("Down", "Return")
        choose(index, "sort")
        wait(lambda s: s.get("sort") == mode and s.get("game") == selected)
        keys("Escape", "Down", "Down", "Down")
        wait(lambda s: s.get("focus") == s.get("game"))

    keys("Return")
    focus_game_play(wait, keys)
    assert state()["metadata"]["labels"] == "Heroic · Windows · Wine"
    assert "2024" in state()["lastPlayedLabel"], "epoch seconds rendered as a 1970 date"
    save_capture("android-details-metadata.png")
    keys("Escape")
    wait(lambda s: not s.get("detailOpen") and s.get("focus") == s.get("game"))
    filter_focus(1)
    keys("Return")
    visible([42, 106, 7, 103], filter="recent", focus="library-filter-recent")
    save_capture("android-recent-filter.png")
    filter_focus(2)
    keys("Return")
    choose(2, "source")
    visible([42, 106], filter="source", filterValue="heroic")
    keys("Up")
    wait(lambda s: s.get("focus") == "library-search")
    command("xdotool", "type", "--clearmodifiers", "architect")
    visible([106], filter="source", query="architect", focus="library-search")
    keys("Return", "Return")
    wait(lambda s: s.get("detailOpen") and s.get("game") == "game-106")
    keys("Escape")
    visible([106], query="architect", focus="game-106")
    keys("Escape")
    wait(lambda s: s.get("filter") == "all" and s.get("query") == "")

    filter_focus(3)
    keys("Return")
    choose(1, "category")
    visible([7, 103, 106], filter="category", filterValue="cinematic")
    keys("Return")
    wait(lambda s: s.get("filterChoicesOpen"))
    save_capture("android-more-filters.png")
    choose(5, "genre")
    visible([7, 106], filter="genre", filterValue="Puzzle")
    filter_focus(0)
    keys("Return", "Down")
    wait(lambda s: s.get("filter") == "all" and s.get("focus") == s.get("game"))
    sort(3, "name-desc")
    visible([106, 42, 7, 105, 104, 103], sort="name-desc")
    sort(4, "source")
    visible([7, 103, 105, 42, 106, 104], sort="source")
    # Select the same explicit game through the observed grid geometry. A
    # density/font change may move it to another row; it must not change identity.
    for _ in range(len(state()["visibleGames"])):
        snapshot = state()
        if snapshot["game"] == "game-106":
            break
        current = snapshot["visibleGames"].index(snapshot["game"])
        target = snapshot["visibleGames"].index("game-106")
        direction = "Right" if current < target else "Up" if current % snapshot["columns"] == 0 else "Left"
        keys(direction)
        wait(lambda s: s.get("game") != snapshot["game"] and s.get("focus") == s.get("game"))
    wait(lambda s: s.get("focus") == "game-106" and s.get("game") == "game-106")
    keys("Return")
    wait(lambda s: s.get("detailOpen") and s.get("game") == "game-106")
    # hdr_supported remains a parsed wire field, not a per-title HDR claim.
    selected_payload = next(game for game in fixtures["a"]["metadata"] if game["id"] == "game-106")
    assert state()["metadata"]["hdrSupported"] == selected_payload["hdr_supported"]
    metadata_before = {key: value for key, value in state()["metadata"].items() if key != "hdrSupported"}
    save_capture("android-source-details.png")
    keys("Escape")
    filter_focus(0)

    # The host's HDR support bit is not evidence that a game renders in HDR.
    # Changing only that bit must preserve the games and selected Play action.
    a = fixtures["a"]
    a["entered"].clear()
    a["release"].clear()
    keys("Down")
    wait(lambda s: s.get("busy") and s.get("automatic"))
    assert a["entered"].wait(3), "automatic Polaris list read never arrived"
    for game in a["metadata"]:
        game["hdr_supported"] = True
    a["release"].set()
    visible([7, 103, 105, 42, 106, 104], filter="all", sort="source", busy=False, focus="game-106")
    assert state()["game"] == "game-106" and state()["launchEnabled"]
    assert state()["metadata"]["hdrSupported"] is True, "uniform host HDR metadata was not parsed"
    assert {key: value for key, value in state()["metadata"].items() if key != "hdrSupported"} == metadata_before
    save_capture("android-source-refreshed.png")

    # Switching to a standard host resets host-specific constraints. It has no
    # play history, and that empty state must offer a local way back to games.
    filter_focus(0)
    keys("Up", "Up", "Left", "Return")
    wait(lambda s: s.get("pickerOpen") and s.get("focus") == "a")
    keys("Down", "Return")
    wait(lambda s: s.get("host") == "b" and not s.get("busy") and s.get("focus") == "gamestream-app-7")
    assert state()["filter"] == "all" and state()["query"] == ""
    filter_focus(1)
    keys("Return", "Down")
    wait(lambda s: s.get("visibleGames") == [] and s.get("focus") == "game-empty-state" and not s.get("launchEnabled"))
    save_capture("android-no-recent-games.png")
    keys("Return")
    wait(lambda s: s.get("filter") == "all" and s.get("focus") == "gamestream-app-7")
    filter_focus(3)
    keys("Return")
    wait(lambda s: s.get("filterChoicesOpen") and s.get("focus") == "library-choice-back")
    keys("Escape")
    wait(lambda s: not s.get("filterChoicesOpen") and s.get("focus") == "library-filter-more")

    filter_focus(0)
    keys("Up", "Up", "Left", "Return")
    wait(lambda s: s.get("pickerOpen") and s.get("focus") == "b")
    keys("Up", "Return")
    wait(lambda s: s.get("host") == "a" and not s.get("busy") and s.get("focus") == s.get("game"))
    filter_focus(3)
    keys("Return")
    choose(5, "genre")
    visible([7, 106], filter="genre", filterValue="Puzzle", sort="source")


def steam_app_navigation(wait, keys, state, save_capture, window):
    keys("Up", "Up", "Up", "Right", "Return")
    wait(lambda s: s.get("systemOpen"))
    for _ in range(14):
        if state().get("focus") == "library-add-nova-steam":
            break
        keys("Down")
    wait(lambda s: s.get("focus") == "library-add-nova-steam")
    keys("Return")
    wait(lambda s: s.get("appShortcut", {}).get("opened") and s.get("focus") == "app-steam-add")
    assert not state()["appShortcut"]["status"]["busy"] and not state()["appShortcut"]["status"]["ok"]
    save_capture("add-nova-steam-1280.png")
    command("xdotool", "windowsize", window, "960", "600")
    save_capture("add-nova-steam-960.png")
    keys("Escape")
    wait(lambda s: not s.get("appShortcut", {}).get("opened") and s.get("focus") == "library-add-nova-steam")
    keys("Escape")
    wait(lambda s: not s.get("systemOpen"))

def handoff_limits_navigation(wait, keys, state, save_capture, window, record):
    title = state()["title"]
    keys("Right")
    wait(lambda s: s.get("focus") == "handoff-primary-action")
    keys("Return")
    wait(lambda s: s.get("handoffReview", {}).get("opened") and s.get("focus") == "moonlight-review-continue")
    assert not record.exists(), "review started Moonlight before confirmation"
    limits = state()["handoffReview"]["limits"]
    assert all(word in limits for word in ("NovaHUD", "Command Center", "Doctor", "Live Bitrate", "PyroWave")), limits
    save_capture("moonlight-handoff-review-1280.png")
    keys("Escape")
    wait(lambda s: not s.get("handoffReview", {}).get("opened") and s.get("focus") == "handoff-primary-action")
    assert not record.exists(), "Back launched Moonlight"
    keys("Return")
    wait(lambda s: s.get("handoffReview", {}).get("opened"))
    command("xdotool", "windowsize", window, "960", "600")
    save_capture("moonlight-handoff-review-960.png")
    keys("Return")
    wait(lambda s: not s.get("handoffReview", {}).get("opened") and record.exists())
    assert record.read_text().splitlines() == ["stream", "a", title, "--display-mode", "fullscreen"], record.read_text()


def wake_pc_navigation(wait, keys, state, save_capture, window):
    keys("Up", "Up", "Up", "Right", "Return")
    wait(lambda s: s.get("systemOpen"))
    for _ in range(12):
        if state().get("focus") == "library-wake-pc":
            break
        keys("Down")
    wait(lambda s: s.get("focus") == "library-wake-pc")
    keys("Return")
    wait(lambda s: s.get("hostWake", {}).get("opened") and s.get("focus") == "host-wake-mac")
    assert state()["hostWake"]["status"]["hostId"] == "a" and not state()["hostWake"]["status"]["canWake"]
    save_capture("wake-first-open-1280.png")
    keys("Return")
    wait(lambda s: s.get("hostWake", {}).get("keyboardOpen"))
    command("xdotool", "type", "--clearmodifiers", "02:11:22:33:44:55")
    keys("Return")
    wait(lambda s: not s.get("hostWake", {}).get("keyboardOpen") and s.get("hostWake", {}).get("dirty"))
    assert not state()["hostWake"]["status"]["canWake"], "editor Done saved a MAC"
    keys("Down", "Return")
    wait(lambda s: s.get("hostWake", {}).get("status", {}).get("mac") == "02:11:22:33:44:55" and s.get("focus") == "host-wake-send")
    save_capture("wake-saved-1280.png")
    keys("Escape")
    wait(lambda s: not s.get("hostWake", {}).get("opened") and s.get("focus") == "library-wake-pc")
    keys("Return")
    wait(lambda s: s.get("hostWake", {}).get("opened") and s.get("focus") == "host-wake-send")
    command("xdotool", "windowsize", window, "960", "600")
    save_capture("wake-saved-960.png")
    keys("Up", "Up", "Return")
    wait(lambda s: s.get("hostWake", {}).get("keyboardOpen"))
    keys("Escape")
    wait(lambda s: s.get("hostWake", {}).get("opened") and not s.get("hostWake", {}).get("keyboardOpen") and s.get("focus") == "host-wake-mac")
    keys("Escape")
    wait(lambda s: not s.get("hostWake", {}).get("opened") and s.get("focus") == "library-wake-pc")
    keys("Escape")
    wait(lambda s: not s.get("systemOpen") and s.get("focus") == "library-system")


def host_power_navigation(wait, keys, state, fixtures, save_capture, window, settle, observation):
    hold_number = 0
    def power_phase(value):
        return lambda s: s.get("hostPower", {}).get("phase") == value
    def open_power():
        keys("Return")
        wait(lambda s: s.get("hostPowerOpen") and power_phase("ready")(s) and s.get("focus") == "host-power-hold")
    def hold():
        nonlocal hold_number
        hold_number += 1
        command("xdotool", "keydown", "Return")
        # A controller phase alone does not prove the UI is ready for Cancel.
        # Require the real focused action, and observe the raw key release before
        # sending another press, just as keys() does for ordinary taps.
        started = time.monotonic()
        samples = []

        def countdown(current):
            # Failure evidence only: the predicate, polling and deadline stay with wait().
            # Metadata follows the existing state read; one sample need not name the same
            # atomic write, while a sustained freeze or advancing writes remain observable.
            power = current.get("hostPower", {})
            sample = {"elapsed_s": round(time.monotonic() - started, 4),
                      "phase": power.get("phase"), "progress": power.get("progress"),
                      "focus": current.get("focus"), "opened": current.get("hostPowerOpen")}
            try:
                stat = observation.stat()
                sample.update(mtime_ns=stat.st_mtime_ns, inode=stat.st_ino, size=stat.st_size)
            except OSError as error:
                sample["stat_errno"] = error.errno
            samples.append(sample)
            del samples[:-240]
            return current.get("hostPowerOpen") and power_phase("countdown")(current) and current.get("focus") == "host-power-cancel"

        try:
            before = wait(countdown)
        except AssertionError:
            print("NOVA_DECK_HOST_POWER_HOLD_SAMPLES_V1 " + json.dumps({
                "hold": hold_number, "outcome": "failed-awaiting-countdown",
                "metadata_collected_after_state_read": True, "samples": samples,
            }), flush=True)
            raise
        print("NOVA_DECK_HOST_POWER_HOLD_SAMPLES_V1 " + json.dumps({
            "hold": hold_number, "outcome": "countdown", "samples": len(samples),
            "distinct_writes": len({(s.get("mtime_ns"), s.get("inode")) for s in samples
                                    if "mtime_ns" in s}),
        }), flush=True)
        print("NOVA_DECK_HOST_POWER_HOLD_V1 " + json.dumps({"stage": "before-keyup", "phase": before["hostPower"]["phase"],
              "focus": before.get("focus"), "opened": before.get("hostPowerOpen")}), flush=True)
        command("xdotool", "keyup", "Return")
        settle()
        after = state()
        print("NOVA_DECK_HOST_POWER_HOLD_V1 " + json.dumps({"stage": "after-keyup-observed", "phase": after.get("hostPower", {}).get("phase"),
              "focus": after.get("focus"), "opened": after.get("hostPowerOpen")}), flush=True)
        wait(countdown)
    a = fixtures["a"]
    keys("Up", "Up", "Up", "Right", "Return")
    for _ in range(12):
        if state().get("focus") == "library-steam-controls":
            break
        keys("Down")
    wait(lambda s: s.get("focus") == "library-steam-controls")
    keys("Down")
    wait(lambda s: s.get("focus") == "library-sleep-host")
    open_power()
    save_capture("host-sleep-ready.png")
    keys("Return")
    wait(power_phase("ready"))
    assert not a["sleeps"], "a tap sent sleep"
    hold()
    save_capture("host-sleep-countdown.png")
    keys("Return")  # Countdown focus is the safe Cancel action.
    wait(lambda s: not s.get("hostPowerOpen") and s.get("focus") == "library-sleep-host")
    assert not a["sleeps"], "cancel sent sleep"
    open_power()
    hold()
    a["power"]["sleep_permitted"] = False
    wait(power_phase("unavailable"), timeout=8)
    assert not a["sleeps"], "permission withdrawn during countdown sent sleep"
    save_capture("host-sleep-denied.png")
    keys("Escape")
    a["power"]["sleep_permitted"] = True
    open_power()
    previous_hold = state()["hostPowerUi"]["hold"]
    command("xdotool", "windowsize", window, "960", "600")
    # Wait for the resized layout, including its scroll gutter, instead of
    # assuming the button center is exactly half the window width.
    wait(lambda s: s.get("width") == 960 and s.get("height") == 600 and
         s.get("focusVisible") and s.get("focus") == "host-power-hold" and
         s.get("hostPowerUi", {}).get("hold", {}).get("x") != previous_hold["x"])
    point = state()["hostPowerUi"]["hold"]
    assert 0 < point["x"] < 960 and 0 < point["y"] < 600, "resized hold control is outside the window"
    command("xdotool", "mousemove", "--window", window, str(point["x"]), str(point["y"]), "mousedown", "1")
    wait(power_phase("countdown"))
    command("xdotool", "mouseup", "1")
    wait(power_phase("confirming"), timeout=8)
    save_capture("host-sleep-confirming-960.png")
    assert len(a["sleeps"]) == 1 and a["sleeps"][0] == b"{}"
    # Acceptance is not sleep: this fixture stays reachable and supplies a fresh
    # failed-suspend receipt. The real production confirmation loop must finish.
    wait(power_phase("awake"), timeout=15)
    assert "running task" in state()["hostPower"]["copy"] and len(a["sleeps"]) == 1
    save_capture("host-sleep-still-awake-960.png")
    keys("Escape")
    wait(lambda s: not s.get("hostPowerOpen") and s.get("focus") == "library-sleep-host")


def host_scope_navigation(wait, keys, state, fixtures, save_capture, window, settle):
    fixture = fixtures["a"]
    def host():
        return state().get("playSetup", {}).get("hostDefaults", {})
    def settled():
        return wait(lambda s: s.get("playSetup", {}).get("hostDefaults", {}).get("opened") and
                    not s["playSetup"]["hostDefaults"]["status"].get("busy"))
    def click(control):
        settle()
        p = host()["controls"][control]
        # --sync waits for motion and hangs if Refresh is already under the pointer.
        command("xdotool", "mousemove", str(p["x"]), str(p["y"]), "click", "1")
        settle()
    def refresh(phase="ready", can_change=True):
        before = len([r for r in fixture["requests"] if r[1] == "/polaris/v1/client-settings"])
        click("refresh")
        wait(lambda s: len([r for r in fixture["requests"] if r[1] == "/polaris/v1/client-settings"]) > before and
             s["playSetup"]["hostDefaults"]["status"].get("phase") == phase and
             s["playSetup"]["hostDefaults"]["status"].get("canChange") == can_change and
             not s["playSetup"]["hostDefaults"]["status"].get("busy"))
    def choose(mode):
        # Refresh recreates the mode rows. A ready status can be observed before
        # their layout and deferred focus restoration have reached the window.
        settle()
        p = next(row["center"] for row in host()["modes"] if row["id"] == mode)
        command("xdotool", "mousemove", str(p["x"]), str(p["y"]), "click", "1")
        settle()
    keys("Return")
    activate_game_review(wait, keys)
    wait(lambda s: s.get("nativePreviewOpen") and s.get("focus") == "native-preview-action")
    original = state()["playSetup"]["configuration"]
    keys("Down")
    wait(lambda s: s.get("focus") == "play-setup-resolution")
    keys("Up")
    wait(lambda s: s.get("focus") == "play-setup-plan-summary")
    keys("Up")
    wait(lambda s: s.get("focus") == "play-setup-every-game")
    keys("Return")
    settled()
    assert host()["status"]["canChange"] and not fixture["settings_posts"]
    assert host()["status"]["settings"]["desiredLabel"] == "Private Stream"
    save_capture("every-game-defaults-1280.png")
    keys("Up")
    wait(lambda s: s.get("focus") == "host-defaults-mode-headless_stream")
    keys("Down", "Down")
    wait(lambda s: s.get("focus") == "host-defaults-mode-headless_dongle")
    keys("Return")
    assert not fixture["settings_posts"], "unavailable mode sent a write"
    save_capture("every-game-unavailable-1280.png")
    keys("Up", "Return")
    # The server records the POST before the app consumes its reply. A prior
    # idle UI snapshot must not satisfy this wait during that interval.
    wait(lambda s: len(fixture["settings_posts"]) == 1 and
         s["playSetup"]["hostDefaults"]["status"].get("copy", "").startswith("Saved on the PC.") and
         not s["playSetup"]["hostDefaults"]["status"].get("busy"))
    assert host()["status"]["settings"]["desiredMode"] == "desktop_display"
    assert host()["status"]["settings"]["effectiveMode"] == "headless_stream"
    assert host()["status"]["settings"]["relaunchRequired"]
    assert not state()["playSetup"]["playEnabled"], "changed host defaults retained old Play review"
    save_capture("every-game-saved-1280.png")
    # Fresh host changes cannot be silently replaced with a choice from stale UI.
    fixture["catalog"]["revision"] = "changed-elsewhere"
    choose("headless_stream")
    wait(lambda s: "settings changed" in s["playSetup"]["hostDefaults"]["status"].get("copy", ""))
    assert len(fixture["settings_posts"]) == 1
    fixture["host_idle"] = False
    refresh(can_change=False)
    assert not host()["status"]["canChange"]
    choose("headless_stream")
    assert len(fixture["settings_posts"]) == 1, "active host admitted settings write"
    command("xdotool", "windowsize", "--sync", window, "960", "600")
    time.sleep(.2)
    save_capture("every-game-active-large-960.png")
    fixture["host_idle"] = True
    refresh()
    fixture["drop_settings"] = True
    choose("headless_stream")
    wait(lambda s: s["playSetup"]["hostDefaults"]["status"].get("phase") == "unconfirmed")
    assert len(fixture["settings_posts"]) == 2 and not host()["status"]["settings"]
    save_capture("every-game-unconfirmed-large-960.png")
    refresh()
    assert len(fixture["settings_posts"]) == 2 and host()["status"]["settings"]["desiredMode"] == "headless_stream"
    assert state()["playSetup"]["configuration"] == original, "host defaults rewrote per-game choices"
    fixture["catalog_status"] = 403
    refresh(phase="unavailable", can_change=False)
    assert not host()["status"]["settings"] and not host()["status"]["canChange"]
    fixture["catalog_status"] = 200
    refresh()
    # Controller-scrollable plan and Back keep the host scope independent.
    keys("Up", "Left", "Down", "Down", "Down", "Down")
    wait(lambda s: s.get("focus") == "host-defaults-plan")
    save_capture("every-game-read-focus-large-960.png")
    keys("Escape")
    wait(lambda s: not s["playSetup"]["hostDefaults"]["opened"] and s.get("focus") == "play-setup-back")
    save_capture("every-game-review-invalidated-large-960.png")
    keys("Return")
    wait(lambda s: not s.get("nativePreviewOpen"))
    assert fixture["settings_posts"] == [{"stream_display_mode": "desktop_display"}, {"stream_display_mode": "headless_stream"}]


def profile_sync_navigation(wait, keys, state, fixtures, save_capture, window):
    fixture = fixtures["a"]
    assert state()["fontScale"] == 1.3, "partial appearance record did not load"
    def host(s=None):
        return (state() if s is None else s).get("playSetup", {}).get("hostDefaults", {})
    def status(s=None):
        return host(s).get("status", {})
    def focus_action(action):
        order = ["match", "send", "use", "clear", "reset"]
        target = order.index(action)
        wait(lambda s: status(s).get("phase") == "ready" and not status(s).get("busy"))
        # A completed refresh restores the remembered control asynchronously.
        # Observe each move instead of sending a batch from a transient Back.
        for _ in range(20):
            focus = state().get("focus", "")
            if focus == "host-profile-" + action:
                break
            if focus.startswith("host-profile-"):
                current = order.index(focus.removeprefix("host-profile-"))
                direction = "Down" if current < target else "Up"
            elif focus.startswith("host-defaults-mode-") or focus == "host-edit-defaults":
                direction = "Down"
            else:
                assert focus in ("host-defaults-back", "host-defaults-refresh",
                                 "host-sync-off", "host-sync-on", "host-resume-timeout"), focus
                direction = "Up"
            keys(direction)
            wait(lambda s: s.get("focus") != focus)
        wait(lambda s: s.get("focus") == "host-profile-"+action and s.get("focusVisible"))
    def refresh(expected_display):
        p = host()["controls"]["refresh"]
        command("xdotool", "mousemove", str(p["x"]), str(p["y"]), "click", "1")
        wait(lambda s: status(s).get("phase") == "ready" and
             status(s).get("settings", {}).get("desiredDisplay") == expected_display and
             s.get("focus") == "host-defaults-back")
    # Hold the automatic list refresh to reproduce opening details before Play
    # is enabled. Its completion must preserve Back focus, so the route must
    # explicitly choose the now-ready Play action before sending Return.
    fixture["entered"].clear()
    fixture["release"].clear()
    try:
        wait(lambda s: s.get("busy") and s.get("automatic") and fixture["entered"].is_set())
        keys("Return")
        wait(lambda s: s.get("detailOpen") and s.get("focus") == "game-detail-back"
             and not s.get("launchEnabled"))
    finally:
        fixture["release"].set()
    wait(lambda s: s.get("detailOpen") and not s.get("busy") and s.get("launchEnabled")
         and s.get("focus") == "game-detail-back")
    activate_game_review(wait, keys)
    wait(lambda s: s.get("nativePreviewOpen") and s.get("focus") == "native-preview-action")
    # Keep an explicit game bitrate while importing the other device defaults.
    keys("Down", "Down", "Down", "Return", "Down", "Down", "Return")
    wait(lambda s: s["playSetup"]["configuration"]["bitrateKbps"] == 40000 and not s["playSetup"]["choicesOpen"])
    keys("Left")
    wait(lambda s: s.get("focus") == "play-setup-plan-summary")
    keys("Up")
    wait(lambda s: s.get("focus") == "play-setup-every-game")
    keys("Return")
    wait(lambda s: host(s).get("opened") and status(s).get("phase") == "ready")
    assert not fixture["settings_posts"] and status()["profileState"] == "Different from Nova"
    focus_action("use")
    save_capture("profile-use-scope-1280.png")
    keys("Return")
    wait(lambda s: status(s).get("novaDisplay") == "1920x1080x30" and status(s).get("phase") == "ready")
    assert not fixture["settings_posts"] and not state()["playSetup"]["playEnabled"]
    assert state()["playSetup"]["configuration"]["bitrateKbps"] == 40000
    save_capture("profile-used-1280.png")
    focus_action("clear"); keys("Return")
    wait(lambda s: status(s).get("copy", "").startswith("Cleared this paired device") and status(s).get("phase") == "ready")
    assert len(fixture["settings_posts"]) == 1 and status()["novaDisplay"] == "1920x1080x30"
    assert status()["profileState"] == "No Polaris profile"
    focus_action("send"); keys("Return")
    wait(lambda s: status(s).get("copy", "").startswith("Saved Nova's defaults") and status(s).get("phase") == "ready")
    assert fixture["settings_posts"][-1] == {"display_mode": "1920x1080x30", "target_bitrate_kbps": 30000}
    fixture["catalog"]["desired"].update(display_mode="1280x720x60", target_bitrate_kbps=20000)
    fixture["catalog"]["revision"] = "external-edit"
    keys("Return")
    wait(lambda s: "settings changed" in status(s).get("copy", ""))
    assert len(fixture["settings_posts"]) == 2
    focus_action("use"); keys("Return")
    wait(lambda s: status(s).get("novaDisplay") == "1280x720x60" and status(s).get("phase") == "ready")
    fixture["catalog"]["desired"]["display_mode"] = "1920x1080x59.94"
    fixture["catalog"]["revision"] = "unsupported-profile"
    refresh("1920x1080x59.94")
    command("xdotool", "windowsize", "--sync", window, "960", "600")
    focus_action("use")
    assert not next(a["enabled"] for a in host()["profileActions"] if a["id"] == "use")
    keys("Return")
    assert status()["novaDisplay"] == "1280x720x60" and len(fixture["settings_posts"]) == 2
    save_capture("profile-unsupported-large-960.png")
    keys("Left", "Down", "Down", "Down", "Down")
    wait(lambda s: s.get("focus") == "host-defaults-plan" and s.get("focusVisible"))
    save_capture("profile-comparison-large-960.png")
    keys("Right")
    wait(lambda s: s.get("focus") == "host-profile-use")
    focus_action("send")
    fixture["drop_settings"] = True
    p = next(a["center"] for a in host()["profileActions"] if a["id"] == "send")
    command("xdotool", "mousemove", str(p["x"]), str(p["y"]), "click", "1")
    wait(lambda s: status(s).get("phase") == "unconfirmed")
    wait(lambda s: s.get("focus") == "host-defaults-refresh" and s.get("focusVisible"))
    assert len(fixture["settings_posts"]) == 3 and not status()["settings"]
    save_capture("profile-unconfirmed-large-960.png")
    refresh("1280x720x60")
    assert len(fixture["settings_posts"]) == 3
    focus_action("reset"); keys("Return")
    wait(lambda s: status(s).get("novaDisplay") == "1280x800x60")
    assert len(fixture["settings_posts"]) == 3 and status()["settings"]["desiredDisplay"] == "1280x720x60"
    focus_action("use"); keys("Return")
    wait(lambda s: status(s).get("novaDisplay") == "1280x720x60" and status(s).get("phase") == "ready")
    keys("Escape")
    wait(lambda s: not host(s).get("opened") and s.get("focus") == "play-setup-back")
    save_capture("profile-review-invalidated-960.png")
    keys("Return")
    wait(lambda s: not s.get("nativePreviewOpen"))
    assert fixture["settings_posts"] == [
        {"clear_display_mode": True, "clear_target_bitrate": True},
        {"display_mode": "1920x1080x30", "target_bitrate_kbps": 30000},
        {"display_mode": "1280x720x60", "target_bitrate_kbps": 20000}]


def readability_navigation(wait, keys, state, save_capture, window):
    def clean(name):
        try:
            wait(lambda s: "textIssues" in s and not s["textIssues"])
        finally:
            save_capture(name + ".png")
    for width, height in ((1280, 800), (960, 600)):
        command("xdotool", "windowsize", "--sync", window, str(width), str(height))
        suffix = "-mono-large-" + str(width)
        clean("library" + suffix)
        keys("Return")
        focus_game_play(wait, keys)
        clean("details" + suffix)
        keys("Right", "Right")
        wait(lambda s: s.get("focus") == "game-detail-shortcut" and s.get("focusVisible"))
        keys("Return")
        wait(lambda s: s.get("shortcutOpen"))
        clean("steam-shortcut" + suffix)
        keys("Escape")
        wait(lambda s: not s.get("shortcutOpen") and s.get("focus") == "game-detail-shortcut")
        keys("Left", "Left", "Return")
        wait(lambda s: s.get("nativePreviewOpen"))
        clean("play-setup" + suffix)
        keys("Down", "Down", "Down", "Down", "Down", "Down", "Return")
        wait(lambda s: s.get("playSetup", {}).get("choicesOpen"))
        clean("codec-picker" + suffix)
        keys("Escape")
        wait(lambda s: not s.get("playSetup", {}).get("choicesOpen"))
        keys("Escape")
        wait(lambda s: not s.get("nativePreviewOpen") and s.get("focus") == "game-detail-play")
        keys("Escape")
        wait(lambda s: not s.get("detailOpen"))
        point = state()["settingsCenter"]
        command("xdotool", "mousemove", str(point["x"]), str(point["y"]), "click", "1")
        wait(lambda s: s.get("settingsHub", {}).get("opened"))
        clean("settings" + suffix)
        keys("Right")
        for index, key in enumerate(state()["settingsHub"]["keys"]):
            wait(lambda s: s.get("focus") == "settings-row-" + key and s.get("focusVisible"))
            clean("settings-" + key + suffix)
            if index + 1 < len(state()["settingsHub"]["keys"]):
                keys("Down")
        keys("Escape")
        wait(lambda s: not s.get("settingsHub", {}).get("opened"))
        keys("Down")
        wait(lambda s: s.get("focus", "").startswith("game-"))


def background_sync_navigation(wait, keys, state, fixtures, save_capture, window):
    fixture = fixtures["a"]
    def sync(s=None):
        return (state() if s is None else s).get("polarisSync", {})
    def status(s=None):
        return sync(s).get("status", {})
    wait(lambda s: s.get("syncNeedsReview") and status(s).get("keepInStep") == "review")
    assert not sync()["opened"] and not fixture["settings_posts"], "existing profile was overwritten"
    command("xdotool", "windowsize", "--sync", window, "960", "600")
    wait(lambda s: s.get("width") == 960 and s.get("height") == 600)
    for target in ("library-filter-all", "library-search"):
        keys("Up")
        wait(lambda s: s.get("focus") == target and s.get("focusVisible"))
    # Review Sync is intentionally disabled during a library read. Wait for
    # that read before navigating to and activating it.
    wait(lambda s: not s.get("busy") and s.get("syncNeedsReview"))
    keys("Up")
    wait(lambda s: s.get("focus") == "library-sync-review" and s.get("focusVisible"))
    save_capture("background-sync-review-large-960.png")
    keys("Return")
    wait(lambda s: sync(s).get("opened") and status(s).get("phase") == "ready")
    labels = {action["id"]: action["label"] for action in status()["profileActions"]}
    assert labels["match"] == "Use Nova & Sync" and labels["use"] == "Use Polaris & Sync"
    # Controller focus must scroll the chosen action into view at large text size.
    order = ["match", "send", "use", "clear", "reset"]
    for _ in range(20):
        focus = state().get("focus", "")
        if focus == "host-profile-use":
            break
        if focus.startswith("host-profile-"):
            direction = "Down" if order.index(focus.removeprefix("host-profile-")) < 2 else "Up"
        elif focus.startswith("host-defaults-mode-") or focus == "host-edit-defaults":
            direction = "Down"
        else:
            direction = "Up"
        keys(direction)
        wait(lambda s: s.get("focus") != focus)
    wait(lambda s: s.get("focus") == "host-profile-use" and s.get("focusVisible"))
    save_capture("background-sync-choose-large-960.png")
    # A periodic settings read keeps focus on this action while disabling it.
    wait(lambda s: s.get("focus") == "host-profile-use" and not status(s).get("busy")
         and any(action.get("id") == "use" and action.get("enabled")
                 for action in sync(s).get("profileActions", [])))
    keys("Return")
    wait(lambda s: status(s).get("keepInStep") == "on" and status(s).get("novaDisplay") == "1920x1080x30"
         and not status(s).get("busy"))
    assert not fixture["settings_posts"], "Use Polaris unexpectedly wrote to the PC"
    keys("Escape")
    wait(lambda s: not sync(s).get("opened") and not s.get("syncNeedsReview") and s.get("focusVisible"))
    save_capture("background-sync-resolved-large-960.png")


def keep_in_step_navigation(wait, keys, state, fixtures, save_capture, window):
    fixture = fixtures["a"]
    def status(s=None):
        return (state() if s is None else s).get("playSetup", {}).get("hostDefaults", {}).get("status", {})
    open_game_review(wait, keys)
    wait(lambda s: s.get("nativePreviewOpen") and s.get("focus") == "native-preview-action")
    keys("Down", "Down", "Down", "Return", "Down", "Down", "Return")
    wait(lambda s: s["playSetup"]["configuration"]["bitrateKbps"] == 40000 and not s["playSetup"]["choicesOpen"])
    keys("Left")
    wait(lambda s: s.get("focus") == "play-setup-plan-summary")
    keys("Up")
    wait(lambda s: s.get("focus") == "play-setup-every-game")
    keys("Return")
    wait(lambda s: status(s).get("phase") == "ready")
    time.sleep(3.2)
    assert status()["keepInStep"] == "off" and not fixture["settings_posts"]
    keys("Up", *(["Down"] * 9), "Right")
    wait(lambda s: s.get("focus") == "host-sync-on" and s.get("focusVisible"))
    save_capture("keep-in-step-off-1280.png")
    keys("Return")
    wait(lambda s: status(s).get("keepInStep") == "on" and len(fixture["settings_posts"]) == 1 and not status(s).get("busy"))
    assert fixture["settings_posts"] == [{"display_mode": "1280x800x60", "target_bitrate_kbps": 20000}]
    assert state()["playSetup"]["configuration"]["bitrateKbps"] == 40000 and not state()["playSetup"]["playEnabled"]
    # Polling and a subsequent automatic save must not steal comparison focus.
    keys("Left", "Left")
    wait(lambda s: s.get("focus") == "host-defaults-plan")
    fixture["catalog"]["desired"]["target_bitrate_kbps"] = 30000
    fixture["catalog"]["revision"] = "changed-after-enable"
    sync_completed = wait(lambda s: len(fixture["settings_posts"]) == 2 and not status(s).get("busy"), timeout=9)
    assert fixture["settings_post_times"][1] - fixture["settings_post_times"][0] >= 5
    sync_observed = None
    assert (focus_observed := state())["focus"] == "host-defaults-plan" and (sync_observed := status())["keepInStep"] == "on", (
        "Keep in step diagnostic (JSON prefix, max 2048 chars): " + json.dumps({
            "waitFocus": {k: sync_completed.get(k) for k in ("focus", "focusVisible", "windowActive")},
            "waitStatus": {k: sync_completed.get("playSetup", {}).get("hostDefaults", {}).get("status", {}).get(k)
                           for k in ("phase", "busy", "automaticCheck", "keepInStep")},
            "focusOperand": {k: focus_observed.get(k) for k in ("focus", "focusVisible", "windowActive")},
            "statusEvaluated": sync_observed is not None,
            "statusOperand": {k: sync_observed.get(k) for k in ("phase", "busy", "automaticCheck", "keepInStep")}
                             if sync_observed is not None else None,
            "postsAtFailure": fixture["settings_posts"][:2],
            "postTimesAtFailure": fixture["settings_post_times"][:2],
        }, separators=(",", ":"))[:2048]
    )
    command("xdotool", "windowsize", "--sync", window, "960", "600")
    keys("Right", "Right")
    wait(lambda s: s.get("focus") == "host-sync-on" and s.get("focusVisible"))
    save_capture("keep-in-step-on-large-960.png")
    fixture["catalog"]["desired"]["target_bitrate_kbps"] = 30000
    fixture["catalog"]["revision"] = "before-lost-reply"
    fixture["drop_settings"] = True
    wait(lambda s: status(s).get("phase") == "unconfirmed", timeout=9)
    wait(lambda s: s.get("focus") == "host-defaults-refresh" and s.get("focusVisible"))
    assert status()["keepInStep"] == "paused" and len(fixture["settings_posts"]) == 3
    save_capture("keep-in-step-paused-large-960.png")
    fixture["catalog"]["desired"]["target_bitrate_kbps"] = 30000
    fixture["catalog"]["revision"] = "after-lost-reply"
    keys("Return")
    wait(lambda s: status(s).get("phase") == "ready" and status(s).get("keepInStep") == "paused")
    keys("Up", *(["Down"] * 9), "Right")
    wait(lambda s: s.get("focus") == "host-sync-on" and s.get("focusVisible"))
    save_capture("keep-in-step-resume-large-960.png")
    time.sleep(3.2)
    assert len(fixture["settings_posts"]) == 3, "read-back replayed uncertain automatic save"
    keys("Escape")
    wait(lambda s: s.get("focus") == "play-setup-back")
    keys("Return")
    wait(lambda s: not s.get("nativePreviewOpen"))


def setup_parity_navigation(wait, keys, state, fixtures, save_capture, window):
    def review(during_refresh=False):
        fixture = fixtures["a"]
        if during_refresh:
            fixture["entered"].clear()
            fixture["release"].clear()
        try:
            if during_refresh:
                wait(lambda s: s.get("busy") and s.get("automatic") and fixture["entered"].is_set())
            keys("Return")
            opened = wait(lambda s: s.get("detailOpen") and s.get("focus") in ("game-detail-play", "game-detail-back"))
            if during_refresh:
                assert opened["busy"] and not opened["launchEnabled"] and opened["focus"] == "game-detail-back"
        finally:
            if during_refresh:
                fixture["release"].set()
        ready = wait(lambda s: s.get("detailOpen") and not s.get("busy") and s.get("launchEnabled"))
        # An in-flight refresh disables Play when details open. Completing it
        # must preserve the player's Back focus; navigate explicitly to Play.
        if during_refresh:
            assert ready["focus"] == "game-detail-back", "background refresh stole details focus"
        if ready["focus"] == "game-detail-back":
            keys("Right")
        wait(lambda s: s.get("focus") == "game-detail-play")
        keys("Return")
        wait(lambda s: s.get("nativePreviewOpen") and s.get("focus") == "native-preview-action")
    def setup():
        return state()["playSetup"]
    def values(**expected):
        return wait(lambda s: not s.get("playSetup", {}).get("choicesOpen") and
                    all(s["playSetup"]["configuration"].get(k) == v for k, v in expected.items()))
    def picker_reset(downs):
        keys("Return")
        for _ in range(16):
            if state().get("focus") == "play-setup-choice-reset": break
            keys("Down")
            time.sleep(.05)
        wait(lambda s: s.get("focus") == "play-setup-choice-reset" and s.get("focusVisible"))
        save_capture("setup-reset-choice-large.png")
        keys("Return")
    review(during_refresh=True)
    assert setup()["destination"] == {"id": "room-a", "name": "Arcade", "space": True}
    assert "in Arcade on Living Room PC" in setup()["readPlan"]["intro"] and setup()["audio"]["channels"] == 2
    assert not any(setup()["overrides"].values())
    save_capture("setup-space-defaults-1280.png")
    keys("Down", "Return", "Down", "Down", "Return")
    values(width=1920, height=1080)
    assert setup()["overrides"]["resolution"] and not setup()["overrides"]["fps"], "resolution silently overrode FPS"
    keys("Down", "Return", "Up", "Return")
    values(fps=30)
    keys("Down", "Return", "Down", "Return")
    values(bitrateKbps=30000)
    keys("Down", "Return", "Down", "Down", "Return")
    values(faceButtonLayout="positions")
    save_capture("setup-space-custom-1280.png")
    picker_reset(1)
    values(faceButtonLayout="default", width=1920, height=1080, fps=30, bitrateKbps=30000)
    assert not setup()["overrides"]["faceButtonLayout"] and setup()["overrides"]["fps"]
    keys("Return", "Down", "Down", "Return")
    values(faceButtonLayout="positions")
    keys("Up", "Up")
    wait(lambda s: s.get("focus") == "play-setup-rate")
    picker_reset(2)
    values(fps=60, width=1920, height=1080, bitrateKbps=30000, faceButtonLayout="positions")
    assert not setup()["overrides"]["fps"] and setup()["overrides"]["resolution"]
    command("xdotool", "windowsize", window, "960", "600")
    keys("Up", "Return", "Down", "Down", "Down")
    wait(lambda s: s.get("focus") == "play-setup-choice-reset" and s.get("focusVisible"))
    point = setup()["controls"]["resetChoice"]
    command("xdotool", "mousemove", "--window", window, str(point["x"]), str(point["y"]), "click", "1")
    values(width=1280, height=800, fps=60, bitrateKbps=30000, faceButtonLayout="positions")
    assert not setup()["overrides"]["resolution"] and setup()["overrides"]["bitrateKbps"]
    keys("Left")
    wait(lambda s: s.get("focus") == "play-setup-plan-summary")
    keys("Return")
    wait(lambda s: s.get("focus") == "play-setup-plan")
    keys(*(["Down"] * 8))
    wait(lambda s: s["playSetup"]["readPlan"]["scroll"] > 0)
    save_capture("setup-plan-scroll-large-960.png")
    keys("Right")
    wait(lambda s: s.get("focus") == "play-setup-resolution")
    save_capture("setup-space-large-960.png")
    keys("Escape")
    wait(lambda s: s.get("nativePreviewOpen") and s.get("focus") == "play-setup-plan-summary")
    keys("Escape")
    wait(lambda s: not s.get("nativePreviewOpen") and s.get("detailOpen"))
    keys("Escape")
    wait(lambda s: not s.get("detailOpen") and s.get("focus") == "space.room-a.7")
    keys("Up", "Up", "Up", "Left", "Return")
    wait(lambda s: s.get("destination", {}).get("opened") and not s.get("busy") and s.get("focus") == "destination-choice-room-a")
    keys("Up", "Return")
    wait(lambda s: not s.get("busy") and not s.get("destination", {}).get("opened") and s.get("destinationName") == "Desktop")
    keys("Down")
    wait(lambda s: s.get("focus") == "game-7")
    review()
    assert setup()["destination"] == {"id": "desktop", "name": "Desktop", "space": False}
    assert not setup()["custom"] and setup()["configuration"]["bitrateKbps"] == 20000, "Space settings crossed into Desktop game"
    keys("Down", "Down", "Return", "Up", "Return")
    values(fps=30)
    keys("Down", "Return", "Down", "Down", "Return")
    values(bitrateKbps=40000)
    picker_reset(1)
    values(fps=30, bitrateKbps=20000)
    assert setup()["overrides"]["fps"] and not setup()["overrides"]["bitrateKbps"]
    save_capture("setup-desktop-large-960.png")
    keys("Escape")
    wait(lambda s: not s.get("nativePreviewOpen"))
    assert fixtures["a"]["selections"] == [{"space_id": "desktop", "previous_space_id": "room-a"}], "setup sent a host mutation"


def spaces_snapshot(fixture):
    return {"schema": 1, "status": True, "enabled": True,
            "available": bool(fixture["selected_destination"]), "can_switch": fixture.get("can_switch", True) and bool(fixture["selected_destination"]),
            "selected_space_id": fixture["selected_destination"], "desktop_allowed": fixture["desktop_allowed"],
            "unavailable_reason": None if fixture["selected_destination"] else fixture.get("unavailable_reason", "no_space_assigned"),
            "spaces": [dict(row, selected=row["id"] == fixture["selected_destination"]) for row in fixture["spaces"]]}


def spaces_navigation(wait, keys, state, fixtures, save_capture, window):
    a = fixtures["a"]
    def opened():
        return wait(lambda s: s.get("destination", {}).get("opened") and not s.get("busy"))
    def open_from_library():
        keys("Up", "Up", "Up", "Left", "Return")
        opened()
    def refreshed():
        keys("Return")
        wait(lambda s: not s.get("busy") and s.get("destination", {}).get("known"))
    wait(lambda s: s.get("destinationName") == "Arcade" and s.get("artwork", {}).get("posterReady") and s.get("artwork", {}).get("heroReady"))
    assert all(g.startswith("space.room-a.") for g in state()["games"])
    save_capture("space-library-1280.png")
    assert any("/space-artwork/poster" in path for path in a["artwork_requests"])
    open_from_library()
    wait(lambda s: s.get("focus") == "destination-choice-room-a")
    save_capture("destination-picker-1280.png")
    keys("Down")
    wait(lambda s: s.get("focus") == "destination-choice-room-b")
    assert not a["selections"] and state()["destination"]["selectedId"] == "room-a", "focus changed the destination"
    # Keep the host request pending while exercising duplicate activation.
    # Otherwise the second key may arrive after success and reopen the picker.
    selection_release = threading.Event()
    a["selection_release"] = selection_release
    try:
        keys("Return")
        wait(lambda s: s.get("busy") and len(a["selections"]) == 1)
        keys("Return")
        assert len(a["selections"]) == 1, "pending destination switch was posted twice"
    finally:
        selection_release.set()
        del a["selection_release"]
    wait(lambda s: not s.get("busy") and not s.get("destination", {}).get("opened") and s.get("destinationName") == "Lounge")
    assert len(a["selections"]) == 1 and a["selections"][0] == {"space_id": "room-b", "previous_space_id": "room-a"}
    assert all(g.startswith("space.room-b.") for g in state()["games"]) and not state()["launchEnabled"]
    keys("Down", "Return")
    wait(lambda s: s.get("detailOpen") and s.get("focus") == "game-detail-back")
    assert not state()["launchEnabled"], "in-use Space offered Play"
    keys("Escape")
    wait(lambda s: not s.get("detailOpen") and s.get("focus") == s.get("game"))
    a["desktop_allowed"] = False
    open_from_library()
    wait(lambda s: s.get("focus") == "destination-choice-room-b")
    command("xdotool", "windowsize", window, "960", "600")
    keys("Up", "Up")
    wait(lambda s: s.get("focus") == "destination-choice-desktop" and s.get("focusVisible"))
    keys("Return")
    assert len(a["selections"]) == 1, "disabled Desktop access was bypassed"
    assert not state()["destination"]["rows"][0]["available"]
    save_capture("destination-no-desktop-large-960.png")
    # Selection reaches the host once, but its reply is deliberately lost.
    a["drop_selection"] = True
    keys("Down", "Return")
    wait(lambda s: not s.get("busy") and s.get("failed") and not s.get("destination", {}).get("known"))
    assert len(a["selections"]) == 2 and state()["games"] == [] and not state()["launchEnabled"]
    save_capture("destination-unconfirmed-large-960.png")
    keys("Down", "Down", "Down")
    wait(lambda s: s.get("focus") == "destination-refresh")
    refreshed()
    assert len(a["selections"]) == 2 and state()["destination"]["selectedId"] == "room-a", "refresh replayed an uncertain selection"
    # Pointer activation of the permitted Desktop row follows the same path.
    a["desktop_allowed"] = True
    refreshed()
    keys("Up", "Up", "Up", "Up")
    wait(lambda s: s.get("focus") == "destination-choice-desktop" and s.get("focusVisible"))
    point = state()["destination"]["choices"][0]
    command("xdotool", "mousemove", "--window", window, str(int(point["x"])), str(int(point["y"])), "click", "1")
    wait(lambda s: not s.get("busy") and not s.get("destination", {}).get("opened") and s.get("destinationName") == "Desktop")
    assert state()["games"] == ["game-7", "game-42"] and a["games_queries"][-1].get("environment") == ["desktop"]
    assert state()["query"] == "" and state()["filter"] == "all"
    save_capture("desktop-library-large-960.png")
    # The host changed since the chooser opened. Fresh preflight must refuse
    # this stale previous_space_id without posting or falling back to Desktop.
    keys("Return")
    opened()
    wait(lambda s: s.get("focus") == "destination-choice-desktop")
    a["selected_destination"] = "room-b"
    before = len(a["selections"])
    keys("Down", "Return")
    wait(lambda s: not s.get("busy") and s.get("failed"))
    assert len(a["selections"]) == before and state()["games"] == []
    keys("Down", "Down", "Down")
    wait(lambda s: s.get("focus") == "destination-refresh")
    refreshed()
    assert state()["destination"]["selectedId"] == "room-b"
    # Duplicate authority fields and unavailable routes cannot authorize the
    # old library. An explicit fresh read recovers without another POST.
    a["spaces_body"] = '{"schema":1,"status":true,"enabled":true,"enabled":false}'
    keys("Return")
    wait(lambda s: not s.get("busy") and s.get("failed") and not s.get("destination", {}).get("known"))
    assert state()["games"] == [] and len(a["selections"]) == before
    del a["spaces_body"]
    a["spaces"] = []
    a["selected_destination"] = ""
    a["desktop_allowed"] = False
    refreshed()
    assert state()["games"] == ["game-7", "game-42"] and state()["launchEnabled"]
    assert state()["destinationName"] == "Desktop" and "normal PC permissions" in state()["destination"]["caption"]
    assert len(a["selections"]) == before, "ordinary Desktop issued a Space selection"
    assert a["games_queries"][-1].get("environment") == ["desktop"]
    save_capture("desktop-without-spaces-large-960.png")
    # Ordinary Desktop still obeys its own permission response.
    a["games_status"] = 403
    keys("Return")
    wait(lambda s: not s.get("busy") and s.get("failed"))
    assert state()["games"] == [] and not state()["launchEnabled"]
    a["games_status"] = 200
    refreshed()
    assert state()["games"] == ["game-7", "game-42"] and state()["launchEnabled"]
    # A transient Spaces failure cannot be interpreted as an unassigned device.
    a["unavailable_reason"] = "reconfiguring"
    queried = len(a["games_queries"])
    refreshed()
    assert state()["games"] == [] and not state()["launchEnabled"] and len(a["games_queries"]) == queried
    del a["unavailable_reason"]
    refreshed()
    assert state()["destinationName"] == "Desktop" and state()["games"] == ["game-7", "game-42"]
    keys("Escape")
    wait(lambda s: not s.get("destination", {}).get("opened") and s.get("focus") == "library-destination")
    save_capture("desktop-default-library-large-960.png")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("binary", type=Path)
    parser.add_argument("--capture-dir", type=Path)
    parser.add_argument("--automatic", action="store_true")
    parser.add_argument("--experience", action="store_true")
    parser.add_argument("--filters", action="store_true")
    parser.add_argument("--stage", action="store_true")
    parser.add_argument("--play-setup", action="store_true")
    parser.add_argument("--artwork", action="store_true")
    parser.add_argument("--polish", action="store_true")
    parser.add_argument("--spaces", action="store_true")
    parser.add_argument("--setup-parity", action="store_true")
    parser.add_argument("--host-scope", action="store_true")
    parser.add_argument("--profile-sync", action="store_true")
    parser.add_argument("--keep-in-step", action="store_true")
    parser.add_argument("--background-sync", action="store_true")
    parser.add_argument("--readability", action="store_true")
    parser.add_argument("--launch-modes", action="store_true")
    parser.add_argument("--stream-plan", action="store_true")
    parser.add_argument("--pyrowave-build", choices=("on", "off"), default="off", help="PyroWave build option for the stream plan test")
    parser.add_argument("--audio-settings", action="store_true")
    parser.add_argument("--appearance", action="store_true")
    parser.add_argument("--host-power", action="store_true")
    parser.add_argument("--paging", action="store_true")
    parser.add_argument("--wake-pc", action="store_true")
    parser.add_argument("--steam-app", action="store_true")
    parser.add_argument("--handoff-limits", action="store_true")
    args = parser.parse_args()
    # Label the route by the flags actually given, before the aliases below widen them.
    timing = RouteTimings("+".join(mode for mode in ROUTE_MODES if getattr(args, mode)) or "default")
    observed_exit = timing.route in OBSERVED_EXIT_ROUTES
    args.host_power = args.host_power or args.wake_pc or args.steam_app or args.handoff_limits
    args.host_scope = args.host_scope or args.profile_sync or args.keep_in_step or args.background_sync
    # Keep a Python stack in CTest output if this route crashes; container cores
    # can be lost when the runner removes the finished job.
    if args.host_scope:
        faulthandler.enable(all_threads=True)
    args.spaces = args.spaces or args.setup_parity or args.host_scope
    args.artwork = args.artwork or args.readability
    with tempfile.TemporaryDirectory(prefix="nova-library-navigation-") as temporary, ExitStack() as stack:
        root = Path(temporary)
        for name in ("client", "a", "b"):
            command("openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "1",
                    "-subj", f"/CN=Nova {name} fixture", "-out", str(root/f"{name}.crt"),
                    "-keyout", str(root/f"{name}.key"))
        client = (root/"client.crt").read_text()
        client_der = ssl.PEM_cert_to_DER_cert(client)
        violations = []
        fixtures = {}

        class Host(BaseHTTPRequestHandler):
            def log_message(self, *_):
                pass

            def do_GET(self):
                fixture = self.server.fixture
                path = urlsplit(self.path).path
                secure = isinstance(self.connection, ssl.SSLSocket)
                if path == "/polaris/v1/session/status":
                    fixture.setdefault("session_requests", []).append((secure, path))
                elif path != "/appasset" and not path.endswith("/cover") and "/artwork/" not in path:
                    fixture["requests"].append((secure, path))
                status = 200
                body = ""
                if secure and self.connection.getpeercert(binary_form=True) != client_der:
                    violations.append("unexpected client certificate")
                if not secure and path == "/serverinfo":
                    body = f'<root status_code="200"><HttpsPort>{fixture["tls_port"]}</HttpsPort></root>'
                elif secure and path == "/polaris/v1/capabilities":
                    status = 403 if fixture["denied"] else 503 if fixture.get("unavailable") else 200 if "metadata" in fixture else 404
                    if status == 200:
                        response = {"server": "polaris", "features": {"game_library": True, "client_settings_v1": "catalog" in fixture}}
                        if "spaces" in fixture:
                            response["features"]["spaces_v1"] = True
                        if "power" in fixture:
                            response["features"]["host_sleep_v1"] = True
                            response["host_power"] = fixture["power"]
                        if "capture" in fixture:
                            response["capture"] = fixture["capture"]
                        body = json.dumps(response)
                elif secure and path == "/polaris/v1/spaces" and "spaces" in fixture:
                    status = fixture.get("spaces_status", 200)
                    body = fixture.get("spaces_body", json.dumps(spaces_snapshot(fixture)))
                elif secure and path == "/polaris/v1/spaces/library" and "spaces" in fixture:
                    fixture["entered"].set()
                    if not fixture["release"].wait(5):
                        violations.append("Space library fixture release timed out")
                    sid = parse_qs(urlsplit(self.path).query).get("space_id", [""])[0]
                    if sid != fixture["selected_destination"]:
                        violations.append("library requested for the wrong Space")
                    body = json.dumps({"schema": 1, "status": True, "space_id": sid, "library_available": True,
                        "games": fixture["space_libraries"].get(sid, []), "total": len(fixture["space_libraries"].get(sid, []))})
                elif args.spaces and secure and "/space-artwork/" in path:
                    fixture["artwork_requests"].append(self.path)
                    game_id, kind = path.split("/")[4], path.split("/")[-1]
                    if not game_id.startswith("space." + fixture["selected_destination"] + "."):
                        status = 403
                    elif kind in ("poster", "hero", "logo", "icon"):
                        body = artwork_png(kind, "game-7", "one")
                    else:
                        violations.append("invalid Space artwork route")
                        status = 405
                elif secure and path == "/polaris/v1/spaces" and not args.spaces:
                    status = 404  # Optional desktop permission discovery on legacy hosts.
                elif secure and path == "/polaris/v1/host/power" and "power" in fixture:
                    body = json.dumps(fixture["power"])
                elif secure and path == "/polaris/v1/client-settings" and "catalog" in fixture:
                    status = fixture.get("catalog_status", 200)
                    body = json.dumps(fixture["catalog"])
                elif args.handoff_limits and secure and path == "/polaris/v1/session/status":
                    body = json.dumps({"state": "idle", "streaming_active": False})
                elif args.host_scope and secure and path == "/polaris/v1/session/status":
                    body = json.dumps({"state": "idle" if fixture["host_idle"] else "streaming", "streaming_active": not fixture["host_idle"],
                                       "game_uuid": "" if fixture["host_idle"] else "fixture-active"})
                elif secure and path == "/polaris/v1/session/status":
                    body = json.dumps({"state": "idle", "streaming_active": False, "shutdown_requested": False,
                        "game_id": 0, "game_uuid": "", "session_token": "", "owned_by_client": False, "client_role": "none",
                        "controls": {"stop_allowed": False, "shutdown_in_progress": False}})
                elif secure and path == "/polaris/v1/games" and "metadata" in fixture:
                    fixture["entered"].set()
                    if not fixture["release"].wait(5):
                        violations.append("Polaris fixture release timed out")
                    if "spaces" in fixture:
                        query = parse_qs(urlsplit(self.path).query)
                        fixture["games_queries"].append(query)
                        ordinary = not fixture["selected_destination"] and not fixture["spaces"] and fixture.get("unavailable_reason", "no_space_assigned") == "no_space_assigned"
                        if fixture.get("spaces_status", 200) != 404 and ((fixture["selected_destination"] != "desktop" and not ordinary) or query.get("environment") != ["desktop"]):
                            violations.append("desktop library read without matching selection")
                    status = fixture.get("games_status", 200)
                    body = json.dumps({"games": fixture["metadata"], "total": len(fixture["metadata"])})
                elif (args.artwork or args.polish or args.spaces) and secure and path.startswith("/polaris/v1/games/") and "/artwork/" in path:
                    fixture["artwork_requests"].append(self.path)
                    game_id, kind = path.split("/")[4], path.split("/")[-1]
                    game = next((g for g in fixture.get("metadata", []) if g["id"] == game_id), None)
                    if game_id == "game-103":
                        status = 403
                    elif game and kind in ("poster", "hero", "logo", "icon"):
                        if args.polish and game_id == "game-42" and kind == "logo":
                            fixture["logo_release"].wait(6)
                        body = artwork_png(kind, game_id, game["artwork"]["revision"])
                    else:
                        status = 404
                elif secure and path.startswith("/polaris/v1/games/game-") and path.endswith("/cover"):
                    status = 404
                elif secure and path == "/serverinfo":
                    body = f'<root status_code="200"><uniqueid>{fixture["id"]}</uniqueid><PairStatus>1</PairStatus></root>'
                elif secure and path == "/appasset":
                    status = 404
                elif secure and path == "/applist":
                    fixture["entered"].set()
                    if not fixture["release"].wait(5):
                        violations.append("fixture release timed out")
                    body = '<root status_code="200">' + ''.join(
                        f'<App><ID>{app_id}</ID><AppTitle>{escape(title)}</AppTitle></App>'
                        for app_id, title in fixture["games"]) + '</root>'
                else:
                    status = 405
                    violations.append(f"unexpected request: {path}")
                data = body if isinstance(body, bytes) else body.encode()
                self.send_response(status)
                self.send_header("Content-Length", str(len(data)))
                self.end_headers()
                self.wfile.write(data)

            def do_POST(self):
                fixture = self.server.fixture
                assert isinstance(self.connection, ssl.SSLSocket) and self.connection.getpeercert(binary_form=True) == client_der
                if args.host_scope and self.path == "/polaris/v1/client-settings":
                    data = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
                    mode_write = set(data) == {"stream_display_mode"} and data["stream_display_mode"] in ("headless_stream", "desktop_display")
                    profile_write = (args.profile_sync or args.keep_in_step or args.background_sync) and (data == {"clear_display_mode": True, "clear_target_bitrate": True} or
                        (set(data) == {"display_mode", "target_bitrate_kbps"} and data["display_mode"] in ("1280x720x60", "1920x1080x30", "1280x800x60") and data["target_bitrate_kbps"] in (20000, 30000)))
                    if not fixture["host_idle"] or not (mode_write or profile_write):
                        violations.append("unexpected host settings mutation")
                    fixture["settings_posts"].append(data)
                    fixture["settings_post_times"].append(time.monotonic())
                    if mode_write:
                        fixture["catalog"]["desired"]["stream_display_mode"] = data["stream_display_mode"]
                    elif data.get("clear_display_mode"):
                        for scope in ("desired", "effective"):
                            fixture["catalog"][scope].update(display_mode="", target_bitrate_kbps=0)
                    else:
                        fixture["catalog"]["desired"].update(data)
                    fixture["catalog"]["revision"] = str(10 + len(fixture["settings_posts"]))
                    fixture["catalog"]["relaunch_required"] = fixture["catalog"]["desired"] != fixture["catalog"]["effective"]
                    if fixture.pop("drop_settings", False):
                        self.connection.shutdown(socket.SHUT_RDWR)
                        self.connection.close()
                        return
                    reply = json.dumps({"status": True, "client_settings": fixture["catalog"]}).encode()
                    self.send_response(200)
                    self.send_header("Content-Length", str(len(reply)))
                    self.end_headers()
                    self.wfile.write(reply)
                    return
                if args.spaces and self.path == "/polaris/v1/spaces/select":
                    data = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
                    fixture["selections"].append(data)
                    selection_release = fixture.get("selection_release")
                    if selection_release is not None and not selection_release.wait(timeout=3):
                        violations.append("destination selection fixture was not released")
                    permitted = [s["id"] for s in fixture["spaces"] if s["state"] != "unavailable"] + (["desktop"] if fixture["desktop_allowed"] else [])
                    accepted = data.get("previous_space_id") == fixture["selected_destination"] and data.get("space_id") in permitted and fixture.get("can_switch", True)
                    if accepted:
                        fixture["selected_destination"] = data["space_id"]
                    if fixture.pop("drop_selection", False):
                        self.connection.shutdown(socket.SHUT_RDWR)
                        self.connection.close()
                        return
                    reply = json.dumps(spaces_snapshot(fixture) if accepted else {"status": False, "code": "selection_changed"}).encode()
                    self.send_response(200 if accepted else 409)
                    self.send_header("Content-Length", str(len(reply)))
                    self.end_headers()
                    self.wfile.write(reply)
                    return
                assert args.host_power and self.path == "/polaris/v1/host/sleep" and fixture["power"]["sleep_permitted"]
                data = self.rfile.read(int(self.headers["Content-Length"]))
                fixture["sleeps"].append(data)
                fixture["power"].update(last_sleep_at=2, last_sleep_outcome="failed", last_sleep_message="Sleep was blocked by a running task.")
                reply = b'{"status":true}'
                self.send_response(200)
                self.send_header("Content-Length", str(len(reply)))
                self.end_headers()
                self.wfile.write(reply)

        hosts = []
        for host_id, name in (("a", "Living Room PC"), ("b", "Studio PC")):
            fixture = {"id": host_id, "games": [(7, f"Moonlit Harbor {host_id}"), (42, f"Orbit & Beyond {host_id}")],
                       "requests": [], "artwork_requests": [], "denied": False, "entered": threading.Event(), "release": threading.Event()}
            if args.host_power and host_id == "a":
                fixture["sleeps"] = []
                fixture["power"] = {"sleep_supported": True, "sleep_enabled": True, "sleep_permitted": True, "last_sleep_at": 1}
                fixture["metadata"] = [{"id": f"game-{app_id}", "app_id": app_id, "name": title, "source": "steam", "installed": True}
                    for app_id, title in fixture["games"]]
            if args.launch_modes and host_id == "a":
                fixture["catalog"] = {"version": 1, "desired": {"stream_display_mode": "desktop_display"},
                    "effective": {"stream_display_mode": "desktop_display"}, "capabilities": {"modes": [
                        {"value": mode, "available": mode not in ("host_virtual_display", "desktop_takeover", "windowed_stream"), "session_overridable": mode != "gamescope_stream"}
                        for mode in ("headless_stream", "desktop_display", "headless_dongle", "host_virtual_display", "desktop_takeover", "windowed_stream", "gamescope_stream")]}}
                fixture["metadata"] = [{"id": f"game-{app_id}", "app_id": app_id, "name": title, "source": "steam", "installed": True,
                    "launch_mode": {"allowed_modes": [mode["value"] for mode in fixture["catalog"]["capabilities"]["modes"]]}}
                    for app_id, title in fixture["games"]]
            if args.host_scope and host_id == "a":
                fixture.update(host_idle=True, settings_posts=[], settings_post_times=[])
                profile = {"stream_display_mode": "headless_stream", "display_mode": "1280x800x60", "target_bitrate_kbps": 20000}
                if args.profile_sync or args.keep_in_step or args.background_sync:
                    profile.update(display_mode="1920x1080x30", target_bitrate_kbps=30000)
                fixture["catalog"] = {"version": 1, "revision": "1", "desired": dict(profile), "effective": dict(profile), "relaunch_required": False,
                    "capabilities": {"display_mode_override": True, "target_bitrate_override": True, "modes": [{"value": mode, "label": label, "available": mode != "headless_dongle", "session_overridable": mode != "headless_dongle",
                        "unavailable_reason": "Connect a display adapter to use this mode." if mode == "headless_dongle" else ""}
                        for mode, label in [("headless_stream", "Private Stream"), ("desktop_display", "Mirror Desktop"), ("headless_dongle", "Headless Dongle")]]}}
            if args.stream_plan and host_id == "a":
                fixture["capture"] = {"codecs": ["h264", "hevc"], "max_fps": 120}
                fixture["metadata"] = [{"id": f"game-{app_id}", "app_id": app_id, "name": title, "source": "steam", "hdr_supported": True,
                    "display_planner": {"available": True, "recommended_id": "balanced", "choices": [
                        {"id": "balanced", "target_mode": "1920x1200x90", "reason": "Preserve aspect ratio."},
                        {"id": "unsafe", "target_mode": "1280x720x60", "safe": False},
                        {"id": "hidden", "target_mode": "1920x1080x60", "hidden": True}]}}
                    for app_id, title in fixture["games"]]
            if (args.artwork or args.polish or args.spaces) and host_id == "a":
                fixture["metadata"] = [
                    {"id": f"game-{app_id}", "app_id": app_id, "name": title, "source": "steam", "installed": True,
                     "artwork": {"version": 1, "revision": "one", "assets": {
                         kind: {"cached": True, "url": f"/polaris/v1/games/game-{app_id}/artwork/{kind}"}
                         for kind in ("poster", "hero", "logo", "icon")}}}
                    for app_id, title in [(7, "Moonlit Harbor"), (42, "Orbit & Beyond"), (103, "Missing Artwork")]]
            if args.spaces and host_id == "a":
                fixture["metadata"] = fixture["metadata"][:2]
                fixture.update(selected_destination="room-a", desktop_allowed=True, selections=[], games_queries=[])
                fixture["spaces"] = [
                    {"id": "room-a", "name": "Arcade", "state": "ready", "library_enabled": True, "can_open": True},
                    {"id": "room-b", "name": "Lounge", "state": "in_use", "library_enabled": True, "can_open": False},
                    {"id": "room-off", "name": "Workshop", "state": "unavailable", "library_enabled": True, "can_open": False}]
                fixture["space_libraries"] = {row["id"]: [
                    {"id": f'space.{row["id"]}.{target}', "app_id": 1347244801, "name": title, "source": "steam", "installed": True,
                     "space": {"id": row["id"], "name": row["name"], "target": target},
                     "artwork": {"version": 1, "revision": "one", "assets": {}}}
                    for target, title in [("big-picture-v1", "Steam Big Picture"), ("7", "Moonlit Harbor"), ("42", "Orbit & Beyond")]]
                    for row in fixture["spaces"]}
            if args.polish and host_id == "a":
                fixture["logo_release"] = threading.Event()
                fixture["metadata"] += [
                    {"id": f"game-{110+i}", "app_id": 110+i, "name": f"Southern Sky {i+1:02d}", "source": "steam", "installed": True,
                     "artwork": {"version": 1, "revision": "one", "assets": {
                         kind: {"cached": True, "url": f"/polaris/v1/games/game-{110+i}/artwork/{kind}"}
                         for kind in ("poster", "hero", "logo", "icon")}}} for i in range(13)]
                fixture["metadata"][0]["play_time"] = {"seconds": 0, "source": "steam"}
                fixture["metadata"][1].update(
                    play_time={"seconds": 30000, "source": "steam"},
                    beat_time={"main_seconds": 36000, "extras_seconds": 54000, "completionist_seconds": 72000,
                               "matched_name": "Orbit & Beyond"},
                    category="cinematic", genres=["Adventure", "Exploration"], last_launched=1718200000)
                fixture["metadata"][3]["beat_time"] = {"main_seconds": 3600, "extras_seconds": "invalid"}
                fixture["metadata"][2]["name"] = "Southern Sky — A Very Long Journey Beyond the Northern Constellations and Distant Stars"
            if (args.experience or args.stage) and host_id == "a":
                fixture["games"] += [(100+i, f"Southern Sky {i:02d}") for i in range(24)]
            if args.stage and host_id == "a":
                fixture["games"][-1] = (123, "Southern Sky — A Very Long Journey Beyond the Northern Constellations and Distant Stars")
            if args.filters and host_id == "a":
                # This is host/capture support, shared by every listed title.
                fixture["metadata"] = [
                    {"id": f"game-{app_id}", "app_id": app_id, "name": title, "source": source,
                     "platform": platform, "runtime": runtime, "category": category, "genres": genres,
                     "hdr_supported": False, "last_launched": recent, "installed": True}
                    for app_id, title, source, platform, runtime, category, genres, recent in (
                        (7, "Moonlit Harbor", "steam", "linux", "proton", "cinematic", ["Adventure", "Puzzle"], 1718190000),
                        (42, "Orbit & Beyond", "heroic", "windows", "wine", "fast_action", ["Action"], 1718200000),
                        (103, "Amber Orchard", "steam", "linux", "native", "cinematic", ["Adventure"], 1718180000),
                        (104, "Desktop", "manual", "linux", "native", "desktop", [], 0),
                        (105, "Lunar Rally", "lutris", "windows", "wine", "fast_action", ["Racing"], 0),
                        (106, "Orbit Architect", "heroic", "linux", "native", "cinematic", ["puzzle"], 1718200000),
                    )]
            fixture["release"].set()
            context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
            context.load_cert_chain(root/f"{host_id}.crt", root/f"{host_id}.key")
            context.load_verify_locations(root/"client.crt")
            context.verify_mode = ssl.CERT_REQUIRED
            http = stack.enter_context(ThreadingHTTPServer(("127.0.0.1", 0), Host))
            tls = stack.enter_context(ThreadingHTTPServer(("127.0.0.1", 0), Host))
            tls.socket = context.wrap_socket(tls.socket, server_side=True)
            fixture["tls_port"] = tls.server_port
            for server in (http, tls):
                server.fixture = fixture
                threading.Thread(target=server.serve_forever, daemon=True).start()
                stack.callback(server.shutdown)
            fixtures[host_id] = fixture
            hosts.append({"uuid": host_id, "name": name, "address": "127.0.0.1",
                          "http_port": http.server_port, "https_port": tls.server_port,
                          "server_certificate": (root/f"{host_id}.crt").read_text()})
        if args.readability:
            game = fixtures["a"]["metadata"][1]
            game["name"] = "Control Ultimate Edition — A Journey Through the Oldest House"
            game["artwork"]["assets"].pop("logo", None)
        identity = root/"identity.json"
        identity.write_text(json.dumps({"version": 1, "certificate": client,
                                       "private_key": (root/"client.key").read_text(), "hosts": hosts}))
        identity.chmod(0o600)
        before = identity.read_bytes()
        observation = root/"state.json"
        # The GUI thread atomically publishes this synthetic observation every 50 ms.
        # It needs visibility, not disk durability; keep all identity/config files in root.
        shared_memory = Path("/dev/shm")
        try:
            storage = os.statvfs(shared_memory)
            use_tmpfs = (command("stat", "-f", "-c", "%T", str(shared_memory)) == "tmpfs"
                         and not storage.f_flag & os.ST_RDONLY
                         and storage.f_bavail * storage.f_frsize >= 1024 * 1024
                         and os.access(shared_memory, os.W_OK))
        except (OSError, subprocess.SubprocessError):
            use_tmpfs = False
        if use_tmpfs:
            private = Path(stack.enter_context(tempfile.TemporaryDirectory(
                prefix="nova-library-observation-", dir=shared_memory)))
            assert private.stat().st_uid == os.getuid() and private.stat().st_mode & 0o777 == 0o700
            observation = private/"state.json"
        print("NOVA_DECK_UI_OBSERVATION_V1 " + json.dumps({
            "storage": "tmpfs" if use_tmpfs else "default-temp"}), flush=True)
        capture = root/"library.png"
        log = root/"app.log"
        env = dict(os.environ, NOVA_DECK_IDENTITY_DIR=str(root), NOVA_DECK_GAMEPAD_DEVICE="/dev/null",
                   XDG_CONFIG_HOME=str(root/"config"), QT_QPA_PLATFORM="xcb", QT_QUICK_BACKEND="software", QT_SCALE_FACTOR="1",
                   QT_SCREEN_SCALE_FACTORS="1", QT_FORCE_STDERR_LOGGING="1")
        if args.host_power and not (args.wake_pc or args.steam_app or args.handoff_limits):
            # Observe X11 event order only in this synthetic route. Preserve any existing rules.
            env["QT_LOGGING_RULES"] = env.get("QT_LOGGING_RULES", "") + "\nqt.qpa.events.debug=true"
        record = root/"moonlight-argv.txt"
        if args.handoff_limits:
            def ini_bytes(value):
                return "@ByteArray(" + value.replace("\\", "\\\\").replace("\n", "\\n") + ")"
            conf = root/"Moonlight.conf"
            lines = ["[General]", "certificate="+ini_bytes(client), "key="+ini_bytes((root/"client.key").read_text()), "[hosts]", "size=2"]
            for index, host in enumerate(hosts, 1):
                for key, value in {"uuid":host["uuid"], "hostname":host["name"], "customname":"true", "manualaddress":host["address"], "manualport":host["http_port"], "srvcert":ini_bytes(host["server_certificate"])}.items():
                    lines.append(str(index)+"\\"+key+"="+str(value))
            conf.write_text("\n".join(lines)+"\n")
            recorder = root/"moonlight-recorder"
            recorder.write_text("#!/bin/sh\nprintf '%s\\n' \"$@\" > '"+str(record)+"'\n")
            recorder.chmod(0o700)
            env.update(NOVA_DECK_MOONLIGHT_CONF=str(conf), NOVA_DECK_MOONLIGHT_BIN=str(recorder))
        if args.spaces or args.readability:
            (root/"config/Nova").mkdir(parents=True)
            (root/"config/Nova/NovaDeck.conf").write_text("[Appearance]\ntextScale=1.3\n")
        if args.readability:
            controls = root/"qtquickcontrols2.conf"
            controls.write_text("[Controls]\nStyle=Material\n[Material]\nFont\\Family=DejaVu Sans Mono\n")
            env.update(QT_QUICK_CONTROLS_CONF=str(controls), QT_QUICK_CONTROLS_STYLE="Material")
        if args.background_sync:
            # Match the durable preference created only after a new successful pairing.
            with (root/"config/Nova/NovaDeck.conf").open("a") as config:
                config.write("\n[PolarisSync]\nv1\\" + hashlib.sha256(b"a").hexdigest() + "=pending\n")
        output = stack.enter_context(log.open("w"))
        auto_args = ["--frontend-smoke-library-refresh-ms", "800"] if args.automatic or args.filters or args.stage or (args.artwork or args.polish or args.spaces) or args.launch_modes or args.stream_plan else []
        # The filter route sends hundreds of keys, each acknowledged by Qt.
        # Its old 42-second lifetime could end before the final host switch;
        # retain the independent 70-second CTest deadline and per-state waits.
        def after_exit(output_text=None):
            # After every observed app exit: the whole app log (or a captured run's output), the
            # pairing identity and any fixture violation that arrived late must all be clean.
            text = log.read_text() if output_text is None else output_text
            assert not any(error in text for error in APP_LOG_ERRORS), text
            assert identity.read_bytes() == before, "the app changed credentials by the time it exited"
            assert not violations, violations

        def during_soak():
            assert identity.read_bytes() == before, "an automatic refresh changed credentials"
            assert not violations, violations

        def quit_phase(name):
            # A fresh file and token per process; only the eight observed-exit routes use them.
            path, token = root/f"smoke-quit-{name}.json", secrets.token_hex(16)
            return path, token, smoke_quit_arguments(path, token)

        main_quit_path, main_quit_token, main_quit_args = quit_phase("main") if observed_exit else (None, None, [])
        timing.begin("main")
        app = subprocess.Popen([str(args.binary.resolve()), "--live" if args.handoff_limits else "--standalone", "--frontend-smoke-codecs", "--frontend-smoke-library-state",
                                str(observation), "--frontend-smoke-capture", str(capture),
                                "--frontend-smoke-exit-after-ms", "22000" if args.wake_pc or args.steam_app or args.handoff_limits else "90000" if args.readability else "30000" if args.background_sync else "55000" if args.keep_in_step or args.filters else "95000" if args.spaces else "65000" if args.polish else "50000" if args.host_power else "40000" if args.appearance else "30000" if args.audio_settings else "42000" if args.stage or args.play_setup or (args.artwork or args.polish or args.spaces) or args.launch_modes or args.stream_plan else "24000" if args.automatic else "14000", *auto_args, *main_quit_args],

                               env=env, stdout=output, stderr=output)
        timing.started(app)

        def state():
            return json.loads(observation.read_text()) if observation.exists() else {}

        def wait(predicate, timeout=6):
            deadline = time.monotonic()+timeout
            while time.monotonic() < deadline:
                if app.poll() is not None:
                    raise AssertionError(f"Nova exited {app.returncode}: {log.read_text()}")
                current = state()
                if predicate(current):
                    return current
                time.sleep(.03)
            raise AssertionError(f"UI did not settle: {state()}\n{log.read_text()}")

        def keys(*values):
            for value in values:
                command("xdotool", "key", "--clearmodifiers", value)
                try:
                    wait_for_ui_observations(observation, app)
                except AssertionError as error:
                    # Retain bounded closed state and app-log tail before the fixture directory is removed;
                    # the original exception, message and traceback are re-raised unchanged.
                    attach_settling_failure_note(error, state, log, app=app)
                    raise

        def save_capture(name):
            if args.capture_dir:
                if args.experience or args.filters or args.stage or args.play_setup or (args.artwork or args.polish or args.spaces) or args.launch_modes or args.stream_plan or args.audio_settings or args.appearance or args.host_power:
                    args.capture_dir.mkdir(parents=True, exist_ok=True)
                    time.sleep(.15)  # Allow the current frame to paint after the state readout.
                    command("import", "-window", window, str(args.capture_dir/name))
                    return
                previous = capture.stat().st_mtime_ns if capture.exists() else 0
                image = b""
                def completed_capture(_):
                    nonlocal image
                    if not capture.exists() or capture.stat().st_mtime_ns == previous:
                        return False
                    data = capture.read_bytes()
                    if not data.endswith(b"\x00\x00\x00\x00IEND\xaeB\x60\x82"):
                        return False
                    image = data
                    return True
                wait(completed_capture)
                args.capture_dir.mkdir(parents=True, exist_ok=True)
                (args.capture_dir/name).write_bytes(image)

        try:
            prefix = "game-" if args.host_power or args.filters or (args.artwork or args.polish or args.spaces) or args.launch_modes or args.stream_plan else "gamestream-app-"
            wait(lambda s: s.get("host") == "a" and s.get("focus") == ("space.room-a.big-picture-v1" if args.spaces else prefix+"7"))
            timing.mark("ready")
            window = command("xdotool", "search", "--onlyvisible", "--pid", str(app.pid), "--name", "^Nova Linux$").splitlines()[-1]
            command("xdotool", "windowfocus", "--sync", window)
            wait(lambda s: s.get("windowActive"))
            if not args.handoff_limits:
                keys("Right")
                wait(lambda s: s.get("game") == ("space.room-a.7" if args.spaces else prefix+"42"))
            if args.handoff_limits:
                handoff_limits_navigation(wait, keys, state, save_capture, window, record)
            elif args.paging:
                paging_navigation(wait, keys, state)
            elif args.readability:
                readability_navigation(wait, keys, state, save_capture, window)
            elif args.background_sync:
                background_sync_navigation(wait, keys, state, fixtures, save_capture, window)
            elif args.keep_in_step:
                keep_in_step_navigation(wait, keys, state, fixtures, save_capture, window)
            elif args.profile_sync:
                profile_sync_navigation(wait, keys, state, fixtures, save_capture, window)
            elif args.host_scope:
                host_scope_navigation(wait, keys, state, fixtures, save_capture, window,
                                      lambda: wait_for_ui_observations(observation, app))
            elif args.setup_parity:
                setup_parity_navigation(wait, keys, state, fixtures, save_capture, window)
            elif args.spaces:
                spaces_navigation(wait, keys, state, fixtures, save_capture, window)
            elif args.steam_app:
                steam_app_navigation(wait, keys, state, save_capture, window)
            elif args.wake_pc:
                wake_pc_navigation(wait, keys, state, save_capture, window)
            elif args.host_power:
                host_power_navigation(wait, keys, state, fixtures, save_capture, window,
                                      lambda: wait_for_ui_observations(observation, app), observation)
            elif args.appearance:
                appearance_navigation(wait, keys, state, save_capture, window)
            elif args.audio_settings:
                audio_settings_navigation(wait, keys, state, save_capture, window,
                                          lambda: wait_for_ui_observations(observation, app))
            elif args.stream_plan:
                stream_plan_navigation(wait, keys, state, fixtures, save_capture, window,
                                       lambda: wait_for_ui_observations(observation, app), args.pyrowave_build == "on")
            elif args.launch_modes:
                launch_mode_navigation(wait, keys, state, fixtures, save_capture, window,
                                       lambda: wait_for_ui_observations(observation, app))
            elif args.polish:
                polish_navigation(wait, keys, state, fixtures, save_capture, window)
            elif args.artwork:
                artwork_navigation(wait, keys, state, fixtures, save_capture)
            elif args.play_setup:
                play_setup_navigation(wait, keys, state, save_capture, window)
            elif args.stage:
                stage_navigation(wait, keys, state, fixtures, save_capture, window)
            elif args.filters:
                filter_navigation(wait, keys, state, fixtures, save_capture)
            elif args.experience:
                save_capture("android-library-grid.png")
                experience_navigation(wait, keys, state, save_capture, window)
            elif args.automatic:
                automatic_navigation(wait, keys, state, fixtures, save_capture, window)
            else:
                a, b = fixtures["a"], fixtures["b"]
                a_before, b_before = len(a["requests"]), len(b["requests"])
                a["games"] = [(42, "Orbit & Beyond — updated"), (103, "Northern Lights")]
                a["entered"].clear()
                a["release"].clear()
                keys("Up", "Up", "Up", "Right", "Return")
                wait(lambda s: s.get("focus") == "library-refresh-button")
                keys("Return")
                wait(lambda s: s.get("busy") is True and not s.get("launchEnabled"))
                assert a["entered"].wait(3), "refresh did not reach app list"
                keys("Return")  # Repeated activation must not start another request.
                a["release"].set()
                wait(lambda s: not s.get("busy") and s.get("title") == "Orbit & Beyond — updated"
                     and s.get("focus") == "gamestream-app-42")
                assert len(a["requests"]) == a_before+4 and len(b["requests"]) == b_before
                save_capture("library-refreshed.png")

                keys("Up", "Up", "Up", "Left", "Return")
                wait(lambda s: s.get("pickerOpen") is True and s.get("focus") == "a")
                keys("Down")
                wait(lambda s: s.get("focus") == "b")
                assert state()["host"] == "a" and len(b["requests"]) == b_before, "focus alone switched hosts"
                keys("Return")
                wait(lambda s: s.get("host") == "b" and s.get("title") == "Moonlit Harbor b"
                     and s.get("focus") == "gamestream-app-7" and not s.get("busy"))
                assert len(a["requests"]) == a_before+4 and len(b["requests"]) == b_before+4
                save_capture("library-switched-pc.png")

                b["denied"] = True
                keys("Up", "Up", "Up", "Right", "Return")
                wait(lambda s: s.get("focus") == "library-refresh-button")
                keys("Return")
                wait(lambda s: s.get("failed") is True and s.get("games") == []
                     and s.get("focus") == "game-empty-state" and not s.get("launchEnabled"))
                assert state()["host"] == "b" and len(a["requests"]) == a_before+4
                save_capture("library-unavailable.png")
                b["denied"] = False
                b["games"] = []
                keys("Up", "Up", "Up", "Right", "Return")
                wait(lambda s: s.get("focus") == "library-refresh-button")
                keys("Return")
                wait(lambda s: not s.get("busy") and s.get("failed") is False and s.get("games") == []
                     and s.get("focus") == "game-empty-state" and not s.get("launchEnabled"))
                b["games"] = [(7, "Moonlit Harbor returns")]
                keys("Up", "Up", "Up", "Right", "Return")
                wait(lambda s: s.get("focus") == "library-refresh-button")
                keys("Return")
                wait(lambda s: s.get("title") == "Moonlit Harbor returns" and s.get("focus") == "gamestream-app-7"
                     and not s.get("busy") and s.get("launchEnabled"))
            assert identity.read_bytes() == before, "library interaction changed credentials"
            assert not violations, violations
            timing.mark("navigated")
            if observed_exit:
                # Replace the incidental idle refreshes with two explicit, completed ones, then ask
                # the app to quit. The watchdog and app.wait deadline below are unchanged.
                observe_automatic_refreshes(wait, resume_browsing_for_refresh(wait, keys, state), during_soak)
                timing.mark("soaked")
                request_smoke_quit(main_quit_path, app.pid, main_quit_token)
                timing.mark("quitRequested")
            app.wait(timeout=100 if args.spaces or args.readability else 70 if args.polish else 55 if args.host_power else 45 if args.appearance or args.audio_settings or args.filters or args.stage or args.play_setup or (args.artwork or args.polish or args.spaces) or args.launch_modes or args.stream_plan else 16)
            timing.exited(app.returncode)
            if observed_exit:
                assert quit_acknowledged(log.read_text(), main_quit_token), "Nova exited without acknowledging the quit request (watchdog exit)"
            assert app.returncode == 0, log.read_text()
            assert not any(error in log.read_text() for error in (
                "ReferenceError", "TypeError", "failed to load", "is not a type", "Cannot assign",
            )), log.read_text()
            after_exit()
            if args.keep_in_step:
                observation.unlink()
                restart_quit_path, restart_quit_token, restart_quit_args = quit_phase("restart-keep-in-step") if observed_exit else (None, None, [])
                timing.begin("restart-keep-in-step")
                app = subprocess.Popen([str(args.binary.resolve()), "--standalone", "--frontend-smoke-codecs",
                    "--frontend-smoke-library-state", str(observation), "--frontend-smoke-exit-after-ms", "17000", *restart_quit_args],
                    env=env, stdout=output, stderr=output)
                timing.started(app)
                wait(lambda s: s.get("host") == "a" and not s.get("busy") and s.get("focus") == "space.room-a.big-picture-v1")
                timing.mark("ready")
                window = command("xdotool", "search", "--onlyvisible", "--pid", str(app.pid), "--name", "^Nova Linux$").splitlines()[-1]
                command("xdotool", "windowfocus", "--sync", window)
                keys("Right", "Return", "Return")
                wait(lambda s: s.get("nativePreviewOpen") and s["playSetup"]["configuration"]["bitrateKbps"] == 40000)
                keys("Down")
                wait(lambda s: s.get("focus") == "play-setup-resolution")
                keys("Up")
                wait(lambda s: s.get("focus") == "play-setup-plan-summary")
                keys("Up")
                wait(lambda s: s.get("focus") == "play-setup-every-game")
                keys("Return")
                def sync_status(s=None):
                    return (state() if s is None else s).get("playSetup", {}).get("hostDefaults", {}).get("status", {})
                wait(lambda s: sync_status(s).get("phase") == "ready")
                assert sync_status()["keepInStep"] == "paused" and len(fixtures["a"]["settings_posts"]) == 3
                keys("Up", *(["Down"] * 9), "Right")
                wait(lambda s: s.get("focus") == "host-sync-on" and s.get("focusVisible"))
                save_capture("keep-in-step-restarted-paused-1280.png")
                keys("Return")
                wait(lambda s: sync_status(s).get("keepInStep") == "on" and len(fixtures["a"]["settings_posts"]) == 4 and not sync_status(s).get("busy"))
                keys("Left")
                wait(lambda s: s.get("focus") == "host-sync-off")
                point = state()["playSetup"]["hostDefaults"]["controls"]["syncOff"]
                command("xdotool", "mousemove", str(point["x"]), str(point["y"]), "click", "1")
                wait(lambda s: sync_status(s).get("keepInStep") == "off")
                time.sleep(3.2)
                assert len(fixtures["a"]["settings_posts"]) == 4 and identity.read_bytes() == before and not violations
                assert state()["fontScale"] == 1.3 and state()["playSetup"]["configuration"]["bitrateKbps"] == 40000
                timing.mark("navigated")
                if observed_exit:
                    # No automatic refresh in this phase: its assertions above are complete.
                    request_smoke_quit(restart_quit_path, app.pid, restart_quit_token)
                    timing.mark("quitRequested")
                app.wait(timeout=22)
                timing.exited(app.returncode)
                if observed_exit:
                    assert quit_acknowledged(log.read_text(), restart_quit_token), "restart exited without acknowledging the quit request"
                assert app.returncode == 0, log.read_text()
                after_exit()
            if args.profile_sync:
                observation.unlink()
                restart_quit_path, restart_quit_token, restart_quit_args = quit_phase("restart-profile-sync") if observed_exit else (None, None, [])
                timing.begin("restart-profile-sync")
                app = subprocess.Popen([str(args.binary.resolve()), "--standalone", "--frontend-smoke-codecs",
                    "--frontend-smoke-library-state", str(observation), "--frontend-smoke-exit-after-ms", "12000", *restart_quit_args],
                    env=env, stdout=output, stderr=output)
                timing.started(app)
                wait(lambda s: s.get("host") == "a" and not s.get("busy") and s.get("focus") == "space.room-a.big-picture-v1")
                timing.mark("ready")
                window = command("xdotool", "search", "--onlyvisible", "--pid", str(app.pid), "--name", "^Nova Linux$").splitlines()[-1]
                command("xdotool", "windowfocus", "--sync", window)
                keys("Return", "Return")
                wait(lambda s: s.get("nativePreviewOpen") and s["playSetup"]["configuration"]["height"] == 720)
                # The Space launcher is a different game: it inherits the new
                # device defaults without the original game's explicit bitrate.
                assert state()["playSetup"]["configuration"]["bitrateKbps"] == 20000 and not any(state()["playSetup"]["overrides"].values()), state()["playSetup"]
                keys("Escape", "Escape", "Right")
                wait(lambda s: s.get("game") == "space.room-a.7" and not s.get("nativePreviewOpen"))
                keys("Return", "Return")
                wait(lambda s: s.get("nativePreviewOpen") and s["playSetup"]["configuration"]["bitrateKbps"] == 40000)
                assert state()["playSetup"]["configuration"] == {"width": 1280, "height": 720, "fps": 60, "bitrateKbps": 40000, "faceButtonLayout": "default", "launchMode": "default", "videoCodec": "h264", "profilePreference": "auto", "encoderBackend": ""}, state()["playSetup"]
                assert state()["playSetup"]["overrides"] == {"resolution": False, "fps": False, "bitrateKbps": True, "faceButtonLayout": False, "launchMode": False, "videoCodec": False, "profilePreference": False, "encoderBackend": False}
                assert state()["fontScale"] == 1.3, "partial appearance record was overwritten during startup"
                assert len(fixtures["a"]["settings_posts"]) == 3 and identity.read_bytes() == before and not violations
                save_capture("profile-restarted-1280.png")
                timing.mark("navigated")
                if observed_exit:
                    # No automatic refresh in this phase: its assertions above are complete.
                    request_smoke_quit(restart_quit_path, app.pid, restart_quit_token)
                    timing.mark("quitRequested")
                app.wait(timeout=17)
                timing.exited(app.returncode)
                if observed_exit:
                    assert quit_acknowledged(log.read_text(), restart_quit_token), "restart exited without acknowledging the quit request"
                assert app.returncode == 0, log.read_text()
                after_exit()
            if args.setup_parity:
                observation.unlink()
                restart_quit_path, restart_quit_token, restart_quit_args = quit_phase("restart-setup-parity") if observed_exit else (None, None, [])
                timing.begin("restart-setup-parity")
                app = subprocess.Popen([str(args.binary.resolve()), "--standalone", "--frontend-smoke-codecs",
                    "--frontend-smoke-library-state", str(observation), "--frontend-smoke-exit-after-ms", "7000", *restart_quit_args],
                    env=env, stdout=output, stderr=output)
                timing.started(app)
                wait(lambda s: s.get("host") == "a" and s.get("focus") == "game-7")
                timing.mark("ready")
                window = command("xdotool", "search", "--onlyvisible", "--pid", str(app.pid), "--name", "^Nova Linux$").splitlines()[-1]
                command("xdotool", "windowfocus", "--sync", window)
                keys("Return", "Return")
                wait(lambda s: s.get("nativePreviewOpen") and s.get("playSetup", {}).get("configuration", {}).get("fps") == 30)
                assert state()["playSetup"]["overrides"] == {"resolution": False, "fps": True, "bitrateKbps": False,
                    "faceButtonLayout": False, "launchMode": False, "videoCodec": False, "profilePreference": False, "encoderBackend": False}, "independent reset or scope lost on restart"
                assert state()["playSetup"]["destination"]["id"] == "desktop" and identity.read_bytes() == before and not violations
                save_capture("setup-restarted-1280.png")
                timing.mark("navigated")
                if observed_exit:
                    # No automatic refresh in this phase: its assertions above are complete.
                    request_smoke_quit(restart_quit_path, app.pid, restart_quit_token)
                    timing.mark("quitRequested")
                app.wait(timeout=12)
                timing.exited(app.returncode)
                if observed_exit:
                    assert quit_acknowledged(log.read_text(), restart_quit_token), "restart exited without acknowledging the quit request"
                assert app.returncode == 0, log.read_text()
                after_exit()
            if args.play_setup or args.launch_modes or args.stream_plan or args.audio_settings:
                observation.unlink()
                timing.begin("restart-play-setup")
                app = subprocess.Popen([str(args.binary.resolve()), "--standalone", "--frontend-smoke-codecs",
                    "--frontend-smoke-library-state", str(observation),
                    "--frontend-smoke-exit-after-ms", "6000"], env=env, stdout=output, stderr=output)
                timing.started(app)
                wait(lambda s: s.get("host") == "a" and s.get("focus") == ("game-7" if args.launch_modes or args.stream_plan else "gamestream-app-7"))
                timing.mark("ready")
                window = command("xdotool", "search", "--onlyvisible", "--pid", str(app.pid), "--name", "^Nova Linux$").splitlines()[-1]
                command("xdotool", "windowfocus", "--sync", window)
                keys("Return", "Return")
                expected = {"width": 1280, "height": 800, "fps": 60, "bitrateKbps": 20000, "faceButtonLayout": "default", "launchMode": "desktop_display", "videoCodec": "h264", "profilePreference": "auto", "encoderBackend": ""} if args.launch_modes else {"width": 1920, "height": 1080, "fps": 30, "bitrateKbps": 30000, "faceButtonLayout": "positions", "launchMode": "default", "videoCodec": "h264", "profilePreference": "auto", "encoderBackend": ""}
                if args.stream_plan:
                    expected = {"width": 1920, "height": 1200, "fps": 60, "bitrateKbps": 20000, "faceButtonLayout": "default", "launchMode": "default", "videoCodec": "h264", "profilePreference": "auto", "encoderBackend": ""}
                if args.audio_settings:
                    expected = {"width": 1280, "height": 800, "fps": 60, "bitrateKbps": 20000, "faceButtonLayout": "default", "launchMode": "default", "videoCodec": "h264", "profilePreference": "auto", "encoderBackend": ""}
                wait(lambda s: s.get("nativePreviewOpen") and s.get("playSetup", {}).get("configuration") == expected)
                if args.play_setup:
                    assert state()["defaultFaceButtonLayout"] == "positions", "device default lost on restart"
                if args.audio_settings:
                    assert state()["playSetup"]["audio"] == {"channels": 8, "playHostAudio": True, "label": "7.1 surround"}, "audio lost on restart"
                    assert not state()["rumble"]["enabled"], "rumble preference lost on restart or PC switch"
                assert identity.read_bytes() == before and not violations, "Play Setup restart changed credentials or sent a mutation"
                timing.mark("navigated")
                # Nova #434: a missed exit deadline keeps bounded state, filtered app-log and process
                # notes before cleanup removes them; the 10 s wait and its TimeoutExpired are unchanged.
                wait_for_app_exit(app, 10, state, log)
                timing.exited(app.returncode)
                assert app.returncode == 0, log.read_text()
                after_exit()
            if args.experience or args.filters or args.stage or args.appearance:
                observation.unlink()
                timing.begin("persistence-run")
                restarted = subprocess.run([str(args.binary.resolve()), "--standalone", "--frontend-smoke-codecs",
                    "--frontend-smoke-library-state", str(observation),
                    "--frontend-smoke-exit-after-ms", "600"], env=env, capture_output=True, text=True, timeout=15)
                timing.started(restarted)
                timing.exited(restarted.returncode, "exited-no-navigation")
                assert restarted.returncode == 0, restarted.stderr
                after_exit(restarted.stdout + restarted.stderr)
                if args.appearance:
                    assert state()["theme"] == "portable_chrome" and state()["fontScale"] == 1.3, "appearance did not survive restart"
                elif args.stage:
                    assert state()["layout"] == "stage" and state()["stageVisible"] and state()["selectionVisible"], "Stage did not survive restart"
                elif args.filters:
                    assert state()["filter"] == "genre" and state()["filterValue"] == "Puzzle" and state()["sort"] == "source", "filters/sort did not survive restart"
                else:
                    assert state()["layout"] == "compact" and state()["sort"] == "name", "library options did not survive restart"
                assert identity.read_bytes() == before and not violations, "restart changed pairing or sent a mutation"
        finally:
            timing.abandon(app if timing.phase is not None and timing.phase["name"] != "persistence-run" else None)
            for fixture in fixtures.values():
                fixture["release"].set()
            if app.poll() is None:
                app.terminate()
                app.wait(timeout=5)
    print("Actual library navigation passed: " + ("untruncated labels, 130% monospace text, every settings row, controller focus, 1280x800 and 960x600"
          if args.readability else "manual profile import/send/clear, game/device scope, stale/unsupported/lost-reply recovery, large-text focus and restart"
          if args.profile_sync else "Keep in step scope, throttle, focus, uncertain save, restart and explicit resume/off"
          if args.keep_in_step else "Every Game host defaults, desired/effective truth, stale/busy/denied/lost-reply gates, large text and controller/pointer focus"
          if args.host_scope else "destination-aware plan, independent choices/reset, scope, large-text reading, pointer/controller focus and restart"
          if args.setup_parity else "audio/rumble settings, touch/controller focus, reset, scope, review and restart"
          if args.audio_settings else "theme selection, large text, focus visibility, responsive sheets and appearance persistence"
          if args.appearance else "Sleep Host hold/cancel, permission withdrawal, one POST, verified still-awake outcome and focus"
          if args.host_power else "display recommendations, effective stream plan, capability changes, codec refusal, scope and restart"
          if args.stream_plan else "launch-mode authority, persistence, retirement, catalog outage, scope, pointer/controller choices and resizing"
          if args.launch_modes else "cinematic overview, optional durations, late/denied art, layouts, large text, themes, pointer scrolling and focus restoration"
          if args.polish else "destination choice, scoped artwork, permissions, stale selection, lost reply, read-back recovery and large-text focus"
          if args.spaces else "manifest posters, hero/icon/logo presentation, stable caching, revision refresh, removal, denied assets and PC isolation"
          if args.artwork else "Play Setup choices, touch, cancellation, game/PC scope, reset, resizing and restart"
          if args.play_setup else "Stage rail, hero, review, touch, resizing, refresh, empty recovery, PC switching and persistence"
          if args.stage else "Polaris metadata, four filters, five truthful sorts, search, refresh, PC switching and persistence"
          if args.filters else "automatic updates, in-flight navigation, focus, pauses, reconnect and auth-stop"
          if args.automatic else "grid, details, back navigation, search, empty results, touch, options and viewport resizing"
          if args.experience else "async refresh, selected-game focus, PC switch, denied/empty lists and recovery"))


if __name__ == "__main__":
    main()
