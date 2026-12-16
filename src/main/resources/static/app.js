"use strict";

// Seatwise front end: talks to the Java API, keeps one live stream per open show.

const $ = (sel) => document.querySelector(sel);
const params = new URLSearchParams(location.search);
const TIER_NAMES = { PREMIUM: "Premium", STANDARD: "Standard", BALCONY: "Balcony" };
const TIER_COLORS = { PREMIUM: "var(--premium)", STANDARD: "var(--standard)", BALCONY: "var(--balcony)" };
const AISLES_AFTER = new Set([4, 12]);

const state = {
  shows: [],
  show: null,          // detail of the open show
  seats: "",           // F / H / S per seat
  selected: new Set(), // seat labels picked but not yet held
  hold: null,          // { holdId, seats, totalCents, expiresAt, skew }
  stream: null,
  view: params.get("view") === "office" ? "office" : "book",
  timer: 0,
  holding: false,      // a hold request is in flight: its own seats may turn H before the reply
};

// ------------------------------------------------------------------ helpers

const money = (cents) => `${(cents / 100).toLocaleString("en-US", { maximumFractionDigits: 2 })} MAD`;

async function api(path, options = {}) {
  const res = await fetch(path, {
    ...options,
    headers: options.body ? { "Content-Type": "application/json" } : undefined,
  });
  if (res.status === 204) return null;
  const data = await res.json().catch(() => ({}));
  if (!res.ok) {
    const err = new Error(data.error || `Request failed (${res.status})`);
    err.status = res.status;
    throw err;
  }
  return data;
}

let toastTimer;
function toast(text, isError = false) {
  const t = $("#toast");
  t.textContent = text;
  t.classList.toggle("err", isError);
  t.classList.add("show");
  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => t.classList.remove("show"), 3600);
}

const label = (i) => String.fromCharCode(65 + Math.floor(i / state.show.perRow)) + ((i % state.show.perRow) + 1);
const indexOf = (lbl) => (lbl.charCodeAt(0) - 65) * state.show.perRow + Number(lbl.slice(1)) - 1;
const tierOf = (lbl) => state.show.rowTiers[lbl.charCodeAt(0) - 65];
const priceOf = (lbl) => state.show.prices[tierOf(lbl)];

function fmtDate(iso) {
  const d = new Date(iso);
  return d.toLocaleDateString("en-GB", { weekday: "short", day: "numeric", month: "short" }) + ", " +
    d.toLocaleTimeString("en-GB", { hour: "2-digit", minute: "2-digit" });
}

// ------------------------------------------------------------------ shows

async function loadShows() {
  state.shows = await api("/api/shows");
  renderShows();
  const wanted = params.get("show");
  const first = state.shows.find((s) => s.id === wanted) || state.shows[0];
  await openShow(first.id);
}

function renderShows() {
  $("#shows").replaceChildren(...state.shows.map((s) => {
    const b = document.createElement("button");
    b.type = "button";
    b.className = "show" + (state.show && state.show.id === s.id ? " is-active" : "");
    b.innerHTML = `<h3></h3><p></p><div class="meta"><span></span><b></b></div>`;
    b.querySelector("h3").textContent = s.title;
    b.querySelector("p").textContent = `${fmtDate(s.startsAt)}, ${s.subtitle}`;
    b.querySelector(".meta span").textContent = `${s.free} of ${s.capacity} seats left`;
    b.querySelector(".meta b").textContent = `from ${money(s.fromCents)}`;
    b.addEventListener("click", () => openShow(s.id));
    return b;
  }));
}

async function openShow(id) {
  if (state.hold) {
    toast("Book or release your held seats before switching shows.", true);
    return;
  }
  const show = await api(`/api/shows/${id}`);
  state.show = show;
  state.seats = show.seats;
  state.selected.clear();
  $("#showTitle").textContent = show.title;
  $("#showMeta").textContent = `${fmtDate(show.startsAt)}, ${show.venue}`;
  const url = new URL(location.href);
  url.searchParams.set("show", id);
  history.replaceState(null, "", url);
  renderShows();
  buildMap();
  renderTierKey();
  updatePick();
  setViewers(show.viewers);
  connect(id);
  if (state.view === "office") loadStats();
}

// ------------------------------------------------------------------ map

