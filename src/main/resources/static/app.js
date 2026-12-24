"use strict";

const STATE_TEXT = {
  IDLE: "Not started",
  WAITING_FOR_FHIR: "Waiting for HAPI FHIR…",
  LOADING: "Validating and loading into FHIR…",
  TRANSFORMING: "Building OMOP tables…",
  DONE: "Pipeline finished",
  FAILED: "Pipeline failed",
};
const POLL_MS = 3000;
const SVG = "http://www.w3.org/2000/svg";
const fmt = new Intl.NumberFormat("en");
const tooltip = document.getElementById("tooltip");

function el(tag, attrs = {}, ...children) {
  const node = tag.startsWith("svg:") ? document.createElementNS(SVG, tag.slice(4)) : document.createElement(tag);
  for (const [key, value] of Object.entries(attrs)) {
    if (value !== null && value !== undefined) node.setAttribute(key, value);
  }
  for (const child of children) node.append(child);
  return node;
}

function number(value, digits = 1) {
  if (value === null || value === undefined) return "–";
  return Number.isInteger(value) ? fmt.format(value) : value.toFixed(digits);
}

async function getJson(url) {
  const response = await fetch(url);
  if (!response.ok) throw Object.assign(new Error(`${url}: HTTP ${response.status}`), { status: response.status });
  return response.json();
}

/** Shows the pipeline state; resolves with the status once the run is over. */
async function waitForPipeline() {
  const run = document.getElementById("run");
  const text = document.getElementById("run-text");
  for (;;) {
    let status;
    try {
      status = await getJson("/api/status");
    } catch (error) {
      text.textContent = "Cannot reach the pipeline";
      await new Promise((resolve) => setTimeout(resolve, POLL_MS));
      continue;
    }
    run.dataset.state = status.state;
    text.textContent = status.state === "FAILED" ? `${STATE_TEXT.FAILED}: ${status.message}` : STATE_TEXT[status.state];
    if (status.state === "DONE") {
      text.textContent = `${STATE_TEXT.DONE} ${new Date(status.finishedAt).toLocaleString("en-GB", { dateStyle: "medium", timeStyle: "short" })}`;
      return status;
    }
    if (status.state === "FAILED") return null;
    await new Promise((resolve) => setTimeout(resolve, POLL_MS));
  }
}

function showTooltip(event, text) {
  tooltip.textContent = text;
  tooltip.hidden = false;
  const box = tooltip.getBoundingClientRect();
  const x = Math.min(event.clientX + 12, window.innerWidth - box.width - 8);
  const y = event.clientY - box.height - 12 < 8 ? event.clientY + 16 : event.clientY - box.height - 12;
  tooltip.style.left = `${x}px`;
  tooltip.style.top = `${y}px`;
}

function hideTooltip() {
  tooltip.hidden = true;
}

/** A rectangle with 4px rounded top corners and a square base. */
function barPath(x, y, w, h) {
  const r = Math.min(4, w / 2, h);
  return `M${x},${y + h}V${y + r}Q${x},${y} ${x + r},${y}H${x + w - r}Q${x + w},${y} ${x + w},${y + r}V${y + h}Z`;
}

function niceMax(max) {
  if (max <= 0) return 1;
  const step = 10 ** Math.floor(Math.log10(max));
  return [1, 1.2, 1.6, 2, 4, 6, 8, 10].map((m) => m * step).find((v) => v >= max);
}

/**
 * A single-series column chart. items: [{value, label, tick, tip}] where tick is the x-axis label or null.
 * marker: optional {position (0..items.length), label} for a vertical reference line.
 */
