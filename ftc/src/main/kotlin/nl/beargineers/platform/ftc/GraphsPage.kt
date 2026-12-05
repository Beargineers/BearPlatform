package nl.beargineers.platform.ftc

import nl.beargineers.platform.config.Config
import nl.beargineers.platform.geometry.FieldDirection
import nl.beargineers.platform.geometry.Pose
import nl.beargineers.platform.input.RemoteCommands
import nl.beargineers.platform.telemetry.FieldDrawing
import nl.beargineers.platform.telemetry.RobotTelemetry
import nl.beargineers.platform.tuning.TuningSession
import nl.beargineers.platform.units.inch
import java.util.Locale
import kotlin.time.DurationUnit

/** The telemetry of the opmode running now, or of the last one, for the graphs page */
internal object LiveTelemetry {
    @Volatile
    var current: RobotTelemetry? = null
        private set

    /** Counts opmode runs, so the page knows when to start its graphs over */
    @Volatile
    var run = 0
        private set

    @Volatile
    var running = false

    /** The commands the opmode offers; none are, once it stops */
    @Volatile
    var commands: RemoteCommands? = null
        private set

    /** The tunings of the `Tune` opmode, while it runs */
    @Volatile
    var tunings: TuningSession? = null

    fun publish(telemetry: RobotTelemetry, commands: RemoteCommands) {
        current = telemetry
        this.commands = commands
        tunings = null
        run++
    }
}

/**
 * Live graphs of what code records with `graph(...)`, the Driver Station lines, and the field view, drawn in the
 * browser. No charting library: the page has to work offline, on the robot's WiFi.
 *
 * The field view shows the field as the audience sees it, with its tiles, and the robot on it where its localizer says
 * it is, the track it drove, where its follower drives to, and what code marks with `mark(...)`.
 */
internal object GraphsPage {
    const val PATH = "/bear/graphs"
    const val DATA_PATH = "/bear/graphs/data"
    const val LAYOUT_PATH = "/bear/graphs/layout"
    const val COMMAND_PATH = "/bear/command"
    const val APPLY_PATH = "/bear/tuning/apply"

    /**
     * What the page polls for: samples after [since], the Driver Station lines, what the field view draws, the commands
     * offered, the current time in seconds, and which opmode run it all belongs to. In the `Tune` opmode, also the
     * [tunings]' results.
     */
    fun data(
        telemetry: RobotTelemetry?,
        run: Int,
        running: Boolean,
        since: Long,
        commands: List<RemoteCommands.Status> = emptyList(),
        tunings: TuningSession? = null,
    ): String {
        val samples = telemetry?.samplesSince(since)
        val time = if (running) telemetry?.now?.toDouble(DurationUnit.SECONDS) else samples?.lastTime
        return buildString {
            append("{\"run\":").append(run)
            append(",\"running\":").append(running)
            append(",\"seq\":").append(samples?.seq ?: 0)
            append(",\"time\":").append(rounded(time ?: 0.0))
            append(",\"lines\":[")
            telemetry?.lines.orEmpty().joinTo(this, ",") { json(it) }
            append("]")
            val drawing = telemetry?.field
            val scene = RobotEnvironment.current.scene
            if (drawing != null || scene != null) append(",\"field\":").append(fieldJson(drawing, scene))
            append(",\"commands\":[")
            commands.joinTo(this, ",") {
                "{\"name\":${json(it.name)},\"started\":${it.started},\"finished\":${it.finished}}"
            }
            append("]")
            if (tunings != null) append(",\"tuning\":").append(tuningJson(tunings))
            append(",\"series\":{")
            samples?.series.orEmpty().entries.joinTo(this, ",") { (name, points) ->
                json(name) + ":[" + points.joinToString(",") { "[${rounded(it.time)},${it.value}]" } + "]"
            }
            append("}}")
        }
    }

