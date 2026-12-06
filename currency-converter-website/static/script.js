const $ = (id) => document.getElementById(id);

let loggedIn = false;

// ---------- small helpers ----------
async function getJson(url) {
  const res = await fetch(url);
  return res.json();
}

async function postForm(url, params) {
  const res = await fetch(url, {
    method: "POST",
    headers: { "Content-Type": "application/x-www-form-urlencoded" },
    body: new URLSearchParams(params)
  });
  return res.json();
}

function showError(message) {
  $("result").hidden = true;
  $("error").textContent = message;
  $("error").hidden = false;
}

// ---------- user area (top right) ----------
async function loadMe() {
  const me = await getJson("/api/me");
  loggedIn = me.loggedIn;

  const area = $("userArea");
  area.innerHTML = "";

  if (loggedIn) {
    const hi = document.createElement("span");
    hi.textContent = "Hi, " + me.username;
    const btn = document.createElement("button");
    btn.textContent = "Logout";
    btn.addEventListener("click", async function () {
      await postForm("/api/logout", {});
      window.location.reload();
    });
    area.append(hi, btn);
  } else {
    const link = document.createElement("a");
    link.href = "login.html";
    link.textContent = "Login / Register";
    area.append(link);
  }

  $("favCard").hidden = !loggedIn;
  $("histCard").hidden = !loggedIn;
  if (loggedIn) {
    loadFavorites();
    loadHistory();
  }
}

// ---------- currencies + convert ----------
async function loadCurrencies() {
  const data = await getJson("/api/rates");
  Object.keys(data.rates).forEach(function (code) {
    $("from").add(new Option(code, code));
    $("to").add(new Option(code, code));
  });
  $("from").value = "USD";
  $("to").value = "INR";
  showSource(data.source);
}

function showSource(source) {
  $("source").textContent = source === "live" ? "Live exchange rates" : "Offline sample rates";
}

async function convert() {
  $("error").hidden = true;

  const amount = $("amount").value;
  if (amount === "" || Number(amount) < 0) {
    showError("Please enter a valid amount.");
    return;
  }

  const url = "/api/convert?from=" + $("from").value +
              "&to=" + $("to").value +
              "&amount=" + encodeURIComponent(amount);

  try {
    const data = await getJson(url);
    if (data.error) {
      showError(data.error);
      return;
    }

    $("resultText").textContent =
      Number(data.amount).toLocaleString() + " " + data.from + " = " +
      Number(data.result).toLocaleString(undefined, { maximumFractionDigits: 2 }) + " " + data.to;
    $("rateText").textContent = "1 " + data.from + " = " + Number(data.rate).toFixed(4) + " " + data.to;
    $("result").hidden = false;
    showSource(data.source);

    loadChart();
    if (loggedIn) loadHistory();
  } catch (e) {
    showError("Something went wrong. Try again.");
  }
}

// ---------- favourites ----------
async function saveFavorite() {
  if (!loggedIn) {
    showError("Please login to save favourite pairs.");
    return;
  }
  $("error").hidden = true;
  const data = await postForm("/api/favorites/add", { from: $("from").value, to: $("to").value });
  if (data.error) {
    showError(data.error);
    return;
  }
  loadFavorites();
}

async function loadFavorites() {
  const list = await getJson("/api/favorites");
  const box = $("favList");
  box.innerHTML = "";
  $("favEmpty").hidden = list.length > 0;

  list.forEach(function (fav) {
    const chip = document.createElement("span");
    chip.className = "chip";

    const use = document.createElement("button");
    use.textContent = fav.from + " \u2192 " + fav.to;
    use.addEventListener("click", function () {
      $("from").value = fav.from;
      $("to").value = fav.to;
      convert();
    });

    const remove = document.createElement("button");
    remove.className = "x";
    remove.textContent = "\u2715";
    remove.title = "Remove";
    remove.addEventListener("click", async function () {
      await postForm("/api/favorites/remove", { from: fav.from, to: fav.to });
      loadFavorites();
    });

    chip.append(use, remove);
    box.append(chip);
  });
}