function columns(container, items, options = {}) {
  const { description, marker } = options;
  // drawn at the container's pixel width so axis text stays 11px on a phone
  const width = Math.max(280, container.clientWidth || 800);
  const height = width < 500 ? 200 : 240;
  container.chartArgs = [items, options];
  const pad = { top: 16, right: 8, bottom: 28, left: 44 };
  const plotW = width - pad.left - pad.right;
  const plotH = height - pad.top - pad.bottom;
  const max = niceMax(Math.max(...items.map((i) => i.value)));
  const slot = plotW / items.length;
  const barW = Math.min(24, slot - 2);
  const y = (v) => pad.top + plotH - (v / max) * plotH;

  const svg = el("svg:svg", { viewBox: `0 0 ${width} ${height}`, role: "img", "aria-label": description });
  for (let t = 0; t <= 4; t++) {
    const value = (max / 4) * t;
    svg.append(
      el("svg:line", { class: t === 0 ? "axis" : "grid", x1: pad.left, x2: width - pad.right, y1: y(value), y2: y(value) }),
      el("svg:text", { x: pad.left - 8, y: y(value) + 4, "text-anchor": "end" }, number(value, max < 10 ? 1 : 0)),
    );
  }
  items.forEach((item, i) => {
    const x = pad.left + i * slot + (slot - barW) / 2;
    const h = Math.max(0, pad.top + plotH - y(item.value));
    const bar = el("svg:path", { class: "bar", d: barPath(x, y(item.value), barW, h) });
    const hit = el("svg:rect", { class: "hit", x: pad.left + i * slot, y: pad.top, width: slot, height: plotH });
    hit.addEventListener("mousemove", (event) => { bar.classList.add("active"); showTooltip(event, item.tip); });
    hit.addEventListener("mouseleave", () => { bar.classList.remove("active"); hideTooltip(); });
    svg.append(bar);
    if (item.tick) {
      svg.append(el("svg:text", { x: pad.left + i * slot + slot / 2, y: height - 8, "text-anchor": "middle" }, item.tick));
    }
    svg.append(hit);
  });
  if (marker) {
    const x = pad.left + marker.position * slot;
    svg.append(
      el("svg:line", { class: "marker", x1: x, x2: x, y1: pad.top - 2, y2: pad.top + plotH }),
      // above the plot, flipped left near the right edge so it never sits on a bar or runs off
      el("svg:text", { class: "marker-label", x: x > width * 0.7 ? x - 6 : x + 6, y: pad.top - 6,
        "text-anchor": x > width * 0.7 ? "end" : "start" }, marker.label),
    );
  }
  container.replaceChildren(svg);
}

function table(target, headers, rows) {
  const head = el("tr", {}, ...headers.map(([text, cls]) => el("th", { class: cls, scope: "col" }, text)));
  const body = el("tbody");
  for (const row of rows) body.append(row);
  target.replaceChildren(el("thead", {}, head), body);
}

function cells(values) {
  return values.map(([content, cls]) => {
    const td = el("td", { class: cls });
    td.append(content ?? "–");
    return td;
  });
}

function renderFlow(status, dashboard) {
  const { totals } = dashboard;
  const q = status.quality;
  const hospitals = status.hospitals.length;
  document.getElementById("k-messages").textContent = fmt.format(q.records);
  document.getElementById("k-messages-sub").textContent =
    `${fmt.format(status.messages)} HL7 v2 messages and ${fmt.format(status.poctRows)} POCT rows from ${hospitals} hospital${hospitals === 1 ? "" : "s"}`;
  document.getElementById("k-loaded").textContent = fmt.format(q.valid + q.warnings);
  document.getElementById("k-loaded-sub").textContent =
    `records loaded, ${fmt.format(q.warnings)} with warnings; ${fmt.format(q.rejected)} rejected`;
  document.getElementById("k-resources").textContent = fmt.format(status.resourcesLoaded);
  document.getElementById("k-measurements").textContent = fmt.format(totals.measurements);
  document.getElementById("k-omop-sub").textContent =
    `measurements for ${fmt.format(totals.persons)} persons in ${fmt.format(totals.visits)} visits`;
  document.getElementById("k-mapped").textContent = `${(totals.mappedShare * 100).toFixed(1)} %`;
  document.getElementById("k-mapped-sub").textContent = `of measurements have a standard concept (${totals.concepts} LOINC concepts)`;
}

const BADGE_KIND = { APPROVED: "ok", PENDING: "warn", REJECTED: "bad", WARNING: "warn" };

/** A status word with a colour; the word carries the meaning, the colour only supports it. */
function badge(text, status) {
  return el("span", { class: `badge ${BADGE_KIND[status] ?? ""}` }, text);
}