    fun html(): String = """
        |<!DOCTYPE html>
        |<html lang="en">
        |<head>
        |<meta charset="utf-8">
        |<meta name="viewport" content="width=device-width, initial-scale=1">
        |<title>Robot graphs</title>
        |<style>
        |${SettingsPage.STYLE}
        |.chart { margin: 10px 0; }
        |.chart-head { display: flex; justify-content: space-between; font-size: 13px; }
        |.chart-head .value { font-family: ui-monospace, Menlo, monospace; }
        |canvas { display: block; width: 100%; height: 110px; border: 1px solid var(--line); border-radius: 6px; }
        |$FIELD_STYLE
        |.result { border: 1px solid var(--line); border-radius: 6px; padding: 8px 10px; margin: 8px 0; }
        |.result h3 { margin: 0 0 6px; font-size: 14px; }
        |.result table { border-collapse: collapse; font-size: 13px; }
        |.result td { padding: 1px 12px 1px 0; vertical-align: top; }
        |.result .settings { font: 13px/1.5 ui-monospace, Menlo, monospace; margin: 6px 0; white-space: pre-wrap; }
        |</style>
        |</head>
        |<body>
        |${SettingsPage.nav(PATH)}
        |<h1>Robot graphs</h1>
        |<div class="row">
        |  <button id="pause" type="button">Pause</button>
        |  <label>Last <select id="window"><option>5</option><option selected>20</option><option>60</option></select> s</label>
        |  <span id="status" class="muted"></span>
        |</div>
        |<div id="commands" class="row"></div>
        |<div id="tuning"></div>
        |<div id="top">
        |  <canvas id="field" hidden></canvas>
        |  <div id="station"><h2>Driver Station</h2><pre id="lines"></pre></div>
        |</div>
        |<div id="charts"></div>
        |<script>
        |$SCRIPT
        |</script>
        |</body>
        |</html>
    """.trimMargin()

    private fun rounded(seconds: Double) = Math.round(seconds * 1000) / 1000.0

    /**
     * The field view's drawing: the field's size and which way its x axis points, as the season's field says (with
     * none, x points away from the audience), then cm and degrees. With a season's layout, which field's it is: the
     * page gets the layout itself from [LAYOUT_PATH] once for each field, not with every poll. The [scene] is the
     * simulator's, see [RobotEnvironment.scene].
     */
    fun fieldJson(drawing: FieldDrawing?, scene: String? = null): String = buildString {
        val field = Config.field
        append("{\"half\":").append(tenths((field?.halfSize ?: DEFAULT_HALF_FIELD).inCm))
        append(",\"xAxis\":").append(json((field?.xAxis ?: FieldDirection.AWAY_FROM_AUDIENCE).name))
        if (field != null && field.layout.isNotEmpty()) append(",\"layout\":").append(System.identityHashCode(field))
        if (scene != null) append(",\"scene\":").append(scene)
        if (drawing == null) {
            append(",\"path\":[],\"marks\":[]}")
            return@buildString
        }
        drawing.robot?.let { robot ->
            append(",\"robot\":{").append(pose(robot.pose))
            append(",\"length\":").append(tenths(robot.length.inCm))
            append(",\"width\":").append(tenths(robot.width.inCm)).append('}')
        }
        append(",\"path\":[")
        drawing.path.joinTo(this, ",") { "{" + pose(it) + "}" }
        append("],\"marks\":[")
        drawing.marks.joinTo(this, ",") { mark ->
            "{\"label\":${json(mark.label)},\"x\":${tenths(mark.point.x.inCm)},\"y\":${tenths(mark.point.y.inCm)}" +
                ",\"h\":${mark.heading?.let { tenths(it.inDegrees) } ?: "null"}}"
        }
        append("]}")
    }

    /** The season's layout, `{"shapes":[...]}`: none without a season's field */
    fun layoutJson(): String =
        Config.field?.layout.orEmpty().joinToString(",", prefix = "{\"shapes\":[", postfix = "]}") { it.json() }

    private fun pose(pose: Pose) =
        "\"x\":${tenths(pose.x.inCm)},\"y\":${tenths(pose.y.inCm)},\"h\":${tenths(pose.heading.inDegrees)}"

    private fun tenths(value: Double) = String.format(Locale.US, "%.1f", value)

    /** From the center of an FTC field to its walls, when the season sets no field */
    private val DEFAULT_HALF_FIELD = 72.inch

    /** The running tuning, and the latest results of each, the newest first */
    fun tuningJson(session: TuningSession): String = buildString {
        append("{\"running\":").append(session.running?.let { json(it.title) } ?: "null")
        append(",\"results\":[")
        session.results.joinTo(this, ",") { result ->
            buildString {
                append("{\"title\":").append(json(result.tuning.title))
                append(",\"outcome\":").append(json(result.outcome.text))
                append(",\"summary\":").append(json(result.summary))
                append(",\"measurements\":[")
                result.measurements.joinTo(this, ",") { "[${json(it.label)},${it.value?.let(::json) ?: "null"}]" }
                append("],\"suggestions\":[")
                result.suggestions.joinTo(this, ",") {
                    "{\"key\":${json(it.key)},\"value\":${json(it.value)},\"current\":${it.current?.let(::json) ?: "null"}}"
                }
                append("],\"applied\":").append(result.applied).append('}')
            }
        }
        append("]}")
    }

