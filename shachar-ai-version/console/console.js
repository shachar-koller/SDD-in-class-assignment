"use strict";

const $ = (id) => document.getElementById(id);
const colors = ["#70e3c3", "#8eb6ff", "#ffc57f", "#dbadff", "#ff9e9a", "#d1e791"];
const session = { token: "", nodes: [], states: {}, selected: "n1", mode: "", timer: null };
const nodePath = (node, action) => "/api/node/" + node + "/" + action;
const selectedPath = (action) => nodePath(session.selected, action);

async function request(path, method = "GET", body, acceptMissing = false) {
  const response = await fetch(path, {
    method,
    headers: { "Authorization": "Bearer " + session.token, "Content-Type": "application/json" },
    body: body === undefined ? undefined : JSON.stringify(body),
  });
  const data = await response.json();
  if (!response.ok && !(acceptMissing && response.status === 404)) {
    const error = new Error("HTTP " + response.status + " · " + (data.error || "Request failed"));
    if (data.outcome) error.detail = data;
    throw error;
  }
  return data;
}

function writeOutput(id, data) {
  const output = $(id);
  output.hidden = false;
  output.textContent = typeof data === "string" ? data : JSON.stringify(data, null, 2);
}

function previewVersions(data) {
  const decoder = new TextDecoder();
  return {
    ...data,
    versions: (data.versions || []).map((version) => ({
      ...version,
      text: decoder.decode(Uint8Array.from(atob(version.value || ""), (char) => char.charCodeAt(0))),
    })),
  };
}

function selectNode(node) {
  session.selected = node;
  document.querySelectorAll(".selected-label").forEach((label) => { label.textContent = node; });
  const fault = session.states[node]?.fault;
  $("blocked").value = (fault?.blocked || []).join(", ");
  $("latency").value = fault?.latency_ms || 0;
  render();
}

function tableCell(row, text, className = "") {
  const cell = row.insertCell();
  cell.textContent = text;
  cell.className = className;
  return cell;
}

function render() {
  const topology = session.states[session.selected] || Object.values(session.states).find(Boolean);
  const online = Object.values(session.states).filter(Boolean).length;
  $("summary").textContent = topology
    ? online + " nodes online · epoch " + topology.membership.epoch + " · N/R/W " +
      [topology.replicas, topology.read_quorum, topology.write_quorum].join(" / ")
    : "No nodes are responding";
  const focus = document.activeElement?.dataset.node;
  $("nodes").replaceChildren();
  session.nodes.forEach((node, index) => {
    const state = session.states[node];
    const active = topology?.membership.members[node]?.active;
    const row = $("nodes").insertRow();
    const button = document.createElement("button");
    button.className = "name";
    button.dataset.node = node;
    button.setAttribute("aria-pressed", String(node === session.selected));
    button.textContent = node;
    button.style.color = colors[index];
    button.addEventListener("click", () => selectNode(node));
    row.insertCell().append(button);
    if (node === focus) button.focus({ preventScroll: true });
    const health = topology?.health?.[node]?.state;
    const status = state ? active ? (health && health !== "alive" ? health : "Online") : "Outside ring" : "Offline";
    tableCell(row, status, "status " + (state && active && status === "Online" ? "up" : state ? "" : "down"));
    tableCell(row, state?.keys ?? "—");
    tableCell(row, state?.hints ?? "—");
    const recovery = state && [
      state.recovery.handoff && "Handoff", state.recovery.anti_entropy && "Repair",
      state.queued_read_repairs > 0 && "Read repair",
    ].filter(Boolean).join(", ");
    tableCell(row, recovery || "—");
  });
  drawRing(topology?.ring || []);
}

function drawRing(tokens) {
  $("ring-meta").textContent = tokens.length + " virtual nodes";
  const ctx = $("ring").getContext("2d");
  ctx.clearRect(0, 0, 340, 260);
  const x = 170;
  const y = 124;
  ctx.strokeStyle = "#303b48";
  ctx.lineWidth = 1;
  for (const radius of [76, 104]) {
    ctx.beginPath();
    ctx.arc(x, y, radius, 0, Math.PI * 2);
    ctx.stroke();
  }
  const comparison = session.selected;
  for (const token of tokens) {
    const angle = parseInt(token.position.slice(0, 8), 16) / 2 ** 32 * Math.PI * 2 - Math.PI / 2;
    ctx.strokeStyle = colors[session.nodes.indexOf(token.node)] || "#a1adbc";
    ctx.globalAlpha = token.node === comparison ? 1 : 0.45;
    ctx.beginPath();
    ctx.moveTo(x + Math.cos(angle) * 85, y + Math.sin(angle) * 85);
    ctx.lineTo(x + Math.cos(angle) * 99, y + Math.sin(angle) * 99);
    ctx.stroke();
  }
  ctx.globalAlpha = 1;
  ctx.fillStyle = colors[session.nodes.indexOf(comparison)] || "#e9eff5";
  ctx.font = "600 24px system-ui";
  ctx.textAlign = "center";
  ctx.fillText(comparison, x, y + 8);
}

