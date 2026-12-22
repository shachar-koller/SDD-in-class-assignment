import { onControl } from './api.js';
import { $, fill, h, say } from './dom.js';

const LATENCY = (op) => [[`p50_${op}`, 'p50'], [`p95_${op}`, 'p95'], [`p99_${op}`, 'p99']];
const CHARTS = [
  { title: 'Requests per second', series: [['rate_get', 'reads'], ['rate_put', 'writes']] },
  { title: 'Requests that succeeded, after retries (%)', series: [['availability_get', 'reads'], ['availability_put', 'writes']], max: 100 },
  { title: 'Read latency (ms)', series: LATENCY('get') },
  { title: 'Write latency (ms)', series: LATENCY('put') },
  { title: 'Hints waiting for delivery', series: [['hints', 'hints']] },
  { title: 'Convergence: key ranges that still differ', series: [['differing_ranges', 'differing ranges']] },
  { title: 'Reads that returned siblings, per minute', series: [['siblings', 'reads with siblings']] },
  { title: 'Client retries per minute', series: [['retries', 'retries']] },
];
const WIDTH = 560;
const HEIGHT = 180;
const LEFT = 44;
const BOTTOM = 160;
const TOP = 10;

let timer = null;
let latest = null;
let active = false;
let hovering = false;

export function startMetrics() {
  active = true;
  load();
}

export function stopMetrics() {
  active = false;
  clearTimeout(timer);
}

async function load() {
  try {
    latest = await onControl('GET', '/control/metrics');
    say('#metrics-message', '', '');
    // Redrawing would take away the readout under the pointer.
    if (!hovering) draw();
  } catch (e) {
    say('#metrics-message', e.message, 'error');
  }
  if (active) timer = setTimeout(load, 5000);
}

$('#as-table').addEventListener('change', () => latest && draw());

function draw() {
  fill('#charts', CHARTS.map((chart) => h('section', {}, h('h2', {}, chart.title), ...body(chart))));
}

function body(chart) {
  const series = chart.series.map(([name, label], i) => ({ label, color: `var(--series-${i + 1})`, points: latest.series[name] ?? [] }));
  if (series.every((s) => s.points.length === 0)) return [h('p', { class: 'muted' }, 'No data yet. Send some requests from the demo store.')];
  const legend = series.length > 1
    ? h('div', { class: 'legend' }, series.map((s) => h('span', { class: 'key' }, h('span', { class: 'stroke', style: `background: ${s.color}` }),
      `${s.label}: ${s.points.length ? format(s.points.at(-1)[1]) : '–'}`)))
    : h('div', { class: 'legend' }, `Now: ${format(series[0].points.at(-1)[1])}`);
  return [legend, $('#as-table').checked ? table(series) : plot(chart, series)];
}

const format = (v) => (v >= 100 || Number.isInteger(v) ? Math.round(v).toLocaleString() : v.toPrecision(3).replace(/\.?0+$/, ''));
const clock = (seconds) => new Date(seconds * 1000).toLocaleTimeString();

/** A round number at or above the highest value. */
function niceMax(value) {
  if (value <= 0) return 1;
  const power = 10 ** Math.floor(Math.log10(value));
  return [1, 2, 5, 10].map((m) => m * power).find((m) => m >= value);
}

