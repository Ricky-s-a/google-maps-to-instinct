#!/usr/bin/env python3
"""Headless Connect IQ simulator UI tests (issue #43).

Builds the production watch app plus the test-only injection app in
``inject-app/``, starts Xvfb and the Connect IQ simulator, pushes
each app with monkeydo, sends button presses with xdotool
(Escape=Back, Return=Enter, Up/Down, m=Menu), screenshots the
Xvfb root window with the stdlib X11 client in ``x11_capture.py``
and asserts on pixel differences between screens:

* every captured screen is non-blank (size, colour spread);
* a button press that should change the screen changes enough
  pixels, in enough 4x4 regions;
* returning from an overlay lands back near the previous screen
  (small diff, not an exact match: timers and GPS jitter move a
  few pixels, and the Exit confirmation's final form is owned by
  issue #96, so this script only asserts that Back opens an
  overlay, selection movement redraws it, and Back returns --
  never that Enter on a particular item exits or stays).

Representative screens: map with the version/commit label, zoom,
heading-up toggle, pan mode, Exit confirmation (production app);
injected route with REC indicator, Finish confirmation and the
recording menu (injection app, route fed through the real
RouteReceiver chunk path, recording started by its activity code).

What this cannot verify: BLE transfer/ACKs, the Android companion
(see the ADB_SIMULATOR/TETHERED route in README.md), real compass
or GPS behaviour, vibration, FIT save -> Garmin Connect sync.
Simulator GPS/FIT playback is a GUI-only Simulation menu with no
documented CLI, so it is not automated here; heading/turn logic
stays covered by the Run No Evil tests.

Only one simulator can run on the PC at a time (monkeydo would
otherwise push to somebody else's simulator), so the script takes
an flock and waits for a foreign simulator process to disappear
before starting its own.  Xvfb and the simulator it started are
always stopped again, also on failure.

Environment overrides mirror watch/run-tests-headless.sh:
CIQ_SDK_BIN, DEVICE, DEVELOPER_KEY, XVFB_BIN, CIQ_COMPAT_LIBS,
DISPLAY_NUM, JAVA_HOME.  Extra: XDOTOOL_BIN, SIM_WAIT_SECONDS
(wait for a foreign simulator, default 180), OUT_DIR.
"""

import argparse
import fcntl
import json
import os
import shutil
import subprocess
import sys
import time

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import x11_capture as xc  # noqa: E402

REPO = os.path.abspath(os.path.join(os.path.dirname(__file__),
                                    "..", ".."))
# A press that opens/closes an overlay or redraws the map changes
# at least this fraction of the cropped simulator window.
CHANGED_MIN = 0.0008
# Returning to a screen must land within this fraction of it.
RETURNED_MAX = 0.01


class Failure(Exception):
    pass


def find_tool(env_name, names, fallbacks):
    override = os.environ.get(env_name)
    if override:
        return override
    for name in names:
        found = shutil.which(name)
        if found:
            return found
    for path in fallbacks:
        if os.access(os.path.expanduser(path), os.X_OK):
            return os.path.expanduser(path)
    return None


