package nl.beargineers.platform.ftc.sim

import fi.iki.elonen.NanoHTTPD
import fi.iki.elonen.NanoHTTPD.IHTTPSession
import fi.iki.elonen.NanoHTTPD.Response
import fi.iki.elonen.NanoHTTPD.Response.Status
import nl.beargineers.platform.ftc.GraphsPage
import nl.beargineers.platform.ftc.SettingsPage
import org.firstinspires.ftc.robotcore.internal.webserver.WebHandler
import java.util.Locale

/**
 * The simulator's Driver Station, in the browser: pick the robot configuration and an opmode, then INIT, START and
 * STOP, with the Driver Station's lines and the field view next to them. Gamepads plugged into the computer are gamepads
 * 1 and 2, as the browser reads them; the keyboard is gamepad 1 too. An autonomous stops after its 30 s, and queues the
 * TeleOp it names, as the Driver Station does. With a season's field, it shows what the season says about it, like the
 * score, and puts the field back as at the start of a match.
 */
internal object DriverStationPage {
    const val PATH = "/bear/driverstation"
    const val STATE_PATH = "/bear/driverstation/state"
    const val INIT_PATH = "/bear/driverstation/init"
    const val START_PATH = "/bear/driverstation/start"
    const val STOP_PATH = "/bear/driverstation/stop"
    const val GAMEPAD_PATH = "/bear/driverstation/gamepad"
    const val RESET_PATH = "/bear/driverstation/reset"

    fun register(pages: SimulatorPages, simulator: Simulator) {
        pages.register(PATH, WebHandler { respond(Status.OK, "text/html; charset=UTF-8", html()) })
        pages.register(STATE_PATH, WebHandler { respond(Status.OK, "application/json; charset=UTF-8", state(simulator)) })
        pages.register(INIT_PATH, WebHandler { session -> post(session) { init(simulator, session) } })
        pages.register(START_PATH, WebHandler { session ->
            post(session) { if (simulator.start()) ok() else text(Status.CONFLICT, "Press INIT first\n") }
        })
        pages.register(STOP_PATH, WebHandler { session -> post(session) { simulator.stop().let { ok() } } })
        pages.register(GAMEPAD_PATH, WebHandler { session -> post(session) { gamepad(simulator, session) } })
        pages.register(RESET_PATH, WebHandler { session -> post(session) { simulator.resetField().let { ok() } } })
    }

    private fun init(simulator: Simulator, session: IHTTPSession): Response {
        val name = session.parameters["opmode"]?.firstOrNull()
        val opMode = simulator.opModes.firstOrNull { it.name == name } ?: return text(Status.NOT_FOUND, "No opmode '$name'\n")
        session.parameters["robot"]?.firstOrNull()?.let { simulator.pickRobotConfiguration(it.ifEmpty { null }) }
        return if (simulator.init(opMode)) ok() else text(Status.CONFLICT, "Stop the opmode first\n")
    }

    // A gamepad as the page reads it: n, 1 or 2; b, a 0 or 1 for each button; a, its sticks and triggers
    private fun gamepad(simulator: Simulator, session: IHTTPSession): Response {
        val index = (session.parameters["n"]?.firstOrNull()?.toIntOrNull() ?: 1) - 1
        if (index !in 0..1) return text(Status.BAD_REQUEST, "Gamepad 1 or 2\n")
        val buttons = session.parameters["b"]?.firstOrNull().orEmpty()
        val axes = session.parameters["a"]?.firstOrNull().orEmpty().split(',').mapNotNull { it.toFloatOrNull() }
        simulator.updateGamepad(index, { buttons.getOrNull(it) == '1' }, axes)
        return ok()
    }