// ---------- history ----------
async function loadHistory() {
  const list = await getJson("/api/history");
  const ul = $("histList");
  ul.innerHTML = "";
  $("histEmpty").hidden = list.length > 0;

  list.forEach(function (item) {
    const li = document.createElement("li");
    li.textContent =
      Number(item.amount).toLocaleString() + " " + item.from + " \u2192 " +
      Number(item.result).toLocaleString(undefined, { maximumFractionDigits: 2 }) + " " + item.to;
    const time = document.createElement("span");
    time.className = "t";
    time.textContent = item.time.slice(0, 16);
    li.append(time);
    ul.append(li);
  });
}

async function clearHistory() {
  await postForm("/api/history/clear", {});
  loadHistory();
}

// ---------- chart (last 30 days) ----------
async function loadChart() {
  const from = $("from").value;
  const to = $("to").value;
  const info = $("chartInfo");

  const data = await getJson("/api/chart?from=" + from + "&to=" + to);
  if (data.error) {
    info.textContent = data.error;
    drawChart([]);
    return;
  }

  const points = data.points;
  if (points.length < 2) {
    info.textContent = "Not enough data to draw a chart.";
    drawChart([]);
    return;
  }

  const first = points[0].rate;
  const last = points[points.length - 1].rate;
  const change = ((last - first) / first) * 100;
  info.textContent = "1 " + from + " in " + to + ": " + first.toFixed(4) + " \u2192 " + last.toFixed(4) +
    " (" + (change >= 0 ? "+" : "") + change.toFixed(2) + "%)";
  drawChart(points);
}

function drawChart(points) {
  const canvas = $("chart");
  const ratio = window.devicePixelRatio || 1;
  const w = canvas.clientWidth;
  const h = 180;
  canvas.width = w * ratio;
  canvas.height = h * ratio;

  const ctx = canvas.getContext("2d");
  ctx.setTransform(ratio, 0, 0, ratio, 0, 0);
  ctx.clearRect(0, 0, w, h);
  if (points.length < 2) return;

  const values = points.map(function (p) { return p.rate; });
  let min = Math.min.apply(null, values);
  let max = Math.max.apply(null, values);
  const pad = (max - min) * 0.1 || max * 0.01;
  min -= pad;
  max += pad;

  const left = 8, right = 8, top = 14, bottom = 24;
  const x = function (i) { return left + (w - left - right) * (i / (points.length - 1)); };
  const y = function (v) { return top + (h - top - bottom) * (1 - (v - min) / (max - min)); };

  // line
  ctx.strokeStyle = "#4f46e5";
  ctx.lineWidth = 2;
  ctx.beginPath();
  points.forEach(function (p, i) {
    if (i === 0) ctx.moveTo(x(i), y(p.rate));
    else ctx.lineTo(x(i), y(p.rate));
  });
  ctx.stroke();

  // last point
  ctx.fillStyle = "#4f46e5";
  ctx.beginPath();
  ctx.arc(x(points.length - 1), y(values[values.length - 1]), 4, 0, Math.PI * 2);
  ctx.fill();

  // date labels
  ctx.fillStyle = "#9ca3af";
  ctx.font = "11px sans-serif";
  ctx.textAlign = "left";
  ctx.fillText(points[0].date, left, h - 6);
  ctx.textAlign = "right";
  ctx.fillText(points[points.length - 1].date, w - right, h - 6);
}

// ---------- events + start ----------
$("convert").addEventListener("click", convert);
$("saveFav").addEventListener("click", saveFavorite);
$("clearHist").addEventListener("click", clearHistory);
$("swap").addEventListener("click", function () {
  const temp = $("from").value;
  $("from").value = $("to").value;
  $("to").value = temp;
  convert();
});
$("amount").addEventListener("keydown", function (e) {
  if (e.key === "Enter") convert();
});

async function start() {
  try {
    await loadCurrencies();
    await loadMe();
    convert();
  } catch (e) {
    showError("Could not connect to the server.");
  }
}

start();