    fun json(text: String): String = buildString {
        append('"')
        for (c in text) {
            when {
                c == '"' -> append("\\\"")
                c == '\\' -> append("\\\\")
                c == '\n' -> append("\\n")
                c == '\r' -> append("\\r")
                c == '\t' -> append("\\t")
                c < ' ' -> append(String.format("\\u%04x", c.code))
                else -> append(c)
            }
        }
        append('"')
    }

    /** The field view next to the Driver Station lines, `#field` and `#lines` in `#top`: for this page and the Driver Station page */
    internal const val FIELD_STYLE = "#lines { font: 13px/1.4 ui-monospace, Menlo, monospace; white-space: pre-wrap; margin: 0; }\n" +
        "#top { display: flex; flex-wrap: wrap; gap: 16px; align-items: flex-start; margin: 10px 0; }\n" +
        "#field { width: min(100%, 420px); height: auto; aspect-ratio: 1 / 1; border: none; }\n" +
        "#field[hidden] { display: none; }\n" +
        "#station { flex: 1 1 280px; min-width: 0; }\n" +
        "#station h2 { margin-top: 0; }"

    /**
     * Draws the field view, `drawField(canvas, field, track, now, span)`, from what [fieldJson] says, with the season's
     * layout, which `fieldLayout(field)` keeps: for this page, and the simulator's Driver Station page
     */
    internal val FIELD_SCRIPT = """
// Field directions as the audience sees them: [to the right, away from the audience]
const DIRECTIONS = {
  AWAY_FROM_AUDIENCE: [0, 1], TOWARD_AUDIENCE: [0, -1], AUDIENCE_LEFT: [-1, 0], AUDIENCE_RIGHT: [1, 0],
};
const MARK = '#e8590c';

// The season's layout, its zones and field elements, for the field [field] says: asked for once for each field, as it
// never changes. The pages wait for it before drawing.
let layoutOf = null, layoutShapes = [];
async function fieldLayout(field) {
  const key = field && field.layout;
  if (!key || key === layoutOf) return;
  try {
    layoutShapes = (await (await fetch('$LAYOUT_PATH', { cache: 'no-store' })).json()).shapes;
    layoutOf = key;
  } catch (e) {
  }
}

// The field as the audience sees it, the audience at the bottom, on [canvas]: tiles, the season's layout, the robot's
// [track] of [time, x, y] for the last [span] seconds before [now], where it drives to, the marks, and the robot
function drawField(canvas, field, track, now, span) {
  canvas.hidden = !field;
  if (!field) return;
  const style = getComputedStyle(document.body);
  const accent = style.getPropertyValue('--accent').trim();
  const line = style.getPropertyValue('--line').trim();
  const muted = style.getPropertyValue('--muted').trim();
  const ratio = window.devicePixelRatio || 1;
  const size = canvas.clientWidth;
  canvas.width = size * ratio;
  canvas.height = size * ratio;
  const g = canvas.getContext('2d');
  g.scale(ratio, ratio);
  g.clearRect(0, 0, size, size);

  // Room around the field for the tiles' names
  const margin = 16;
  const inner = size - 2 * margin;
  const scale = inner / (2 * field.half);
  const [xr, xa] = DIRECTIONS[field.xAxis] || [0, 1];
  // +y is a quarter turn counterclockwise from +x, seen from above
  const yr = -xa, ya = xr;
  const at = (x, y) => [margin + inner / 2 + (x * xr + y * yr) * scale, margin + inner / 2 - (x * xa + y * ya) * scale];
  const path = points => {
    g.beginPath();
    points.forEach(([x, y], i) => i ? g.lineTo(x, y) : g.moveTo(x, y));
  };

  g.strokeStyle = line;
  g.lineWidth = 1;
  for (let i = 1; i < 6; i++) {
    const p = margin + inner * i / 6;
    path([[p, margin], [p, margin + inner]]);
    g.stroke();
    path([[margin, p], [margin + inner, p]]);
    g.stroke();
  }
  g.strokeStyle = muted;
  g.lineWidth = 2;
  g.strokeRect(margin, margin, inner, inner);
  // Columns A to F from the audience's left, rows 1 to 6 from the audience
  g.fillStyle = muted;
  g.font = '11px system-ui, sans-serif';
  g.textAlign = 'center';
  g.textBaseline = 'middle';
  for (let i = 0; i < 6; i++) {
    g.fillText('ABCDEF'[i], margin + inner * (i + 0.5) / 6, size - margin / 2);
    g.fillText(String(i + 1), margin / 2, margin + inner * (5.5 - i) / 6);
  }

  // A shape of the season's layout, or the simulator's: {k: 'poly', p: points, open}, {k: 'circle', x, y, r} or
  // {k: 'text', x, y, t: text, c: color}, filled with f, outlined in s, w pixels wide, dashed if d
  function shape(s) {
    g.setLineDash(s.d ? [4, 3] : []);
    if (s.k === 'text') {
      const [x, y] = at(s.x, s.y);
      g.fillStyle = s.c;
      g.font = '10px system-ui, sans-serif';
      g.textAlign = 'center';
      g.fillText(s.t, x, y);
      return;
    }
    g.beginPath();
    if (s.k === 'circle') {
      const [x, y] = at(s.x, s.y);
      g.arc(x, y, s.r * scale, 0, 2 * Math.PI);
    } else {
      s.p.forEach(([px, py], i) => { const [x, y] = at(px, py); i ? g.lineTo(x, y) : g.moveTo(x, y); });
      if (!s.open) g.closePath();
    }
    if (s.f) { g.fillStyle = s.f; g.fill(); }
    if (s.s) { g.strokeStyle = s.s; g.lineWidth = s.w || 1.5; g.stroke(); }
    g.setLineDash([]);
  }
  if (field.layout && field.layout === layoutOf) for (const s of layoutShapes) shape(s);

  // The simulator's field: its elements, then the balls on the tiles and those field elements hold. A ball is
  // [x, y, radius, color, height, where]: where is 0 free, 1 in the robot, 2 held by the field.
  const scene = field.scene;
  const lifted = b => b[5] === 0 && b[4] > b[2] + 1;
  // In the air, a ball looks bigger the higher it is, over its shadow
  function ball(b) {
    const [x, y] = at(b[0], b[1]);
    const up = lifted(b);
    if (up) {
      g.fillStyle = 'rgba(0, 0, 0, 0.2)';
      g.beginPath();
      g.arc(x, y, b[2] * scale, 0, 2 * Math.PI);
      g.fill();
    }
    g.fillStyle = b[3];
    g.strokeStyle = 'rgba(0, 0, 0, 0.5)';
    g.lineWidth = 0.8;
    g.beginPath();
    g.arc(x, y, Math.max(2, b[2] * scale * (up ? 1 + b[4] / 250 : 1)), 0, 2 * Math.PI);
    g.fill();
    g.stroke();
  }
  if (scene) {
    for (const s of scene.shapes) shape(s);
    for (const b of scene.balls) if (b[5] !== 1 && !lifted(b)) ball(b);
  }

  const recent = track.filter(p => p[0] >= now - span);
  if (recent.length > 1) {
    g.strokeStyle = accent;
    g.globalAlpha = 0.35;
    g.lineWidth = 2;
    g.beginPath();
    recent.forEach((p, i) => {
      const [x, y] = at(p[1], p[2]);
      // Further than a robot drives between two readings, it was put down there: no track between
      const jumped = i > 0 && Math.hypot(p[1] - recent[i - 1][1], p[2] - recent[i - 1][2]) > 40;
      i > 0 && !jumped ? g.lineTo(x, y) : g.moveTo(x, y);
    });
    g.stroke();
    g.globalAlpha = 1;
  }

  // The robot's outline at a pose, its front marked by a line from its center
  function outline(pose, length, width, ghost) {
    const r = pose.h * Math.PI / 180, c = Math.cos(r), s = Math.sin(r);
    const corner = (f, l) => at(pose.x + f * c - l * s, pose.y + f * s + l * c);
    path([corner(length / 2, width / 2), corner(length / 2, -width / 2), corner(-length / 2, -width / 2), corner(-length / 2, width / 2)]);
    g.closePath();
    g.strokeStyle = accent;
    g.lineWidth = 2;
    g.setLineDash(ghost ? [4, 4] : []);
    if (!ghost) {
      g.fillStyle = accent;
      g.globalAlpha = 0.2;
      g.fill();
      g.globalAlpha = 1;
    }
    g.stroke();
    path([at(pose.x, pose.y), corner(length / 2, 0)]);
    g.stroke();
    g.setLineDash([]);
  }

  const robot = field.robot;
  if (field.path.length > 0) {
    g.strokeStyle = accent;
    g.lineWidth = 1.5;
    g.setLineDash([6, 4]);
    path((robot ? [robot] : []).concat(field.path).map(p => at(p.x, p.y)));
    g.stroke();
    g.setLineDash([]);
    const last = field.path[field.path.length - 1];
    if (robot) outline(last, robot.length, robot.width, true);
  }

  g.textAlign = 'left';
  for (const m of field.marks) {
    const [x, y] = at(m.x, m.y);
    g.fillStyle = MARK;
    g.strokeStyle = MARK;
    g.beginPath();
    g.arc(x, y, 4, 0, 2 * Math.PI);
    g.fill();
    if (m.h !== null) {
      const r = m.h * Math.PI / 180;
      path([[x, y], at(m.x + Math.cos(r) * 15 / scale, m.y + Math.sin(r) * 15 / scale)]);
      g.lineWidth = 2;
      g.stroke();
    }
    g.fillText(m.label, x + 7, y - 7);
  }

  // Where the simulated robot really is, when the robot's code doesn't say, or says it is elsewhere
  const real = scene && scene.robot;
  if (real && (!robot || Math.hypot(real.x - robot.x, real.y - robot.y) > 3 || Math.abs((real.h - robot.h + 540) % 360 - 180) > 3)) {
    g.globalAlpha = 0.5;
    outline(real, real.length, real.width, !!robot);
    g.globalAlpha = 1;
  }
  if (robot) outline(robot, robot.length, robot.width, false);
  // What the simulated robot's mechanisms draw, where it really is, then what it holds, then what flies, over everything
  if (real && real.shapes) for (const s of real.shapes) shape(s);
  if (scene) {
    for (const b of scene.balls) if (b[5] === 1) ball(b);
    for (const b of scene.balls) if (lifted(b)) ball(b);
  }
}
    """.trimIndent()