function buildMap() {
  const { rows, perRow } = state.show;
  const map = $("#map");
  const frag = document.createDocumentFragment();
  for (let r = 0; r < rows; r++) {
    const row = document.createElement("div");
    row.className = "row";
    row.setAttribute("role", "row");
    const letter = String.fromCharCode(65 + r);
    row.append(rowLabel(letter));
    for (let n = 1; n <= perRow; n++) {
      const lbl = letter + n;
      const seat = document.createElement("button");
      seat.type = "button";
      seat.className = "seat";
      seat.dataset.seat = lbl;
      seat.dataset.tier = state.show.rowTiers[r];
      seat.textContent = n;
      seat.setAttribute("role", "gridcell");
      row.append(seat);
      if (AISLES_AFTER.has(n) && n < perRow) {
        const gap = document.createElement("span");
        gap.className = "aisle";
        row.append(gap);
      }
    }
    row.append(rowLabel(letter));
    frag.append(row);
  }
  map.replaceChildren(frag);
  paintSeats();
}

function rowLabel(text) {
  const s = document.createElement("span");
  s.className = "row-label";
  s.textContent = text;
  return s;
}

function paintSeats() {
  const mine = new Set(state.hold ? state.hold.seats : []);
  for (const el of $("#map").querySelectorAll(".seat")) {
    const lbl = el.dataset.seat;
    const st = state.seats[indexOf(lbl)];
    const isMine = mine.has(lbl);
    const picked = state.selected.has(lbl);
    el.className = "seat" + (isMine ? " mine" : picked ? " picked" : st === "H" ? " held" : st === "S" ? " sold" : "");
    el.disabled = !isMine && st !== "F";
    const status = isMine ? "held for you" : picked ? "selected" : st === "F" ? "available" : st === "H" ? "held by someone" : "sold";
    el.setAttribute("aria-label", `Row ${lbl[0]} seat ${lbl.slice(1)}, ${TIER_NAMES[el.dataset.tier]}, ${money(priceOf(lbl))}, ${status}`);
    el.setAttribute("aria-pressed", picked ? "true" : "false");
  }
}

$("#map").addEventListener("click", (e) => {
  const el = e.target.closest(".seat");
  if (!el || el.disabled || state.hold) return;
  const lbl = el.dataset.seat;
  if (state.selected.has(lbl)) state.selected.delete(lbl);
  else if (state.selected.size >= state.show.maxPerHold) {
    toast(`You can hold up to ${state.show.maxPerHold} seats at a time.`, true);
    return;
  } else state.selected.add(lbl);
  paintSeats();
  updatePick();
});

function renderTierKey() {
  $("#tierKey").replaceChildren(...Object.keys(TIER_NAMES).map((t) => {
    const li = document.createElement("li");
    const i = document.createElement("i");
    i.style.setProperty("border-color", TIER_COLORS[t]);
    const b = document.createElement("b");
    b.textContent = money(state.show.prices[t]);
    li.append(i, `${TIER_NAMES[t]} `, b);
    return li;
  }));
}

function seatItems(labels) {
  const sorted = [...labels].sort((a, b) => indexOf(a) - indexOf(b));
  return sorted.map((lbl) => {
    const li = document.createElement("li");
    const left = document.createElement("span");
    left.textContent = lbl;
    const em = document.createElement("em");
    em.textContent = TIER_NAMES[tierOf(lbl)];
    left.append(em);
    const right = document.createElement("span");
    right.textContent = money(priceOf(lbl));
    li.append(left, right);
    return li;
  });
}

function updatePick() {
  const labels = [...state.selected];
  $("#pickList").replaceChildren(...seatItems(labels));
  $("#pickTotal").textContent = money(labels.reduce((sum, l) => sum + priceOf(l), 0));
  $("#holdBtn").disabled = labels.length === 0;
  $("#pickHint").textContent = labels.length
    ? `${labels.length} seat${labels.length > 1 ? "s" : ""} picked.`
    : `Click free seats on the map. Up to ${state.show.maxPerHold} at a time.`;
}

// ------------------------------------------------------------------ live stream