    /** What the page polls for: the Driver Station's state, the opmodes and the robot configurations to pick from */
    fun state(simulator: Simulator): String {
        val status = simulator.status()
        val json = GraphsPage::json
        return buildString {
            append("{\"state\":").append(json(status.state.name))
            append(",\"opmode\":").append(status.opMode?.let { json(it.name) } ?: "null")
            append(",\"autonomous\":").append(status.opMode?.autonomous == true)
            append(",\"seconds\":").append(String.format(Locale.US, "%.1f", status.seconds))
            append(",\"remaining\":").append(status.remaining?.let { String.format(Locale.US, "%.1f", it) } ?: "null")
            append(",\"failure\":").append(status.failure?.let(json) ?: "null")
            append(",\"selected\":").append(simulator.selected?.let { json(it.name) } ?: "null")
            append(",\"robot\":").append(simulator.robotConfiguration?.let(json) ?: "null")
            append(",\"season\":").append(simulator.hasSeason)
            append(",\"arena\":").append(simulator.fieldStatus?.let(json) ?: "null")
            append(",\"robots\":[").append(simulator.robotConfigurations.joinToString(",") { json(it) })
            append("],\"opmodes\":[")
            simulator.opModes.joinTo(this, ",") { "{\"name\":${json(it.name)},\"autonomous\":${it.autonomous}}" }
            append("]}")
        }
    }

    private fun post(session: IHTTPSession, answer: () -> Response): Response =
        if (session.method == NanoHTTPD.Method.POST) answer() else text(Status.METHOD_NOT_ALLOWED, "POST it\n")

    private fun ok() = text(Status.OK, "OK\n")

    private fun text(status: Status, text: String) = respond(status, "text/plain; charset=UTF-8", text)

    private fun respond(status: Status, type: String, body: String): Response = NanoHTTPD.newFixedLengthResponse(status, type, body)

    fun html(): String = """
        |<!DOCTYPE html>
        |<html lang="en">
        |<head>
        |<meta charset="utf-8">
        |<meta name="viewport" content="width=device-width, initial-scale=1">
        |<title>Driver Station</title>
        |<style>
        |${SettingsPage.STYLE}
        |${GraphsPage.FIELD_STYLE}
        |.big { font-size: 17px; padding: 10px 22px; min-width: 90px; }
        |#status { font-weight: 600; }
        |#arena { white-space: pre-line; }
        |#keys { width: auto; }
        |#keys td:first-child { font-family: ui-monospace, Menlo, monospace; white-space: nowrap; }
        |</style>
        |</head>
        |<body>
        |${SettingsPage.nav(PATH)}
        |<h1>Driver Station</h1>
        |<div class="row">
        |  <label id="robot-label">Robot configuration <select id="robot"></select></label>
        |  <label>Opmode <select id="opmode"></select></label>
        |</div>
        |<div class="row">
        |  <button id="init" class="big" type="button">INIT</button>
        |  <button id="start" class="big" type="button">START</button>
        |  <button id="stop" class="big" type="button">STOP</button>
        |  <span id="status"></span>
        |  <button id="reset" type="button" hidden>Reset field</button>
        |</div>
        |<p id="failure" class="bad"></p>
        |<p id="arena"></p>
        |<div id="top">
        |  <canvas id="field" hidden></canvas>
        |  <div id="station"><h2>Telemetry</h2><pre id="lines"></pre></div>
        |</div>
        |<h2>Gamepads</h2>
        |<p id="pads" class="muted"></p>
        |<p class="muted">A gamepad plugged into this computer shows up once you press one of its buttons with this page open.
        |A Logitech F310 needs the switch underneath on D: on X, a Mac doesn't see it at all. Switch it back to X for the
        |Driver Hub. The keyboard is gamepad 1 too, while this page has the focus:</p>
        |<table id="keys">
        |<tr><td>W A S D</td><td>left stick</td></tr>
        |<tr><td>Q E</td><td>right stick left and right: turning</td></tr>
        |<tr><td>arrow keys</td><td>dpad, like the INIT menu's</td></tr>
        |<tr><td>I J K L</td><td>Y, X, A, B, laid out as on a gamepad</td></tr>
        |<tr><td>U O</td><td>left and right bumper</td></tr>
        |<tr><td>Backspace, Enter</td><td>back, start</td></tr>
        |</table>
        |<script>
        |$SCRIPT
        |</script>
        |</body>
        |</html>
    """.trimMargin()

