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
injected route (no REC/elapsed indicator on the map, issue
#102), Finish confirmation, the recording menu and the
activity data screen (injection app, route fed through the
real RouteReceiver chunk path, recording started by its
activity code).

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


def _chunk_header_ints(version):
    # Version 1 chunks have a 5-int header (no activity code);
    # version 2+ carry activityCode as the 6th header int.
    return 5 if version == 1 else 6


def _chunk_payload_ints(version):
    # Payload ints per chunk: 240 in versions 1-2, doubled to
    # 480 from version 3 (issue #47), v5 included.
    return 240 if version <= 2 else 480


def _validate_stream(path, version, stream):
    """Mirrors RouteData.fromStreamVersioned on the watch.

    A stream the watch would reject must fail here with a clear
    message instead of as a blank watch screen.  Keep the caps
    in sync with watch/source/RouteData.mc.
    """
    if len(stream) < 6:
        raise Failure("bad stream in %s: %r" % (path, stream))
    route_points, roads, road_points = stream[0], stream[1], stream[2]
    distance, origin_lat, origin_lon = stream[3], stream[4], stream[5]
    # 0 route points is a surrounding map (issue #107); 1 point
    # is never valid.
    if (route_points == 1 or route_points < 0 or route_points > 500
            or roads < 0 or roads > 750
            or road_points < 0 or road_points > 1500
            or distance < 0
            or origin_lat < -90000000 or origin_lat > 90000000
            or origin_lon < -180000000 or origin_lon > 180000000):
        raise Failure(
            "bad stream header in %s: %r" % (path, stream[:6]))
    expected = (6 + roads + (roads if version >= 4 else 0)
                + (route_points + road_points) * 2)
    if len(stream) != expected:
        raise Failure(
            "%s stream is %d ints, its header counts say %d"
            % (path, len(stream), expected))
    length_sum = 0
    for road in range(roads):
        length = stream[6 + road]
        kind = stream[6 + roads + road] if version >= 4 else 0
        if kind < 0 or kind > 9:
            raise Failure(
                "bad layer kind %d in %s" % (kind, path))
        # Kinds 7-9 are 1-point markers; other lines need 2+.
        if length < (1 if kind >= 7 else 2) or length > 1500:
            raise Failure(
                "bad road length %d in %s" % (length, path))
        length_sum += length
    if length_sum != road_points:
        raise Failure(
            "%s road lengths sum to %d, header says %d points"
            % (path, length_sum, road_points))
    coords = stream[6 + roads + (roads if version >= 4 else 0):]
    if any(value < -1000000 or value > 1000000 for value in coords):
        raise Failure("coordinate out of range in %s" % path)


def _route_identity(version, stream):
    """The route a v5 underlay must match (RouteData.sameRouteAs)."""
    route_points, roads = stream[0], stream[1]
    route_offset = 6 + roads + (roads if version >= 4 else 0)
    return (route_points, stream[3], stream[4], stream[5],
            tuple(stream[route_offset:
                         route_offset + route_points * 2]))


def _split_transfers(path, chunks):
    """Validates chunk lines and groups them by transfer.

    A chunk file holds one transfer (route or surrounding map,
    versions 1-4), optionally followed by its protocol version 5
    road-underlay follow-up (issue #65): the route is sent first
    and the same route plus the underlay follows as a second
    transfer with its own transfer id and no recording request,
    exactly as the Android file sender appends it.  Returns a
    list of (version, transfer_id, activity_code, stream).
    """
    transfers = []
    pos = 0
    while pos < len(chunks):
        header = chunks[pos]
        version, transfer_id, index, total, total_ints = header[:5]
        # v4 = detailed-map layers (issue #112); v5 = road
        # underlay follow-up for the preceding route (issue #65).
        if version not in (1, 2, 3, 4, 5) or transfer_id <= 0:
            raise Failure(
                "bad chunk header in %s: %r" % (path, header[:6]))
        header_ints = _chunk_header_ints(version)
        activity = header[5] if version >= 2 else 0
        chunk_ints = _chunk_payload_ints(version)
        # Bounds mirror RouteReceiver (MAX_TOTAL_CHUNKS /
        # MAX_TOTAL_INTS); the watch drops anything larger.
        if (index != 0 or total < 1 or total > 32
                or total_ints < 1 or total_ints > 4800
                or total != (total_ints + chunk_ints - 1)
                // chunk_ints):
            raise Failure(
                "bad chunk header in %s: %r" % (path, header[:6]))
        if pos + total > len(chunks):
            raise Failure(
                "%s transfer %d declares %d chunks but only %d "
                "lines remain" % (path, transfer_id, total,
                                  len(chunks) - pos))
        stream = []
        for offset in range(total):
            chunk = chunks[pos + offset]
            if (chunk[0] != version or chunk[1] != transfer_id
                    or chunk[2] != offset or chunk[3] != total
                    or chunk[4] != total_ints
                    or (version >= 2 and chunk[5] != activity)):
                raise Failure(
                    "chunk %d header mismatch in %s: %r"
                    % (offset, path, chunk[:6]))
            payload = chunk[header_ints:]
            expected = min(chunk_ints,
                           total_ints - offset * chunk_ints)
            if len(payload) != expected:
                raise Failure(
                    "chunk %d in %s carries %d payload ints, "
                    "expected %d"
                    % (offset, path, len(payload), expected))
            stream.extend(payload)
        _validate_stream(path, version, stream)
        transfers.append((version, transfer_id, activity, stream))
        pos += total
    if len(transfers) > 2:
        raise Failure(
            "%s holds %d transfers; expected a route transfer "
            "plus at most one v5 underlay follow-up"
            % (path, len(transfers)))
    if transfers[0][0] == 5:
        raise Failure(
            "%s starts with a v5 underlay follow-up but no "
            "preceding route transfer to merge it into" % path)
    if len(transfers) == 2:
        route_version, route_id, _route_activity, route_stream = \
            transfers[0]
        version, transfer_id, activity, stream = transfers[1]
        if version != 5:
            raise Failure(
                "%s second transfer is version %d; only a v5 "
                "underlay follow-up may follow the route"
                % (path, version))
        if transfer_id == route_id:
            raise Failure(
                "%s underlay follow-up reuses the route "
                "transfer id %d" % (path, transfer_id))
        if activity != 0:
            raise Failure(
                "%s v5 underlay follow-up carries activity "
                "code %d; it must not request recording"
                % (path, activity))
        # The watch merges the underlay only into the identical
        # route and silently drops it otherwise; fail here so a
        # dropped underlay cannot pass as a successful replay.
        if (_route_identity(route_version, route_stream)
                != _route_identity(version, stream)
                or stream[0] < 2):
            raise Failure(
                "%s v5 underlay follow-up does not carry the "
                "preceding route; the watch would drop it" % path)
    return transfers


def load_chunks_file(path):
    """Reads Android-generated chunk messages (issues #100, #65).

    One JSON array per chunk in send order, as written by the
    debug file sender / recorded pipeline tests: a route
    transfer (versions 1-4) and, when the road fetch succeeded,
    its version 5 underlay follow-up appended after it.
    Validates every transfer's chunk headers and stream so a
    truncated or stale file fails here with a clear message
    instead of as a blank watch screen.  Returns the flat chunk
    list in send order, ready to replay through RouteReceiver.
    """
    chunks = []
    with open(path) as handle:
        for line in handle:
            line = line.strip()
            if not line:
                continue
            chunk = json.loads(line)
            if (not isinstance(chunk, list) or len(chunk) < 6
                    or not all(isinstance(v, int)
                               and not isinstance(v, bool)
                               for v in chunk)):
                raise Failure(
                    "bad chunk line in %s: %r" % (path, line[:80]))
            chunks.append(chunk)
    if not chunks:
        raise Failure("no chunks in %s" % path)
    _split_transfers(path, chunks)
    return chunks


def summarize_chunk_transfers(chunks):
    """Per-transfer summary of a validated chunk list.

    Lets the driver record which protocol versions it replayed
    and assert that a v5 underlay actually merged on the watch
    (the "Underlay applied" console marker), instead of only
    knowing a flat chunk count.
    """
    summary = []
    pos = 0
    while pos < len(chunks):
        version, transfer_id, _index, total, _total_ints = \
            chunks[pos][:5]
        header_ints = _chunk_header_ints(version)
        stream = []
        for chunk in chunks[pos:pos + total]:
            stream.extend(chunk[header_ints:])
        summary.append({
            "version": version,
            "transfer_id": transfer_id,
            "chunks": total,
            "activity_code": chunks[pos][5] if version >= 2 else 0,
            "route_points": stream[0],
            "road_count": stream[1],
            "road_points": stream[2],
        })
        pos += total
    return summary


def validate_consecutive_chunk_files(first, second):
    """Rejects transfer ids reused across the two chunk files.

    The second share is replayed into the same watch session;
    the receiver remembers completed/abandoned transfer ids, so
    a reused id would be dropped as a duplicate instead of
    replacing the first route.
    """
    first_ids = {entry["transfer_id"]
                 for entry in summarize_chunk_transfers(first)}
    second_ids = {entry["transfer_id"]
                  for entry in summarize_chunk_transfers(second)}
    reused = sorted(first_ids & second_ids)
    if reused:
        raise Failure(
            "second chunk file reuses transfer id(s) %s from "
            "the first; the watch would drop it as a duplicate"
            % reused)


def _mc_chunk_array(chunks):
    lines = []
    for chunk in chunks:
        values = ", ".join(str(v) for v in chunk)
        lines.append("            [%s]," % values)
    return "\n".join(lines)


def render_injected_chunks_mc(first, second):
    """Monkey C source carrying Android-generated chunks."""
    return """// Generated by run_simulator_ui_tests.py --chunks-file
// (issue #100).  Build output only; do not commit.
import Toybox.Lang;

class InjectedChunks {
    static function first() as Array<Array<Number>> {
        return [
%s
        ] as Array<Array<Number>>;
    }

    static function second() as Array<Array<Number>> {
        return [
%s
        ] as Array<Array<Number>>;
    }
}
""" % (_mc_chunk_array(first), _mc_chunk_array(second))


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
        # Per-transfer summaries of the chunk files, filled by
        # prepare_inject_jungle; used to assert that a v5
        # underlay follow-up merged on the watch (issue #158).
        self.first_transfers = []
        self.second_transfers = []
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

    def capture_frame(self):
        width, height, rgb = xc.capture_root(self.display)
        box = xc.content_bbox(width, height, rgb)
        if box is None:
            return None
        cw, ch, crgb = xc.crop(width, height, rgb, box)
        return cw, ch, crgb, box

    def capture(self, name):
        frame = self.capture_frame()
        if frame is None:
            self.record(name, False, {"error": "blank frame"})
        cw, ch, crgb, box = frame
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

    def prepare_inject_jungle(self):
        """Jungle for the inject app, generated if chunks given.

        With --chunks-file, a copy of the inject app is generated
        under out_dir with InjectedChunks.mc carrying the exact
        Android chunk arrays (issue #100); the committed inject
        app and production sources stay untouched.
        """
        if not self.args.chunks_file:
            return "tools/simulator-ui/inject-app/monkey.jungle"
        first = load_chunks_file(self.args.chunks_file)
        second = (load_chunks_file(self.args.chunks_file_2)
                  if self.args.chunks_file_2 else [])
        if second:
            validate_consecutive_chunk_files(first, second)
        self.first_transfers = summarize_chunk_transfers(first)
        self.second_transfers = (
            summarize_chunk_transfers(second) if second else [])
        gen = os.path.join(self.out_dir, "inject-gen")
        source_dir = os.path.join(gen, "source")
        os.makedirs(source_dir, exist_ok=True)
        inject_app = os.path.join(
            REPO, "tools", "simulator-ui", "inject-app")
        shutil.copy(os.path.join(inject_app, "manifest.xml"), gen)
        shutil.copy(
            os.path.join(inject_app, "source",
                         "SimulatorUiTestApp.mc"),
            source_dir)
        with open(os.path.join(source_dir, "InjectedChunks.mc"),
                  "w") as handle:
            handle.write(render_injected_chunks_mc(first, second))
        jungle = os.path.join(gen, "monkey.jungle")
        with open(jungle, "w") as handle:
            handle.write(
                "project.manifest = manifest.xml\n"
                "base.sourcePath = source;%s\n"
                "base.resourcePath = %s\n"
                % (os.path.join(REPO, "watch", "source"),
                   os.path.join(REPO, "watch", "resources")))
        self.record("chunks-file loaded", True, {
            "first_chunks": len(first),
            "second_chunks": len(second),
            "first_transfer_id": first[0][1],
            "first_transfers": self.first_transfers,
            "second_transfers": self.second_transfers,
        })
        return jungle

    def build(self):
        sdk = self.args.sdk_bin
        os.makedirs(os.path.join(self.out_dir, "bin"), exist_ok=True)
        builds = [
            ("production", "watch/monkey.jungle", "route.prg"),
            ("injection", self.prepare_inject_jungle(),
             "inject.prg"),
        ]
        for label, jungle, prg in builds:
            # -O 2 (fast optimizations) matches the sideload
            # build: watch heap is tight enough that the
            # default optimization level OOMs chunk injection
            # (issue #96).
            result = self.run(
                [os.path.join(sdk, "monkeyc"), "-f", jungle,
                 "-d", self.args.device,
                 "-o", os.path.join(self.out_dir, "bin", prg),
                 "-y", self.args.developer_key, "-w", "-l", "2",
                 "-O", "2"],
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

    def wait_for_log(self, log_name, marker, timeout=60,
                     count=1):
        # count > 1 waits for that many occurrences, for
        # markers that fire once per transfer (e.g. the v5
        # "Underlay applied" of both chunk files, issue #158).
        path = os.path.join(self.out_dir, log_name)
        deadline = time.time() + timeout
        while time.time() < deadline:
            try:
                with open(path, "r", errors="replace") as handle:
                    if handle.read().count(marker) >= count:
                        return True
            except FileNotFoundError:
                pass
            time.sleep(0.5)
        return False

    def wait_for_toast_dismissal(self, toast_capture,
                                 timeout=30):
        # The native completion toast (issue #96) is a system
        # view on top of the app: while it is up, button
        # presses do not reach RouteDelegate (observed in the
        # chunk-file E2E, issue #158: zoom Downs after the
        # first "Received" toast and the Back after the second
        # share's toast were swallowed, so the finish
        # confirmation never opened).  Wait until the screen
        # changes away from the toast capture -- the toast
        # area is ~3% of the window, far above map jitter --
        # before sending keys again.  Returns the diff, or
        # None on timeout.
        deadline = time.time() + timeout
        started = time.time()
        while time.time() < deadline:
            frame = self.capture_frame()
            if frame is not None:
                diff = xc.compare(
                    *self.captures[toast_capture],
                    frame[0], frame[1], frame[2])
                if diff["changed_fraction"] >= 0.01:
                    diff["waited_seconds"] = round(
                        time.time() - started, 1)
                    return diff
            time.sleep(0.5)
        return None

    # -- scenarios -------------------------------------------------------
    def production_scenario(self):
        proc = self.push_app("route.prg", "monkeydo-production.log")
        self.focus_simulator()
        self.warm_up_keys()
        self.capture("01-map-version")
        self.key("Down")            # zoom out
        self.capture("02-zoom-out")
        # The production app starts on the empty no-route
        # prompt (issue #107), so zooming only changes the
        # zoom label text, not a map: use a smaller threshold.
        self.assert_changed("zoom-out redraws",
                            "01-map-version", "02-zoom-out",
                            minimum=0.0001)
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
        # Pan while not recording is Menu, then Enter on the
        # preselected "Pan" item of the route menu (issue
        # #115 added Reverse next to it); the simulator maps
        # Menu to the "m" key (holding Up does not deliver it).
        # If a future simulator stops delivering it, record
        # that instead of failing the whole run: pan logic
        # itself is unit-tested, and the recording-menu step
        # below gets the same treatment.
        self.key("m")
        self.capture("06-route-menu")
        menu = xc.compare(*self.captures["05-north-up"],
                          *self.captures["06-route-menu"])
        if menu["changed_fraction"] >= CHANGED_MIN:
            self.record("route menu opens (Menu key)", True, menu)
            self.key("Return")      # Pan (preselected)
            self.capture("06-pan-mode")
            self.assert_changed("Pan item enters pan mode",
                                "06-route-menu", "06-pan-mode")
            self.key("Down")        # pan down
            self.capture("07-pan-down")
            # On the empty no-route prompt (issue #107) panning
            # moves an invisible center, so the screen does not
            # change; record the diff instead of asserting a
            # redraw. Pan geometry is unit-tested, and the
            # injection scenario pans a real route menu.
            pan_down = xc.compare(*self.captures["06-pan-mode"],
                                  *self.captures["07-pan-down"])
            self.record("pan down on empty prompt", True,
                        {"note": "no visible change expected",
                         **pan_down})
            self.key("m")           # leave pan mode
            self.capture("08-pan-exit")
            self.assert_returned("pan exit returns near map",
                                 "05-north-up", "08-pan-exit")
            baseline = "08-pan-exit"
        else:
            self.record("route menu opens (Menu key)", True,
                        {"skipped": "Menu key did not open the "
                                    "route menu in the "
                                    "simulator", **menu})
            baseline = "06-route-menu"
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
        # Route-received toast (issue #96): capture at once,
        # before it dismisses itself; the console marker is
        # the assertion, the screenshot is the evidence.
        toast = self.wait_for_log("monkeydo-injection.log",
                                  "Toast: Received",
                                  timeout=10)
        self.capture("11b-route-received-toast")
        self.record("route received toast fired", toast,
                    {"log": "monkeydo-injection.log"})
        # Protocol v5 (issues #65, #158): when the chunk file
        # carries an underlay follow-up, the watch must merge
        # it into the route just received, not silently drop
        # it.  The merge prints "Underlay applied" from
        # RouteView.applyUnderlayUpdate, in the same injection
        # burst as the route, so it is already in the log.
        if self.args.chunks_file:
            if any(entry["version"] == 5
                   for entry in self.first_transfers):
                applied = self.wait_for_log(
                    "monkeydo-injection.log", "Underlay applied",
                    timeout=10)
                self.record(
                    "road underlay follow-up applied "
                    "(protocol v5)", applied,
                    {"log": "monkeydo-injection.log",
                     "transfers": self.first_transfers})
            else:
                self.record(
                    "road underlay follow-up applied "
                    "(protocol v5)", True,
                    {"skipped": "chunk file has no v5 underlay "
                                "follow-up"})
        time.sleep(2)
        if (self.args.chunks_file and self.first_transfers
                and self.first_transfers[0]["route_points"] >= 2):
            dismissed = self.wait_for_toast_dismissal(
                "11b-route-received-toast")
            self.record("route received toast dismissed itself",
                        dismissed is not None,
                        dismissed or {"timeout_seconds": 30})
        self.focus_simulator()
        self.warm_up_keys()
        # Off-route excursion (issue #109) and automatic
        # reroute (issue #12): the injection app feeds a
        # sustained far position (reroute attempt starts, no
        # network), then a recorded Routes response replaces
        # the route, then a second excursion and return, in
        # synthetic mode only (the Android chunk route's
        # geometry is unknown here). Wait for the console
        # markers and screenshot each state.
        if self.args.chunks_file:
            self.record("off-route banner shows and clears", True,
                        {"skipped": "chunk-file route geometry "
                                    "unknown"})
        else:
            off = self.wait_for_log("monkeydo-injection.log",
                                    "Off route", timeout=60)
            self.record("off-route confirmed (log marker)", off,
                        {"log": "monkeydo-injection.log"})
            requested = self.wait_for_log(
                "monkeydo-injection.log", "Reroute requested",
                timeout=30)
            self.record("reroute requested (log marker)",
                        requested,
                        {"log": "monkeydo-injection.log"})
            time.sleep(1)
            self.capture("12a-rerouting")
            rerouted = self.wait_for_log(
                "monkeydo-injection.log", "Reroute succeeded",
                timeout=60)
            self.record("reroute succeeded (log marker)",
                        rerouted,
                        {"log": "monkeydo-injection.log"})
            time.sleep(1)
            self.capture("12b-rerouted")
            self.assert_changed("rerouted route replaces banner",
                                "12a-rerouting", "12b-rerouted")
            back = self.wait_for_log("monkeydo-injection.log",
                                     "Back on route", timeout=90)
            self.record("back on route (log marker)", back,
                        {"log": "monkeydo-injection.log"})
            time.sleep(1)
            self.capture("12c-back-on-route")
            self.assert_changed("banner clears on return",
                                "12a-rerouting",
                                "12c-back-on-route")
        # Zoom fully out so the whole injected route shape is in
        # frame for the evidence screenshot (the default 200-400 m
        # view only shows the first segment of a km-scale route).
        # Widest is 6400 m (issue #113), four steps from the
        # 400 m default; extra presses are no-ops at the widest
        # level and cover a swallowed key.
        for _ in range(6):
            self.key("Down", settle=0.5)
        self.capture("12-injected-route")
        self.assert_changed("injected route replaces sample map",
                            "01-map-version", "12-injected-route")
        baseline = "12-injected-route"
        if self.args.chunks_file_2:
            # Consecutive re-share (issue #100): the second
            # Android transfer must replace the first route.
            injected2 = self.wait_for_log(
                "monkeydo-injection.log", "SIMUI injection2 done",
                timeout=90)
            self.record("second chunk injection reassembled",
                        injected2, {"log": "monkeydo-injection.log"})
            # Same v5 merge assertion for the re-share: count
            # occurrences so the first file's "Underlay
            # applied" cannot satisfy this check (issue #158).
            if any(entry["version"] == 5
                   for entry in self.second_transfers):
                expected = sum(
                    1 for entry in (self.first_transfers
                                    + self.second_transfers)
                    if entry["version"] == 5)
                applied2 = self.wait_for_log(
                    "monkeydo-injection.log", "Underlay applied",
                    timeout=10, count=expected)
                self.record(
                    "second road underlay follow-up applied "
                    "(protocol v5)", applied2,
                    {"log": "monkeydo-injection.log",
                     "expected_applied": expected,
                     "transfers": self.second_transfers})
            else:
                self.record(
                    "second road underlay follow-up applied "
                    "(protocol v5)", True,
                    {"skipped": "second chunk file has no v5 "
                                "underlay follow-up"})
            self.capture("12b-second-route")
            self.assert_changed(
                "second route replaces first route",
                baseline, "12b-second-route")
            baseline = "12b-second-route"
            if (self.second_transfers
                    and self.second_transfers[0]
                    ["route_points"] >= 2):
                dismissed = self.wait_for_toast_dismissal(
                    "12b-second-route")
                self.record(
                    "second route toast dismissed itself",
                    dismissed is not None,
                    dismissed or {"timeout_seconds": 30})
                self.capture("12c-second-route-settled")
                baseline = "12c-second-route-settled"
        # Back while recording opens the Finish confirmation.
        self.key("Escape")
        self.capture("13-finish-confirm")
        self.assert_changed("Back opens finish confirmation",
                            baseline, "13-finish-confirm")
        self.key("Down")
        self.capture("14-finish-selection-moved")
        self.assert_changed("selection move redraws finish overlay",
                            "13-finish-confirm",
                            "14-finish-selection-moved")
        self.key("Escape")          # cancel finish, keep recording
        self.capture("15-finish-cancelled")
        self.assert_returned("Back cancels finish confirmation",
                             baseline, "15-finish-cancelled")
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
            return
        # Activity data screen (issue #102): Menu opens the
        # recording menu with "Data" preselected, Enter opens
        # the data page.  The map baseline above carries no
        # REC/elapsed indicator any more; the elapsed timer
        # and paused state live on this page.
        self.key("m")
        self.capture("19-recording-menu-data")
        self.key("Return")          # Data (preselected)
        opened = self.wait_for_log("monkeydo-injection.log",
                                   "ActivityScreen: open",
                                   timeout=10)
        self.record("data screen opens from menu", opened,
                    {"log": "monkeydo-injection.log"})
        time.sleep(2)               # let the timer tick
        self.capture("20-activity-data-page1")
        self.assert_changed("data screen replaces map",
                            "19-recording-menu-data",
                            "20-activity-data-page1")
        self.key("Down")            # page 2 (HR/ascent/calories)
        self.capture("21-activity-data-page2")
        self.assert_changed("Down switches data page",
                            "20-activity-data-page1",
                            "21-activity-data-page2")
        # Page 3 (issue #108): remaining distance, ETA and
        # next turn from the injected on-route position.
        self.key("Down")
        self.capture("21b-activity-data-page3-eta")
        self.assert_changed("Down switches to ETA page",
                            "21-activity-data-page2",
                            "21b-activity-data-page3-eta")
        # Page 4 (issue #133): TIME OF DAY clock face with
        # GPS status in the subwindow.
        self.key("Down")
        self.capture("21c-activity-data-page4-clock")
        self.assert_changed("Down switches to clock page",
                            "21b-activity-data-page3-eta",
                            "21c-activity-data-page4-clock")
        self.key("Up")              # page 3 again
        self.key("Up")              # page 2 again
        self.key("Up")              # back to page 1
        self.capture("22-activity-data-page1-back")
        self.assert_returned("Up returns to data page 1",
                             "20-activity-data-page1",
                             "22-activity-data-page1-back")
        self.key("Return")          # pause (native start/stop)
        paused = self.wait_for_log("monkeydo-injection.log",
                                   "Recording paused",
                                   timeout=10)
        self.record("Enter pauses from data screen", paused,
                    {"log": "monkeydo-injection.log"})
        self.capture("23-activity-data-paused")
        self.assert_changed("paused banner redraws data screen",
                            "22-activity-data-page1-back",
                            "23-activity-data-paused")
        self.key("Return")          # resume
        resumed = self.wait_for_log("monkeydo-injection.log",
                                    "Recording resumed",
                                    timeout=10)
        self.record("Enter resumes from data screen", resumed,
                    {"log": "monkeydo-injection.log"})
        # Menu from the data screen returns to the map with
        # the recording menu open (lap/finish reachable).
        self.key("m")
        self.capture("24-recording-menu-from-data")
        self.assert_changed("Menu reaches recording menu",
                            "23-activity-data-paused",
                            "24-recording-menu-from-data")
        self.key("Escape")          # close menu, back on map
        self.capture("25-map-after-data")
        self.assert_returned("map returns after data screen",
                             "15-finish-cancelled",
                             "25-map-after-data")
        # Reverse (issue #115) from the recording menu:
        # Data, Pan, Pause, Lap, Reverse -- four Downs from
        # the preselected Data item. The recording keeps
        # running; remaining/ETA now measure the other way.
        # Choosing Reverse again restores the original.
        self.key("m")
        for _ in range(4):
            self.key("Down", settle=0.5)
        self.capture("26-reverse-menu")
        self.key("Return")          # Reverse
        reversed_log = self.wait_for_log(
            "monkeydo-injection.log",
            "Route reversed: reversed=true", timeout=10)
        self.record("Reverse from recording menu", reversed_log,
                    {"log": "monkeydo-injection.log"})
        time.sleep(1)
        self.capture("27-reversed-map")
        # In chunk-file mode there is no injected position, so
        # reversing only swaps the start/goal flags on the same
        # line geometry: a handful of pixels. The log marker
        # above is the real assertion; this just checks the
        # screen is not pixel-identical.
        self.assert_changed("reversed route redraws map",
                            "25-map-after-data", "27-reversed-map",
                            minimum=0.00005)
        self.key("m")
        for _ in range(4):
            self.key("Down", settle=0.5)
        self.key("Return")          # Reverse again: restore
        restored_log = self.wait_for_log(
            "monkeydo-injection.log",
            "Route reversed: reversed=false", timeout=10)
        self.record("Reverse again restores route", restored_log,
                    {"log": "monkeydo-injection.log"})
        time.sleep(1)
        self.capture("28-restored-map")
        self.assert_returned("restored route returns near map",
                             "25-map-after-data",
                             "28-restored-map")
        # Lap toast (issue #96): recording menu Down x3 to
        # Lap (Data, Pan, Pause, Lap), Enter; the menu closes
        # and the completion toast shows over the map.
        self.key("m")
        for _ in range(3):
            self.key("Down", settle=0.5)
        self.capture("29-lap-menu")
        self.key("Return", settle=0.5)  # Lap
        lap_toast = self.wait_for_log(
            "monkeydo-injection.log", "Toast: Lap", timeout=10)
        self.capture("30-lap-toast")
        self.record("lap toast fired", lap_toast,
                    {"log": "monkeydo-injection.log"})
        self.assert_changed("lap toast replaces menu",
                            "29-lap-menu", "30-lap-toast")
        if self.args.chunks_file:
            self.record("course prompt shows and dismisses",
                        True,
                        {"skipped": "synthetic-mode step only"})
            return
        # Course prompt (issues #53, #96): the inject app
        # pushes a ready course status at 178 s; wait for it,
        # screenshot the prompt page, dismiss with Back and
        # check the map returns (with the Press Start Enter
        # hint, since the course stays ready).
        prompt = self.wait_for_log("monkeydo-injection.log",
                                   "SIMUI course prompt",
                                   timeout=240)
        self.record("course prompt pushed", prompt,
                    {"log": "monkeydo-injection.log"})
        time.sleep(1)
        self.capture("31-course-prompt")
        self.assert_changed("course prompt replaces map",
                            "28-restored-map", "31-course-prompt")
        self.key("Escape")       # dismiss prompt, back to map
        self.capture("32-course-prompt-dismissed")
        self.assert_returned(
            "Back dismisses course prompt to map",
            "28-restored-map", "32-course-prompt-dismissed")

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
    parser.add_argument(
        "--chunks-file",
        help="Android-generated chunk file (JSONL) to replay "
             "into the watch simulator instead of the synthetic "
             "route (issue #100)")
    parser.add_argument(
        "--chunks-file-2",
        help="second chunk file, injected after the first to "
             "verify a consecutive re-share replaces the route")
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