function renderQuality(quality) {
  const outcomes = [["Valid", quality.valid, "ok"], ["Loaded with warnings", quality.warnings, "warn"], ["Rejected", quality.rejected, "bad"]];
  document.getElementById("outcomes").replaceChildren(...outcomes.map(([label, count, kind]) =>
    el("div", { class: kind }, el("dt", {}, label), el("dd", {}, fmt.format(count),
      el("span", { class: "of" }, ` ${quality.records ? Math.round((count / quality.records) * 1000) / 10 : 0} %`)))));
  table(document.getElementById("issues"), [["Finding"], ["Outcome"], ["Records", "num"], ["Example"]],
    quality.issues.map((i) => el("tr", {}, ...cells([
      [el("code", {}, i.code)], [i.severity === "REJECTED" ? badge("rejected", "REJECTED") : badge("warning", "WARNING")],
      [fmt.format(i.records), "num"], [i.example]]))));
}

function renderHospitals(hospitals) {
  table(document.getElementById("hospitals"),
    [["Hospital"], ["Persons", "num"], ["Visits", "num"], ["Results", "num"], ["Codes", "num"], ["Coverage", "num"]],
    hospitals.map((h) => el("tr", {}, ...cells([
      [h.name], [fmt.format(h.persons), "num"], [fmt.format(h.visits), "num"], [fmt.format(h.measurements), "num"],
      [`${h.mappedCodes}/${h.codes}`, "num"],
      [el("span", { class: "inline-meter" },
        el("span", { class: "meter", role: "presentation" }, el("span", { style: `width: ${h.mappedShare * 100}%` })),
        `${(h.mappedShare * 100).toFixed(1)} %`), "num"]]))));
}

function renderReview(terminology) {
  const waiting = terminology.filter((t) => t.conceptId === 0);
  const target = document.getElementById("review");
  if (!waiting.length) {
    target.replaceChildren(el("p", { class: "note" }, "No codes are waiting: every local code has a standard concept."));
    return;
  }
  const review = el("table");
  table(review, [["Hospital"], ["Source"], ["Local code"], ["Local name"], ["Status"], ["Proposed LOINC"], ["Measurements", "num"]],
    waiting.map((t) => el("tr", {}, ...cells([
      [t.hospital], [t.source], [el("code", {}, t.localCode)], [t.localName],
      [badge(t.status.toLowerCase(), t.status)],
      [t.proposedLoinc ? el("code", {}, t.proposedLoinc) : "–"], [fmt.format(t.measurements), "num"]]))));
  target.replaceChildren(review);
}

function renderVolume(dashboard) {
  const { months, totals } = dashboard;
  document.getElementById("volume-note").textContent = `${totals.firstDate} to ${totals.lastDate}, by measurement date.`;
  columns(document.getElementById("volume-chart"), months.map((m) => ({
    value: m.measurements,
    tick: m.month.endsWith("-01") ? m.month.slice(0, 4) : null,
    tip: `${m.month}: ${fmt.format(m.measurements)} measurements`,
  })), { description: `Column chart of lab measurements per month, ${months.length} months` });
  table(document.getElementById("volume-table").appendChild(el("table")), [["Month"], ["Measurements", "num"]],
    months.map((m) => el("tr", {}, ...cells([[m.month], [fmt.format(m.measurements), "num"]]))));
}

async function renderDistribution(conceptId, measurements) {
  const chart = document.getElementById("dist-chart");
  const note = document.getElementById("dist-note");
  document.getElementById("dist-select").value = String(conceptId);
  document.querySelectorAll("#measurements tr.selectable").forEach((row) =>
    row.classList.toggle("selected", row.dataset.concept === String(conceptId)));
  try {
    const d = await getJson(`/api/measurements/${conceptId}/distribution`);
    const unit = d.unit ? ` ${d.unit}` : "";
    const width = d.bins.length ? d.bins[0].to - d.bins[0].from : 1;
    note.textContent = `n = ${fmt.format(d.n)} · quartiles ${number(d.p25)} / ${number(d.median)} / ${number(d.p75)}${unit} · range ${number(d.min)}–${number(d.max)}`;
    columns(chart, d.bins.map((b, i) => ({
      value: b.count,
      tick: i % 5 === 0 ? number(b.from) : null,
      tip: `${number(b.from)}–${number(b.to)}${unit}: ${fmt.format(b.count)}`,
    })), {
      description: `Histogram of ${d.name}`,
      marker: { position: (d.median - d.min) / width, label: `median ${number(d.median)}${unit}` },
    });
  } catch (error) {
    note.textContent = error.status === 404
      ? "No numeric values for this measurement."
      : `Could not load the distribution (${error.message}). Pick the measurement again to retry.`;
    chart.replaceChildren();
  }
}