function connect(id) {
  if (state.stream) state.stream.close();
  if (params.has("snapshot")) return; // screenshot mode: no open connection, so headless browsers can finish
  const es = new EventSource(`/api/shows/${id}/stream`);
  state.stream = es;
  es.addEventListener("seats", (e) => applySeats(JSON.parse(e.data).seats));
  es.addEventListener("viewers", (e) => setViewers(JSON.parse(e.data).viewers));
  es.onopen = () => $("#live").classList.add("is-on");
  es.onerror = () => {
    $("#live").classList.remove("is-on");
    $("#liveText").textContent = "Reconnecting";
  };
}

function applySeats(seats) {
  if (!state.show) return;
  const lost = [];
  if (!state.holding) for (const lbl of state.selected) {
    if (seats[indexOf(lbl)] !== "F") {
      state.selected.delete(lbl);
      lost.push(lbl);
    }
  }
  state.seats = seats;
  paintSeats();
  if (lost.length) {
    updatePick();
    for (const lbl of lost) $(`.seat[data-seat="${lbl}"]`)?.classList.add("flash");
    toast(`Someone just took ${lost.join(", ")}.`, true);
  }
  const summary = state.shows.find((s) => s.id === state.show.id);
  if (summary) {
    summary.free = [...seats].filter((c) => c === "F").length;
    renderShows();
  }
  if (state.view === "office") loadStats();
}

function setViewers(n) {
  $("#liveText").textContent = `Live, ${n} watching`;
  $("#kViewers").textContent = n;
}

// ------------------------------------------------------------------ hold and checkout

$("#holdBtn").addEventListener("click", async () => {
  const btn = $("#holdBtn");
  btn.disabled = true;
  state.holding = true;
  try {
    const hold = await api(`/api/shows/${state.show.id}/holds`, {
      method: "POST",
      body: JSON.stringify({ seats: [...state.selected].join(",") }),
    });
    hold.skew = hold.serverNow - Date.now();
    hold.ttl = hold.expiresAt - hold.serverNow;
    state.hold = hold;
    state.selected.clear();
    showPanel("hold");
    $("#holdList").replaceChildren(...seatItems(hold.seats));
    $("#holdTotal").textContent = money(hold.totalCents);
    $("#name").value = "";
    $("#nameError").textContent = "";
    paintSeats();
    tick();
    state.timer = setInterval(tick, 1000);
    $("#name").focus();
  } catch (err) {
    toast(err.message, true);
    // Drop picks that someone else took while the request was out, then redraw.
    for (const lbl of [...state.selected]) if (state.seats[indexOf(lbl)] !== "F") state.selected.delete(lbl);
    paintSeats();
    updatePick();
  } finally {
    state.holding = false;
  }
});

function tick() {
  if (!state.hold) return;
  const left = Math.max(0, state.hold.expiresAt - (Date.now() + state.hold.skew));
  const s = Math.ceil(left / 1000);
  $("#timer").textContent = `${Math.floor(s / 60)}:${String(s % 60).padStart(2, "0")}`;
  $("#timer").parentElement.classList.toggle("urgent", s <= 30);
  $("#timerBar").style.setProperty("transform", `scaleX(${left / state.hold.ttl})`);
  if (left <= 0) {
    endHold();
    toast("Your hold expired and the seats were released.", true);
  }
}

function endHold() {
  clearInterval(state.timer);
  state.hold = null;
  showPanel("pick");
  paintSeats();
  updatePick();
}

$("#checkoutForm").addEventListener("submit", async (e) => {
  e.preventDefault();
  const name = $("#name").value.trim();
  if (name.length < 2) {
    $("#nameError").textContent = "Enter the name for the tickets.";
    $("#name").focus();
    return;
  }
  $("#bookBtn").disabled = true;
  try {
    const order = await api(`/api/holds/${state.hold.holdId}/checkout`, {
      method: "POST",
      body: JSON.stringify({ name }),
    });
    clearInterval(state.timer);
    state.hold = null;
    $("#ticketShow").textContent = order.show;
    $("#ticketCode").textContent = order.code;
    $("#ticketName").textContent = order.name;
    $("#ticketSeats").textContent = order.seats.join(", ");
    $("#ticketTotal").textContent = money(order.totalCents);
    showPanel("ticket");
    paintSeats();
  } catch (err) {
    if (err.status === 410 || err.status === 404) {
      endHold();
      toast(err.message, true);
    } else {
      $("#nameError").textContent = err.message;
    }
  } finally {
    $("#bookBtn").disabled = false;
  }
});