function plot(chart, series) {
  const top = chart.max ?? niceMax(Math.max(...series.flatMap((s) => s.points.map((p) => p[1]))));
  const x = (t) => LEFT + ((t - latest.start) / (latest.end - latest.start)) * (WIDTH - LEFT - 8);
  const y = (v) => BOTTOM - (Math.min(v, top) / top) * (BOTTOM - TOP);
  const path = (points) => points.map(([t, v], i) => {
    // A gap longer than two steps is left open instead of being bridged with an invented line.
    const gap = i === 0 || t - points[i - 1][0] > 10;
    return `${gap ? 'M' : 'L'}${x(t).toFixed(1)},${y(v).toFixed(1)}`;
  }).join('');
  const hair = h('line', { y1: TOP, y2: BOTTOM, stroke: 'var(--muted)', 'stroke-width': 1, visibility: 'hidden' });
  const svg = h('svg', { viewBox: `0 0 ${WIDTH} ${HEIGHT}`, tabindex: 0, role: 'img', 'aria-label': `${chart.title}. Use the arrow keys to read values.` },
    [0, 0.5, 1].map((f) => [
      h('line', { x1: LEFT, x2: WIDTH - 8, y1: y(top * f), y2: y(top * f), stroke: 'var(--grid)' }),
      h('text', { x: LEFT - 6, y: y(top * f) + 4, 'text-anchor': 'end' }, format(top * f)),
    ]).flat(),
    h('text', { x: LEFT, y: HEIGHT - 4 }, clock(latest.start)),
    h('text', { x: WIDTH - 8, y: HEIGHT - 4, 'text-anchor': 'end' }, clock(latest.end)),
    series.map((s) => h('path', { d: path(s.points), fill: 'none', stroke: s.color, 'stroke-width': 2, 'stroke-linejoin': 'round', 'stroke-linecap': 'round' })),
    hair);
  const tooltip = h('div', { class: 'tooltip', hidden: true });
  const times = [...new Set(series.flatMap((s) => s.points.map((p) => p[0])))].sort((a, b) => a - b);
  let index = times.length - 1;

  const showAt = (i) => {
    index = Math.max(0, Math.min(times.length - 1, i));
    const t = times[index];
    hovering = true;
    hair.setAttribute('x1', x(t));
    hair.setAttribute('x2', x(t));
    hair.setAttribute('visibility', 'visible');
    fill(tooltip, h('div', { class: 'muted' }, clock(t)), series.map((s) => {
      const point = s.points.find((p) => p[0] === t);
      return h('div', {}, h('span', { class: 'stroke', style: `background: ${s.color}` }), h('strong', {}, point ? format(point[1]) : '–'), h('span', { class: 'muted' }, s.label));
    }));
    tooltip.hidden = false;
    const share = x(t) / WIDTH;
    tooltip.style.left = share < 0.5 ? `calc(${share * 100}% + 10px)` : 'auto';
    tooltip.style.right = share < 0.5 ? 'auto' : `calc(${(1 - share) * 100}% + 10px)`;
  };
  const hide = () => { hovering = false; tooltip.hidden = true; hair.setAttribute('visibility', 'hidden'); };

  svg.addEventListener('pointermove', (e) => {
    const box = svg.getBoundingClientRect();
    // The drawing keeps its shape inside the box, so find its real scale first.
    const scale = Math.min(box.width / WIDTH, box.height / HEIGHT);
    const at = (e.clientX - box.left - (box.width - WIDTH * scale) / 2) / scale;
    let nearest = 0;
    times.forEach((t, i) => { if (Math.abs(x(t) - at) < Math.abs(x(times[nearest]) - at)) nearest = i; });
    showAt(nearest);
  });
  svg.addEventListener('pointerleave', hide);
  svg.addEventListener('focus', () => showAt(index));
  svg.addEventListener('blur', hide);
  svg.addEventListener('keydown', (e) => {
    if (e.key === 'ArrowLeft') showAt(index - 1);
    if (e.key === 'ArrowRight') showAt(index + 1);
  });
  return h('div', { class: 'chart' }, svg, tooltip);
}

function table(series) {
  const times = [...new Set(series.flatMap((s) => s.points.map((p) => p[0])))].sort((a, b) => b - a);
  return h('div', { class: 'scroll' }, h('table', {},
    h('thead', {}, h('tr', {}, h('th', {}, 'Time'), series.map((s) => h('th', {}, s.label)))),
    h('tbody', {}, times.map((t) => h('tr', {}, h('td', { class: 'number' }, clock(t)),
      series.map((s) => h('td', { class: 'number' }, format(s.points.find((p) => p[0] === t)?.[1] ?? NaN).replace('NaN', '–'))))))));
}