    private val SCRIPT = """
        const chartsEl = document.getElementById('charts');
        const linesEl = document.getElementById('lines');
        const statusEl = document.getElementById('status');
        const pauseEl = document.getElementById('pause');
        const windowEl = document.getElementById('window');
        const commandsEl = document.getElementById('commands');
        const tuningEl = document.getElementById('tuning');
        const fieldEl = document.getElementById('field');
        let commandNames = '';
        let tuningShown = '';
        const charts = new Map();
        const HINT = 'Values show up here as code records them with graph("name", value).';
        let since = 0, run = null, now = 0, paused = false;
        // What the field view draws, and where the robot was: [time, x, y]
        let field = null, track = [];

        pauseEl.onclick = () => {
          paused = !paused;
          pauseEl.textContent = paused ? 'Resume' : 'Pause';
        };

        function chart(name) {
          let c = charts.get(name);
          if (!c) {
            if (charts.size === 0) chartsEl.textContent = '';
            const box = document.createElement('div');
            box.className = 'chart';
            const head = document.createElement('div');
            head.className = 'chart-head';
            const title = document.createElement('span');
            title.textContent = name;
            const value = document.createElement('span');
            value.className = 'value';
            head.append(title, value);
            const canvas = document.createElement('canvas');
            box.append(head, canvas);
            chartsEl.append(box);
            c = { points: [], canvas, value };
            charts.set(name, c);
          }
          return c;
        }

        function format(v) {
          return String(Number(v.toPrecision(4)));
        }

        function draw() {
          const span = Number(windowEl.value);
          const style = getComputedStyle(document.body);
          const accent = style.getPropertyValue('--accent').trim();
          const line = style.getPropertyValue('--line').trim();
          const muted = style.getPropertyValue('--muted').trim();
          for (const c of charts.values()) {
            c.points = c.points.filter(p => p[0] >= now - 60);
            const points = c.points.filter(p => p[0] >= now - span);
            const last = c.points[c.points.length - 1];
            c.value.textContent = last ? format(last[1]) : '';

            const ratio = window.devicePixelRatio || 1;
            const w = c.canvas.clientWidth, h = c.canvas.clientHeight;
            c.canvas.width = w * ratio;
            c.canvas.height = h * ratio;
            const g = c.canvas.getContext('2d');
            g.scale(ratio, ratio);
            g.clearRect(0, 0, w, h);
            if (points.length === 0) continue;

            let min = Infinity, max = -Infinity;
            for (const p of points) { min = Math.min(min, p[1]); max = Math.max(max, p[1]); }
            const top = max === min ? max + 1 : max + (max - min) * 0.1;
            const bottom = max === min ? min - 1 : min - (max - min) * 0.1;
            const x = t => (t - (now - span)) / span * w;
            const y = v => h - (v - bottom) / (top - bottom) * h;

            if (bottom < 0 && top > 0) {
              g.strokeStyle = line;
              g.beginPath(); g.moveTo(0, y(0)); g.lineTo(w, y(0)); g.stroke();
            }
            g.fillStyle = muted;
            g.font = '11px system-ui, sans-serif';
            g.fillText(format(max), 4, 12);
            g.fillText(format(min), 4, h - 4);

            g.strokeStyle = accent;
            g.lineWidth = 1.5;
            g.beginPath();
            points.forEach((p, i) => i ? g.lineTo(x(p[0]), y(p[1])) : g.moveTo(x(p[0]), y(p[1])));
            g.stroke();
          }
        }

        // Buttons for the commands the opmode offers; "…" while one runs
        function showCommands(commands) {
          const names = commands.map(c => c.name).join('\n');
          if (names !== commandNames) {
            commandNames = names;
            commandsEl.textContent = '';
            for (const c of commands) {
              const button = document.createElement('button');
              button.type = 'button';
              button.dataset.name = c.name;
              button.onclick = () => fetch('$COMMAND_PATH?name=' + encodeURIComponent(c.name), { method: 'POST' });
              commandsEl.append(button);
            }
          }
          commands.forEach((c, i) => {
            commandsEl.children[i].textContent = c.name + (c.finished < c.started ? ' …' : '');
          });
        }

        // Results of the Tune opmode's tunings: what each measured, and what it suggests, with a button to apply it
        function showTuning(tuning) {
          const shown = JSON.stringify(tuning || null);
          if (shown === tuningShown) return;
          tuningShown = shown;
          tuningEl.textContent = '';
          if (!tuning) return;
          if (tuning.running) {
            const p = document.createElement('p');
            p.textContent = 'Running ' + tuning.running + '…';
            tuningEl.append(p);
          }
          for (const r of tuning.results) {
            const box = document.createElement('div');
            box.className = 'result';
            const title = document.createElement('h3');
            title.textContent = r.title + ': ' + r.summary;
            box.append(title);
            const table = document.createElement('table');
            for (const [label, value] of r.measurements) {
              const row = table.insertRow();
              row.insertCell().textContent = label;
              row.insertCell().textContent = value === null ? '' : value;
            }
            box.append(table);
            if (r.suggestions.length > 0) {
              const settings = document.createElement('div');
              settings.className = 'settings';
              settings.textContent = r.suggestions
                .map(s => s.key + ' = ' + s.value + (s.current === null ? '' : '   (now ' + s.current + ')'))
                .join('\n');
              const apply = document.createElement('button');
              apply.type = 'button';
              apply.textContent = r.applied ? 'Applied' : 'Apply';
              apply.disabled = r.applied;
              apply.onclick = async () => {
                const response = await fetch('$APPLY_PATH?name=' + encodeURIComponent(r.title), { method: 'POST' });
                if (!response.ok) alert(await response.text());
              };
              box.append(settings, apply);
            }
            tuningEl.append(box);
          }
        }

        async function poll() {
          try {
            const response = await fetch('$DATA_PATH?since=' + since, { cache: 'no-store' });
            const data = await response.json();
            if (data.run !== run) {
              // Another opmode: start over, asking for all of its samples
              run = data.run;
              since = 0;
              track = [];
              charts.clear();
              chartsEl.innerHTML = '<p class="muted"></p>';
              chartsEl.firstChild.textContent = HINT;
            } else {
              since = data.seq;
              for (const [name, points] of Object.entries(data.series)) chart(name).points.push(...points);
            }
            now = data.time;
            field = data.field || null;
            await fieldLayout(field);
            if (field && field.robot) {
              track.push([now, field.robot.x, field.robot.y]);
              track = track.filter(p => p[0] >= now - 60);
            }
            linesEl.textContent = data.lines.join('\n');
            showCommands(data.running ? data.commands : []);
            showTuning(data.running ? data.tuning : null);
            statusEl.textContent = data.running ? '' :
              data.run === 0 ? 'No opmode has run yet' : 'No opmode running, showing the last one';
          } catch (e) {
            statusEl.textContent = 'Not connected to the robot';
          }
          if (!paused) {
            draw();
            drawField(fieldEl, field, track, now, Number(windowEl.value));
          }
          setTimeout(poll, 100);
        }

        poll();
    """.trimIndent() + "\n" + FIELD_SCRIPT
}