$("#releaseBtn").addEventListener("click", async () => {
  const id = state.hold && state.hold.holdId;
  endHold();
  if (id) await api(`/api/holds/${id}`, { method: "DELETE" }).catch(() => {});
});

$("#againBtn").addEventListener("click", () => showPanel("pick"));

function showPanel(which) {
  $("#pickPanel").hidden = which !== "pick";
  $("#holdPanel").hidden = which !== "hold";
  $("#ticketPanel").hidden = which !== "ticket";
}

// Give seats back if the tab closes mid-hold, instead of locking them for five minutes.
addEventListener("pagehide", () => {
  if (state.hold) fetch(`/api/holds/${state.hold.holdId}`, { method: "DELETE", keepalive: true });
});

// ------------------------------------------------------------------ box office

async function loadStats() {
  if (!state.show) return;
  const s = await api(`/api/shows/${state.show.id}/stats`);
  $("#kSold").textContent = s.sold;
  $("#kSoldOf").textContent = `of ${s.capacity} seats`;
  $("#kRevenue").textContent = (s.revenueCents / 100).toLocaleString("en-US");
  $("#kOcc").textContent = `${Math.round((s.sold / s.capacity) * 100)}%`;
  $("#kHeld").textContent = `${s.held} seat${s.held === 1 ? "" : "s"} on hold now`;
  setViewers(s.viewers);

  $("#tierBars").replaceChildren(...s.tiers.map((t) => {
    const row = document.createElement("div");
    row.className = "tier-row";
    row.innerHTML = `<header><span></span><span></span></header><div class="tier-track"><i></i></div>`;
    row.querySelector("header span").textContent = `${TIER_NAMES[t.tier]}, ${money(t.priceCents)}`;
    row.querySelector("header span:last-child").textContent = `${t.sold} / ${t.capacity}`;
    const bar = row.querySelector("i");
    bar.style.setProperty("background", TIER_COLORS[t.tier]);
    bar.style.setProperty("transform", `scaleX(${t.sold / t.capacity})`);
    return row;
  }));

  const list = $("#recent");
  if (!s.recent.length) {
    const li = document.createElement("li");
    li.className = "empty";
    li.textContent = "No online bookings yet for this show. Book a seat and it shows up here.";
    list.replaceChildren(li);
    return;
  }
  list.replaceChildren(...s.recent.map((o) => {
    const li = document.createElement("li");
    li.innerHTML = `<span class="code"></span><span><b></b><small></small></span><span></span>`;
    li.querySelector(".code").textContent = o.code;
    li.querySelector("b").textContent = o.name;
    li.querySelector("small").textContent = `${o.seats.join(", ")}, ${new Date(o.at).toLocaleTimeString("en-GB", { hour: "2-digit", minute: "2-digit" })}`;
    li.querySelector("span:last-child").textContent = money(o.totalCents);
    return li;
  }));
}

function setView(view) {
  state.view = view;
  for (const t of document.querySelectorAll(".tab")) t.classList.toggle("is-active", t.dataset.view === view);
  $("#view-book").hidden = view !== "book";
  $("#view-office").hidden = view !== "office";
  const url = new URL(location.href);
  if (view === "office") url.searchParams.set("view", "office");
  else url.searchParams.delete("view");
  history.replaceState(null, "", url);
  if (view === "office") loadStats().catch((err) => toast(err.message, true));
}

for (const t of document.querySelectorAll(".tab")) t.addEventListener("click", () => setView(t.dataset.view));

// ------------------------------------------------------------------ start

setView(state.view);
loadShows()
  .then(async () => {
    // ?demo=pick preselects a few free seats, used for screenshots.
    if (params.get("demo") === "pick") {
      const free = [];
      for (let i = 0; i < state.seats.length && free.length < 3; i++) {
        if (state.seats[i] === "F" && state.show.rowTiers[Math.floor(i / state.show.perRow)] === "STANDARD") free.push(label(i));
      }
      free.forEach((l) => state.selected.add(l));
      paintSeats();
      updatePick();
    }
  })
  .catch((err) => toast(`Could not reach the server: ${err.message}`, true));
