// Chunk messages generated from an Android payload file
// (issue #100).  The committed default is empty, which makes
// SimulatorUiTestApp fall back to its built-in synthetic route.
// run_simulator_ui_tests.py --chunks-file replaces this file in
// a generated copy of the inject app with the exact chunk
// arrays the Android side produced, so the watch simulator
// replays real phone output through RouteReceiver.  Never
// commit a generated version: it is build output, not source.
import Toybox.Lang;

class InjectedChunks {
    static function first() as Array<Array<Number>> {
        return [] as Array<Array<Number>>;
    }

    static function second() as Array<Array<Number>> {
        return [] as Array<Array<Number>>;
    }
}