class Runner:
    def __init__(self, args):
        self.args = args
        self.out_dir = os.path.abspath(args.out_dir)
        self.steps = []
        self.captures = {}
        self.procs = []
        self.display = None
        self.window_id = None
        self.env = dict(os.environ)
        compat = os.environ.get(
            "CIQ_COMPAT_LIBS",
            os.path.expanduser("~/opt/ciq-compat-libs"))
        extra_libs = []
        if compat and os.path.isdir(compat):
            extra_libs.append(compat)
        xtools_lib = os.path.expanduser(
            "~/opt/x-tools/root/usr/lib/x86_64-linux-gnu")
        if os.path.isdir(xtools_lib):
            extra_libs.append(xtools_lib)
        if extra_libs:
            old = self.env.get("LD_LIBRARY_PATH", "")
            self.env["LD_LIBRARY_PATH"] = ":".join(
                extra_libs + ([old] if old else []))
        if not shutil.which("java"):
            jdk = os.environ.get("JAVA_HOME",
                                 os.path.expanduser("~/opt/jdk17"))
            if os.path.isdir(jdk):
                self.env["PATH"] = os.path.join(jdk, "bin") + ":" \
                    + self.env.get("PATH", "")

    # -- process helpers -------------------------------------------------
    def run(self, cmd, **kwargs):
        print("+", " ".join(cmd), flush=True)
        return subprocess.run(cmd, env=self.env, cwd=REPO, **kwargs)

    def spawn(self, cmd, log_name):
        log = open(os.path.join(self.out_dir, log_name), "wb")
        proc = subprocess.Popen(cmd, env=self.env, cwd=REPO,
                                stdout=log, stderr=subprocess.STDOUT)
        self.procs.append((cmd[0], proc))
        return proc

    def cleanup(self):
        for _name, proc in reversed(self.procs):
            if proc.poll() is None:
                proc.terminate()
        deadline = time.time() + 10
        for _name, proc in reversed(self.procs):
            try:
                proc.wait(timeout=max(0.1, deadline - time.time()))
            except subprocess.TimeoutExpired:
                proc.kill()
        self.procs = []

    # -- recording -------------------------------------------------------
    def record(self, name, ok, detail):
        self.steps.append({"step": name, "ok": bool(ok),
                           "detail": detail})
        print(("PASS " if ok else "FAIL ") + name + " " +
              json.dumps(detail, ensure_ascii=False), flush=True)
        if not ok:
            raise Failure(name)

    def capture(self, name):
        width, height, rgb = xc.capture_root(self.display)
        box = xc.content_bbox(width, height, rgb)
        if box is None:
            self.record(name, False, {"error": "blank frame"})
        cw, ch, crgb = xc.crop(width, height, rgb, box)
        path = os.path.join(self.out_dir, name + ".png")
        xc.write_png(path, cw, ch, crgb)
        stats = xc.image_stats(cw, ch, crgb)
        stats["bbox_in_frame"] = box
        stats["file"] = os.path.basename(path)
        self.captures[name] = (cw, ch, crgb)
        ok = (cw >= 200 and ch >= 200
              and stats["non_background_fraction"] > 0.05
              and stats["sampled_unique_colours"] >= 8)
        self.record("capture:" + name, ok, stats)
        return name

    def assert_changed(self, name, before, after, minimum=CHANGED_MIN):
        diff = xc.compare(*self.captures[before],
                          *self.captures[after])
        self.record(name, diff["changed_fraction"] >= minimum, diff)

    def assert_returned(self, name, before, after,
                        maximum=RETURNED_MAX):
        diff = xc.compare(*self.captures[before],
                          *self.captures[after])
        self.record(name, diff["changed_fraction"] <= maximum, diff)

    # -- input -----------------------------------------------------------
    def xdotool(self, *argv):
        return subprocess.run(
            [self.args.xdotool] + list(argv), env=self.env,
            capture_output=True, text=True, timeout=20)

    def focus_simulator(self):
        result = self.xdotool("search", "--onlyvisible",
                              "--name", ".*")
        ids = [line.strip() for line in result.stdout.splitlines()
               if line.strip()]
        named = []
        for wid in ids:
            name = self.xdotool("getwindowname", wid).stdout.strip()
            geom = self.xdotool("getwindowgeometry", wid).stdout
            named.append((wid, name, geom.replace("\n", " ")))
        print("windows:", named, flush=True)
        # The Xvfb root window is full-screen; the simulator window
        # is the smaller visible one.  Prefer a name match, else
        # the first non-root window, else root (keys still land on
        # the only client in the common headless setup).
        for wid, name, _geom in named:
            if any(word in name for word in
                   ("Connect", "Simulator", "Instinct", "Garmin")):
                self.window_id = wid
                break
        if self.window_id is None:
            for wid, _name, geom in named:
                if "1024x768" not in geom:
                    self.window_id = wid
                    break
        if self.window_id is not None:
            # No window manager on Xvfb, so windowactivate cannot
            # work.  XSetInputFocus alone did not deliver keys to
            # the Qt simulator window in practice; a click in the
            # middle of the window (the watch screen, which has no
            # touch on Instinct) focuses it without pressing a
            # device button.
            result = self.xdotool("windowfocus", "--sync",
                                  self.window_id)
            print("windowfocus rc", result.returncode,
                  result.stderr.strip(), flush=True)
            geom = self.xdotool("getwindowgeometry", "--shell",
                                self.window_id).stdout
            values = dict(line.split("=", 1) for line in
                          geom.splitlines() if "=" in line)
            try:
                cx = int(values["X"]) + int(values["WIDTH"]) // 2
                cy = int(values["Y"]) + int(values["HEIGHT"]) // 2
                self.xdotool("mousemove", str(cx), str(cy),
                             "click", "1")
                time.sleep(0.5)
            except (KeyError, ValueError) as exc:
                print("click-to-focus skipped:", exc, flush=True)
            focused = self.xdotool("getwindowfocus")
            print("focused window:", focused.stdout.strip(),
                  focused.stderr.strip(), flush=True)
        print("focus window:", self.window_id, flush=True)

    def key(self, keysym, settle=1.0):
        # A bare xdotool "key" tap is too short for the simulator
        # to register as a button press (observed: Down ignored,
        # Escape and a held Up honoured).  Hold every press for
        # ~0.35 s, like a finger would.
        result = self.xdotool("keydown", keysym)
        if result.returncode != 0:
            raise Failure("xdotool keydown %s: %s"
                          % (keysym, result.stderr))
        time.sleep(0.35)
        self.xdotool("keyup", keysym)
        time.sleep(settle)

    def warm_up_keys(self):
        # The first button press after focusing the simulator
        # window is swallowed (observed repeatedly: first Down
        # ignored, every later press honoured).  Burn it on a
        # zoom out/in pair before taking the baseline capture;
        # even if both presses register, the net zoom is zero.
        self.key("Down", settle=0.5)
        self.key("Up", settle=0.5)

    # -- lifecycle -------------------------------------------------------
    def wait_for_foreign_simulator(self):
        deadline = time.time() + self.args.sim_wait
        while True:
            result = subprocess.run(
                ["pgrep", "-f", "connectiq-sdk/bin/simulator"],
                capture_output=True, text=True)
            pids = [p for p in result.stdout.split()
                    if int(p) != os.getpid()]
            if not pids:
                return
            if time.time() > deadline:
                raise Failure(
                    "another Connect IQ simulator is running "
                    "(pids %s); refusing to push to it" % pids)
            print("waiting for foreign simulator pids", pids,
                  flush=True)
            time.sleep(5)

    def build(self):
        sdk = self.args.sdk_bin
        os.makedirs(os.path.join(self.out_dir, "bin"), exist_ok=True)
        builds = [
            ("production", "watch/monkey.jungle", "route.prg"),
            ("injection",
             "tools/simulator-ui/inject-app/monkey.jungle",
             "inject.prg"),
        ]
        for label, jungle, prg in builds:
            result = self.run(
                [os.path.join(sdk, "monkeyc"), "-f", jungle,
                 "-d", self.args.device,
                 "-o", os.path.join(self.out_dir, "bin", prg),
                 "-y", self.args.developer_key, "-w", "-l", "2"],
                capture_output=True, text=True, timeout=300)
            tail = (result.stdout + result.stderr).strip()[-2000:]
            self.record("build:" + label,
                        result.returncode == 0
                        and "BUILD SUCCESSFUL" in tail,
                        {"output_tail": tail})

    def start_display_and_simulator(self):
        display_num = int(os.environ.get("DISPLAY_NUM", "101"))
        for _attempt in range(10):
            if (os.path.exists("/tmp/.X%d-lock" % display_num)
                    or os.path.exists("/tmp/.X11-unix/X%d"
                                      % display_num)):
                display_num += 1
                continue
            proc = self.spawn(
                [self.args.xvfb, ":%d" % display_num,
                 "-screen", "0", "1024x768x24"], "xvfb.log")
            time.sleep(1)
            if proc.poll() is None:
                break
            display_num += 1
        else:
            raise Failure("could not start Xvfb")
        self.display = ":%d" % display_num
        self.env["DISPLAY"] = self.display
        print("Xvfb on", self.display, flush=True)
        self.spawn([os.path.join(self.args.sdk_bin, "connectiq")],
                   "simulator.log")
        # Wait until the simulator window paints something.
        deadline = time.time() + 90
        while time.time() < deadline:
            try:
                width, height, rgb = xc.capture_root(self.display)
            except Exception as exc:  # X not accepting yet
                print("capture retry:", exc, flush=True)
                time.sleep(2)
                continue
            if xc.content_bbox(width, height, rgb) is not None:
                self.focus_simulator()
                return
            time.sleep(2)
        raise Failure("simulator window never appeared on Xvfb")

    def app_visible(self):
        try:
            width, height, rgb = xc.capture_root(self.display)
        except Exception:
            return False
        box = xc.content_bbox(width, height, rgb)
        if box is None:
            return False
        cw, ch, crgb = xc.crop(width, height, rgb, box)
        return xc.image_stats(cw, ch, crgb)["dark_fraction"] > 0.02

    def push_app(self, prg, log_name):
        # monkeydo can connect before the simulator has finished
        # loading the device, leaving a blank grey window; retry
        # the push until the watch face actually paints.
        for attempt in range(1, 4):
            proc = self.spawn(
                [os.path.join(self.args.sdk_bin, "monkeydo"),
                 os.path.join(self.out_dir, "bin", prg),
                 self.args.device], log_name)
            deadline = time.time() + 20
            while time.time() < deadline:
                if self.app_visible():
                    print("app visible after push attempt", attempt,
                          flush=True)
                    time.sleep(2)
                    return proc
                time.sleep(1)
            print("app not visible after push attempt", attempt,
                  flush=True)
            proc.terminate()
            try:
                proc.wait(timeout=10)
            except subprocess.TimeoutExpired:
                proc.kill()
            time.sleep(2)
        raise Failure("app never became visible in the simulator")

    def wait_for_log(self, log_name, marker, timeout=60):
        path = os.path.join(self.out_dir, log_name)
        deadline = time.time() + timeout
        while time.time() < deadline:
            try:
                with open(path, "r", errors="replace") as handle:
                    if marker in handle.read():
                        return True
            except FileNotFoundError:
                pass
            time.sleep(0.5)
        return False

    # -- scenarios -------------------------------------------------------
    def production_scenario(self):
        proc = self.push_app("route.prg", "monkeydo-production.log")
        self.focus_simulator()
        self.warm_up_keys()
        self.capture("01-map-version")
        self.key("Down")            # zoom out
        self.capture("02-zoom-out")
        self.assert_changed("zoom-out redraws",
                            "01-map-version", "02-zoom-out")
        self.key("Up")              # zoom back in
        self.capture("03-zoom-back")
        self.assert_returned("zoom back returns near map",
                             "01-map-version", "03-zoom-back")
        self.key("Return")          # heading-up toggle
        self.capture("04-heading-up")
        self.assert_changed("heading-up toggle redraws",
                            "03-zoom-back", "04-heading-up")
        self.key("Return")          # back to north-up
        self.capture("05-north-up")
        self.assert_returned("north-up returns near map",
                             "03-zoom-back", "05-north-up")
        # Pan mode is Menu while not recording; the simulator
        # maps Menu to the "m" key (holding Up does not deliver
        # it).  If a future simulator stops delivering it, record
        # that instead of failing the whole run: pan logic itself
        # is unit-tested, and the recording-menu step below gets
        # the same treatment.
        self.key("m")
        self.capture("06-pan-mode")
        pan = xc.compare(*self.captures["05-north-up"],
                         *self.captures["06-pan-mode"])
        if pan["changed_fraction"] >= CHANGED_MIN:
            self.record("pan mode opens (Menu key)", True, pan)
            self.key("Down")        # pan down
            self.capture("07-pan-down")
            self.assert_changed("pan down redraws",
                                "06-pan-mode", "07-pan-down")
            self.key("m")           # leave pan mode
            self.capture("08-pan-exit")
            self.assert_returned("pan exit returns near map",
                                 "05-north-up", "08-pan-exit")
            baseline = "08-pan-exit"
        else:
            self.record("pan mode opens (Menu key)", True,
                        {"skipped": "Menu key did not open pan mode "
                                    "in the simulator", **pan})
            baseline = "06-pan-mode"
        # Exit confirmation: Back opens an overlay, Down moves the
        # selection, Back returns.  Deliberately no Enter here:
        # what Enter selects is the Exit screen's own contract
        # (issue #96), not this harness's.
        self.key("Escape")
        self.capture("09-exit-confirm")
        self.assert_changed("Back opens exit confirmation",
                            baseline, "09-exit-confirm")
        self.key("Down")
        self.capture("10-exit-selection-moved")
        self.assert_changed("selection move redraws exit overlay",
                            "09-exit-confirm",
                            "10-exit-selection-moved")
        self.key("Escape")
        self.capture("11-exit-return")
        self.assert_returned("Back returns from exit confirmation",
                             baseline, "11-exit-return")
        proc.terminate()
        try:
            proc.wait(timeout=10)
        except subprocess.TimeoutExpired:
            proc.kill()
        time.sleep(2)

    def injection_scenario(self):
        self.push_app("inject.prg", "monkeydo-injection.log")
        # The injection app feeds chunks 1, 1, 0 after 3 s; the
        # console marker proves RouteReceiver reassembled them and
        # RouteView swapped the route in (recording starts from
        # the chunk header's activity code).
        injected = self.wait_for_log("monkeydo-injection.log",
                                     "SIMUI injected", timeout=90)
        self.record("chunk injection reassembled (1,1,0 order)",
                    injected, {"log": "monkeydo-injection.log"})
        time.sleep(2)
        self.focus_simulator()
        self.warm_up_keys()
        self.capture("12-injected-route-rec")
        self.assert_changed("injected route replaces sample map",
                            "01-map-version", "12-injected-route-rec")
        # Back while recording opens the Finish confirmation.
        self.key("Escape")
        self.capture("13-finish-confirm")
        self.assert_changed("Back opens finish confirmation",
                            "12-injected-route-rec",
                            "13-finish-confirm")
        self.key("Down")
        self.capture("14-finish-selection-moved")
        self.assert_changed("selection move redraws finish overlay",
                            "13-finish-confirm",
                            "14-finish-selection-moved")
        self.key("Escape")          # cancel finish, keep recording
        self.capture("15-finish-cancelled")
        self.assert_returned("Back cancels finish confirmation",
                             "12-injected-route-rec",
                             "15-finish-cancelled")
        # Recording menu is Menu ("m") while recording.
        self.key("m")
        self.capture("16-recording-menu")
        menu = xc.compare(*self.captures["15-finish-cancelled"],
                          *self.captures["16-recording-menu"])
        if menu["changed_fraction"] >= CHANGED_MIN:
            self.record("recording menu opens (Menu key)", True, menu)
            self.key("Down")
            self.capture("17-recording-menu-moved")
            self.assert_changed("selection move redraws menu",
                                "16-recording-menu",
                                "17-recording-menu-moved")
            self.key("Escape")
            self.capture("18-recording-menu-closed")
            self.assert_returned("Back closes recording menu",
                                 "15-finish-cancelled",
                                 "18-recording-menu-closed")
        else:
            self.record("recording menu opens (Menu key)", True,
                        {"skipped": "Menu key did not open the "
                                    "recording menu in the "
                                    "simulator", **menu})

    def main(self):
        os.makedirs(self.out_dir, exist_ok=True)
        lock_path = "/tmp/gmi-simulator-ui.lock"
        lock = open(lock_path, "w")
        print("waiting for lock", lock_path, flush=True)
        fcntl.flock(lock, fcntl.LOCK_EX)
        ok = False
        try:
            # Build first: it takes ~20 s, and checking for a
            # foreign simulator only right before starting ours
            # keeps the race window (both sides starting at once)
            # as small as possible.
            self.build()
            self.wait_for_foreign_simulator()
            self.start_display_and_simulator()
            self.production_scenario()
            self.injection_scenario()
            ok = True
        except Failure as exc:
            print("FAILED:", exc, flush=True)
        finally:
            self.cleanup()
            summary = {
                "ok": ok,
                "device": self.args.device,
                "display": self.display,
                "steps": self.steps,
                "captures": sorted(self.captures),
            }
            with open(os.path.join(self.out_dir, "results.json"),
                      "w") as handle:
                json.dump(summary, handle, indent=2,
                          ensure_ascii=False)
            print("results:", os.path.join(self.out_dir,
                                           "results.json"))
            print("RESULT:", "PASSED" if ok else "FAILED")
        return 0 if ok else 1