function renderMeasurements(measurements) {
  const select = document.getElementById("dist-select");
  select.replaceChildren(...measurements.map((m) => el("option", { value: m.conceptId }, m.name)));
  select.addEventListener("change", () => renderDistribution(Number(select.value), measurements));

  table(document.getElementById("measurements"),
    [["OMOP concept"], ["LOINC"], ["Measurements", "num"], ["Patients", "num"], ["Median", "num"]],
    measurements.map((m) => {
      const row = el("tr", { class: "selectable", "data-concept": m.conceptId, tabindex: "0" },
        ...cells([[m.name], [el("code", {}, m.loinc)], [fmt.format(m.measurements), "num"],
          [fmt.format(m.persons), "num"], [m.median === null ? "–" : `${number(m.median)} ${m.unit ?? ""}`, "num"]]));
      const pick = () => renderDistribution(m.conceptId, measurements);
      row.addEventListener("click", pick);
      row.addEventListener("keydown", (event) => {
        if (event.key === "Enter" || event.key === " ") { event.preventDefault(); pick(); }
      });
      return row;
    }));

  const hba1c = measurements.find((m) => m.loinc === "4548-4") ?? measurements[0];
  if (hba1c) renderDistribution(hba1c.conceptId, measurements);
}

function renderCohorts(cohorts) {
  document.getElementById("cohorts").replaceChildren(...cohorts.map((c) => {
    const share = c.measuredPersons ? c.persons / c.measuredPersons : 0;
    return el("div", { class: "cohort" },
      el("div", { class: "name" }, c.name),
      el("div", {}, el("span", { class: "figure" }, fmt.format(c.persons)),
        el("span", { class: "of" }, ` of ${fmt.format(c.measuredPersons)} patients with a result (${Math.round(share * 100)} %)`)),
      el("div", { class: "meter", role: "presentation" }, el("span", { style: `width: ${share * 100}%` })),
      el("p", {}, c.definition));
  }));
}

function renderTerminology(terminology) {
  table(document.getElementById("terminology"),
    [["Hospital"], ["Source"], ["Local code"], ["Local name"], ["Status"], ["LOINC"], ["OMOP concept"], ["Measurements", "num"]],
    terminology.map((t) => el("tr", {}, ...cells([
      [t.hospital], [t.source], [el("code", {}, t.localCode)], [t.localName],
      [el("span", {}, badge(t.status.toLowerCase(), t.status), t.version ? ` v${t.version}` : "")],
      [t.loinc ? el("code", {}, t.loinc) : el("span", { class: "unmapped" }, "not mapped")],
      [t.conceptId ? `${t.conceptName} (${t.conceptId})` : "0"],
      [fmt.format(t.measurements), "num"]]))));
}

let resizeTimer;
window.addEventListener("resize", () => {
  clearTimeout(resizeTimer);
  resizeTimer = setTimeout(() => document.querySelectorAll(".chart").forEach((chart) => {
    if (chart.chartArgs) columns(chart, ...chart.chartArgs);
  }), 150);
});

async function main() {
  const status = await waitForPipeline();
  if (!status) return;
  const dashboard = await getJson("/api/dashboard");
  document.getElementById("main").hidden = false;
  renderFlow(status, dashboard);
  renderQuality(dashboard.quality);
  renderHospitals(dashboard.hospitals);
  renderVolume(dashboard);
  renderCohorts(dashboard.cohorts);
  renderMeasurements(dashboard.measurements);
  renderReview(dashboard.terminology);
  renderTerminology(dashboard.terminology);
}

main().catch((error) => {
  document.getElementById("run-text").textContent = `Dashboard error: ${error.message}`;
});