async function refresh() {
  const token = session.token;
  const [states, workload] = await Promise.all([
    Promise.all(session.nodes.map(async (node) => [
      node, await request(nodePath(node, "state?ring=1")).catch(() => null),
    ])),
    request("/api/workload").catch(() => null),
  ]);
  if (token !== session.token || !token) return;
  session.states = Object.fromEntries(states);
  render();
  if (workload) {
    $("workload-state").textContent = workload.state === "idle" ? "" : workload.state;
    if (workload.result || workload.error) writeOutput("workload-output", workload.result || workload.error);
  }
}

function schedule() {
  session.timer = setTimeout(async () => {
    await refresh();
    if (session.token) schedule();
  }, 2200);
}

$("login-form").addEventListener("submit", async (event) => {
  event.preventDefault();
  session.token = $("token").value;
  try {
    const info = await request("/api/session");
    session.nodes = info.nodes;
    session.mode = info.mode;
    session.origins = info.origins;
    $("deployment").textContent = info.mode === "native" ? "Local processes" : "Docker Compose";
    $("token").value = "";
    $("login-error").textContent = "";
    $("login").hidden = true;
    $("console").hidden = false;
    $("member").replaceChildren(...info.nodes.map((node) => new Option(node, node)));
    $("member").value = "n6";
    setOrigin();
    await refresh();
    selectNode("n1");
    schedule();
  } catch (error) {
    session.token = "";
    $("login-error").textContent = error.message;
  }
});

$("disconnect").addEventListener("click", () => {
  session.token = "";
  clearTimeout(session.timer);
  $("console").hidden = true;
  $("login").hidden = false;
  $("key-output").hidden = true;
  $("workload-output").hidden = true;
  $("token").focus();
});

function setOrigin() {
  const node = $("member").value;
  $("origin").value = session.mode === "native" ? session.origins[node] : "http://" + node + ":8080";
}
$("member").addEventListener("change", setOrigin);

function bind(id, eventName, output, operation, after = false) {
  $(id).addEventListener(eventName, async (event) => {
    event.preventDefault();
    const button = event.submitter || event.currentTarget;
    button.disabled = true;
    try {
      const result = await operation();
      if (result !== undefined) writeOutput(output, result);
      if (after) await refresh();
    } catch (error) {
      writeOutput(output, error.detail || error.message);
    } finally {
      button.disabled = false;
    }
  });
}

const keyParam = () => "?key=" + encodeURIComponent($("key").value);
$("key").addEventListener("input", () => { $("context").value = ""; });
bind("get", "click", "key-output", async () => {
  const key = keyParam();
  const data = await request(selectedPath("value") + key, "GET", undefined, true);
  if (key === keyParam()) $("context").value = data.context;
  return previewVersions(data);
});
bind("put", "click", "key-output", async () => {
  const key = keyParam();
  const data = await request(selectedPath("value") + key, "PUT", {
    value: $("value").value, context: $("context").value,
  });
  if (key === keyParam()) $("context").value = data.context;
  return data;
});
bind("inspect", "click", "key-output", async () => Object.fromEntries(
  await Promise.all(session.nodes.filter((node) => session.states[node]).map(async (node) => {
    try {
      return [node, previewVersions(await request(nodePath(node, "inspect") + keyParam()))];
    } catch (error) {
      return [node, error.message];
    }
  })),
));

function updateFault(fault) {
  return request(selectedPath("fault"), "PUT", fault).then(() => "Fault settings applied.");
}
bind("fault-form", "submit", "fault-output", () => updateFault({
  blocked: $("blocked").value.split(/[\s,]+/).filter(Boolean),
  latency_ms: Number($("latency").value),
}), true);
bind("heal", "click", "fault-output", async () => {
  await updateFault({ blocked: [], latency_ms: 0 });
  $("blocked").value = "";
  $("latency").value = "0";
  return "Links restored.";
}, true);
for (const action of ["handoff", "repair"]) {
  bind(action, "click", "fault-output", async () => {
    await request(selectedPath(action), "POST");
    return "Queued " + action + ".";
  });
}
for (const action of ["start", "stop"]) {
  bind(action, "click", "fault-output", async () => {
    const node = session.selected;
    if (action === "stop" && !window.confirm("Stop " + node + "?")) return;
    await request(nodePath(node, "process"), "POST", { action, confirm: true });
    return node + (action === "start" ? " started." : " stopped.");
  }, true);
}
async function changeMembership(action) {
  const node = $("member").value;
  const epoch = session.states[session.selected]?.membership.epoch;
  if (!epoch) throw new Error("Select a reachable active coordinator.");
  if (action === "remove" && !window.confirm("Remove " + node + " from the ring?")) return;
  const data = await request(selectedPath("membership"), "PUT", {
    epoch, node, action, confirm: true, url: $("origin").value,
  });
  return "Membership changed to epoch " + data.epoch + ".";
}
bind("membership-form", "submit", "membership-output", () => changeMembership("add"), true);
bind("remove", "click", "membership-output", () => changeMembership("remove"), true);
bind("load-form", "submit", "workload-output", async () => {
  const options = Object.fromEntries([...new FormData($("load-form"))].map(([key, value]) => [key, Number(value)]));
  options.nodes = session.nodes.filter((node) => session.states[node]?.membership.members[node]?.active);
  await request("/api/workload", "POST", options);
  return "Workload started.";
}, true);