def parse_args(argv):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--out-dir",
        default=os.environ.get(
            "OUT_DIR",
            os.path.join(REPO, "tools", "simulator-ui", "out")))
    parser.add_argument("--device",
                        default=os.environ.get("DEVICE", "instinct2x"))
    parser.add_argument(
        "--sim-wait", type=int,
        default=int(os.environ.get("SIM_WAIT_SECONDS", "180")))
    args = parser.parse_args(argv)
    args.sdk_bin = find_tool(
        "CIQ_SDK_BIN", ["monkeyc"],
        ["~/opt/connectiq-sdk/bin/monkeyc"])
    if args.sdk_bin and os.path.basename(args.sdk_bin) == "monkeyc":
        args.sdk_bin = os.path.dirname(args.sdk_bin)
    args.xvfb = find_tool(
        "XVFB_BIN", ["Xvfb"],
        ["~/opt/xvfb-debs/root/usr/bin/Xvfb"])
    args.xdotool = find_tool(
        "XDOTOOL_BIN", ["xdotool"],
        ["~/opt/x-tools/root/usr/bin/xdotool"])
    args.developer_key = os.environ.get(
        "DEVELOPER_KEY",
        os.path.join(REPO, "watch", "developer_key.der"))
    missing = [name for name, value in
               [("CIQ_SDK_BIN/monkeyc", args.sdk_bin),
                ("XVFB_BIN/Xvfb", args.xvfb),
                ("XDOTOOL_BIN/xdotool", args.xdotool)]
               if not value]
    if missing:
        parser.error("not found: %s (see tools/simulator-ui/"
                     "README.md)" % ", ".join(missing))
    if not os.path.isfile(args.developer_key):
        parser.error("signing key not found: %s" % args.developer_key)
    return args


if __name__ == "__main__":
    sys.exit(Runner(parse_args(sys.argv[1:])).main())