    private val SCRIPT = """
        const robotEl = document.getElementById('robot');
        const opmodeEl = document.getElementById('opmode');
        const initEl = document.getElementById('init');
        const startEl = document.getElementById('start');
        const stopEl = document.getElementById('stop');
        const statusEl = document.getElementById('status');
        const failureEl = document.getElementById('failure');
        const linesEl = document.getElementById('lines');
        const fieldEl = document.getElementById('field');
        const padsEl = document.getElementById('pads');
        const resetEl = document.getElementById('reset');
        const arenaEl = document.getElementById('arena');
        let opmodesShown = '', robotsShown = '', selectedShown = null, run = null, now = 0, field = null, track = [];

        async function post(path) {
          const response = await fetch(path, { method: 'POST' });
          failureEl.textContent = response.ok ? '' : await response.text();
        }
        initEl.onclick = () => post('$INIT_PATH?opmode=' + encodeURIComponent(opmodeEl.value) + '&robot=' + encodeURIComponent(robotEl.value));
        startEl.onclick = () => post('$START_PATH');
        stopEl.onclick = () => post('$STOP_PATH');
        resetEl.onclick = () => { post('$RESET_PATH'); resetEl.blur(); };
        // Arrow keys are the dpad, not the next option
        for (const select of [robotEl, opmodeEl]) select.onchange = () => select.blur();

        function clock(seconds) {
          const whole = Math.floor(seconds);
          return Math.floor(whole / 60) + ':' + String(whole % 60).padStart(2, '0');
        }

        function option(parent, text) {
          const el = document.createElement('option');
          el.textContent = text;
          parent.append(el);
        }

        async function pollState() {
          try {
            const s = await (await fetch('$STATE_PATH', { cache: 'no-store' })).json();
            const opmodes = JSON.stringify(s.opmodes);
            if (opmodes !== opmodesShown) {
              opmodesShown = opmodes;
              opmodeEl.textContent = '';
              for (const [label, autonomous] of [['TeleOp', false], ['Autonomous', true]]) {
                const group = document.createElement('optgroup');
                group.label = label;
                for (const o of s.opmodes) if (o.autonomous === autonomous) option(group, o.name);
                if (group.children.length > 0) opmodeEl.append(group);
              }
            }
            const robots = JSON.stringify(s.robots);
            if (robots !== robotsShown) {
              robotsShown = robots;
              robotEl.textContent = '';
              for (const r of s.robots) option(robotEl, r);
              document.getElementById('robot-label').hidden = s.robots.length === 0;
            }
            if (s.robot !== null && document.activeElement !== robotEl) robotEl.value = s.robot;
            // The opmode to INIT next: the last one, or the TeleOp an autonomous queued
            if (s.selected !== selectedShown) {
              selectedShown = s.selected;
              if (s.selected !== null) opmodeEl.value = s.selected;
            }
            const active = s.state !== 'STOPPED';
            initEl.disabled = active || !opmodeEl.value;
            startEl.disabled = s.state !== 'INIT';
            stopEl.disabled = !active;
            robotEl.disabled = active;
            opmodeEl.disabled = active;
            statusEl.textContent =
              s.state === 'INIT' ? 'INIT: ' + s.opmode + ', ' + clock(s.seconds) :
              s.state === 'RUNNING' ? s.opmode + ': ' + clock(s.seconds) + (s.remaining === null ? '' : ', ' + clock(s.remaining) + ' left') :
              s.opmode ? s.opmode + ' stopped' : 'Pick an opmode, then INIT';
            if (s.failure) failureEl.textContent = 'The opmode failed: ' + s.failure;
            resetEl.hidden = !s.season;
            arenaEl.textContent = s.arena || '';
          } catch (e) {
            statusEl.textContent = 'Not connected to the simulator';
          }
          setTimeout(pollState, 200);
        }

        // The Driver Station lines and the field view, from the graphs page's data, without its graphs
        async function pollData() {
          try {
            const d = await (await fetch('${GraphsPage.DATA_PATH}?since=9007199254740991', { cache: 'no-store' })).json();
            if (d.run !== run) {
              run = d.run;
              track = [];
            }
            now = d.time;
            field = d.field || null;
            await fieldLayout(field);
            if (field && field.robot) {
              track.push([now, field.robot.x, field.robot.y]);
              track = track.filter(p => p[0] >= now - 60);
            }
            linesEl.textContent = d.lines.join('\n');
            drawField(fieldEl, field, track, now, 20);
          } catch (e) {
          }
          setTimeout(pollData, 100);
        }

        // Gamepads in the browser's standard layout: buttons A, B, X, Y, bumpers, triggers, back, start, stick
        // buttons, dpad up, down, left, right, guide; the keyboard is gamepad 1 too
        const BUTTONS = 17;
        const KEYS = { KeyK: 0, KeyL: 1, KeyJ: 2, KeyI: 3, KeyU: 4, KeyO: 5, Backspace: 8, Enter: 9,
                       ArrowUp: 12, ArrowDown: 13, ArrowLeft: 14, ArrowRight: 15 };
        const STICK_KEYS = ['KeyW', 'KeyA', 'KeyS', 'KeyD', 'KeyQ', 'KeyE'];
        // Keys held down, and keys pressed since the gamepads were last sent: a tap between two sends still counts
        const held = new Set();
        const tapped = new Set();
        document.addEventListener('keydown', e => {
          if (e.target.tagName === 'SELECT' || e.metaKey || e.ctrlKey || e.altKey) return;
          if (e.code in KEYS || STICK_KEYS.includes(e.code)) {
            held.add(e.code);
            tapped.add(e.code);
            e.preventDefault();
          }
        });
        document.addEventListener('keyup', e => held.delete(e.code));
        window.addEventListener('blur', () => held.clear());
        const down = code => held.has(code) || tapped.has(code);

        function resting() {
          return { buttons: new Array(BUTTONS).fill(false), axes: [0, 0, 0, 0, 0, 0] };
        }

        function keyboard() {
          const state = resting();
          for (const [code, i] of Object.entries(KEYS)) if (down(code)) state.buttons[i] = true;
          const axis = (minus, plus) => (down(plus) ? 1 : 0) - (down(minus) ? 1 : 0);
          // Up on a stick is negative, as the SDK has it
          state.axes = [axis('KeyA', 'KeyD'), axis('KeyW', 'KeyS'), axis('KeyQ', 'KeyE'), 0, 0, 0];
          return state;
        }

        function read(pad) {
          const state = resting();
          pad.buttons.forEach((b, i) => { if (i < BUTTONS) state.buttons[i] = b.pressed; });
          const value = i => pad.buttons[i] ? pad.buttons[i].value : 0;
          state.axes = [pad.axes[0] || 0, pad.axes[1] || 0, pad.axes[2] || 0, pad.axes[3] || 0, value(6), value(7)];
          return state;
        }

        const sent = ['', ''];
        let keptAlive = 0;
        function sendGamepads() {
          const pads = Array.from(navigator.getGamepads ? navigator.getGamepads() : []).filter(p => p && p.connected);
          const first = pads[0] ? read(pads[0]) : resting();
          const keys = keyboard();
          tapped.clear();
          first.buttons = first.buttons.map((b, i) => b || keys.buttons[i]);
          first.axes = first.axes.map((a, i) => Math.abs(keys.axes[i]) > Math.abs(a) ? keys.axes[i] : a);
          const states = [first, pads[1] ? read(pads[1]) : null];
          // What changed, and everything a few times a second: the simulator lets go of gamepads it stops hearing from
          const time = Date.now();
          const keepAlive = time - keptAlive > 250;
          if (keepAlive) keptAlive = time;
          states.forEach((state, i) => {
            if (!state) return;
            const query = 'n=' + (i + 1) + '&b=' + state.buttons.map(b => b ? 1 : 0).join('') +
              '&a=' + state.axes.map(a => a.toFixed(3)).join(',');
            if (query !== sent[i] || keepAlive) {
              sent[i] = query;
              fetch('$GAMEPAD_PATH?' + query, { method: 'POST' }).catch(() => {});
            }
          });
          const name = pad => pad.id + (pad.mapping === 'standard' ? '' : ' (not in the standard layout: buttons may be mixed up)');
          padsEl.textContent = 'Gamepad 1: ' + (pads[0] ? name(pads[0]) + ', and the keyboard' : 'the keyboard') +
            ' · Gamepad 2: ' + (pads[1] ? name(pads[1]) : 'none');
        }

        pollState();
        pollData();
        setInterval(sendGamepads, 20);
    """.trimIndent() + "\n" + GraphsPage.FIELD_SCRIPT
}
