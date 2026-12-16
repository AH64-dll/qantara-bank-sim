(function () {
  var urlLang = new URLSearchParams(window.location.search).get("lang");
  var lang = urlLang === "ar" ? "ar" : "en";
  var prevReqs = null;
  var prevAt = null;
  var lastData = null;

  function fmtNum(n, digits) {
    if (n === null || n === undefined || Number.isNaN(n)) return "—";
    var loc = lang === "ar" ? "ar-EG" : "en-US";
    return new Intl.NumberFormat(loc, {
      minimumFractionDigits: digits || 0,
      maximumFractionDigits: digits || 0
    }).format(n);
  }

  function applyLang() {
    document.documentElement.lang = lang === "ar" ? "ar-EG" : "en";
    document.documentElement.dir = lang === "ar" ? "rtl" : "ltr";
    document.querySelectorAll("[data-en][data-ar]").forEach(function (el) {
      el.textContent = el.getAttribute(lang === "ar" ? "data-ar" : "data-en");
    });
    document.getElementById("lang-btn").textContent = lang === "ar" ? "English (EN)" : "العربية (AR)";
    if (lastData) render(lastData);
  }

  function parseProm(text) {
    var gauges = {};
    var reqByRoute = {};
    var totalReqs = 0;
    var latBuckets = {};
    var latCount = 0;
    var latSum = 0;
    var routeSum = {};
    var routeCnt = {};
    var sseBuckets = {};
    var sseCount = 0;
    var declines = {};
    var buildLabels = "";

    text.split("\n").forEach(function (line) {
      if (!line || line[0] === "#") return;
      var sp = line.lastIndexOf(" ");
      if (sp < 0) return;
      var val = Number(line.slice(sp + 1));
      var head = line.slice(0, sp);
      var br = head.indexOf("{");
      var name = br >= 0 ? head.slice(0, br) : head;
      var lblRaw = br >= 0 ? head.slice(br + 1, head.lastIndexOf("}")) : "";
      var labels = {};
      if (lblRaw) {
        var re = /([a-zA-Z0-9_]+)="((?:\\"|[^"])*)"/g;
        var m;
        while ((m = re.exec(lblRaw)) !== null) {
          labels[m[1]] = m[2];
        }
      }
      if (name === "bank_build_info") buildLabels = lblRaw;
      else if (name === "bank_http_requests_total") {
        totalReqs += val;
        var r = labels.route || "other";
        reqByRoute[r] = (reqByRoute[r] || 0) + val;
      } else if (name === "bank_http_request_duration_seconds_bucket") {
        var le = labels.le || "+Inf";
        latBuckets[le] = (latBuckets[le] || 0) + val;
      } else if (name === "bank_http_request_duration_seconds_count") {
        latCount += val;
        var r2 = labels.route || "other";
        routeCnt[r2] = (routeCnt[r2] || 0) + val;
      } else if (name === "bank_http_request_duration_seconds_sum") {
        latSum += val;
        var r3 = labels.route || "other";
        routeSum[r3] = (routeSum[r3] || 0) + val;
      } else if (name === "bank_sse_delivery_latency_seconds_bucket") {
        var le2 = labels.le || "+Inf";
        sseBuckets[le2] = (sseBuckets[le2] || 0) + val;
      } else if (name === "bank_sse_delivery_latency_seconds_count") {
        sseCount += val;
      } else if (name === "bank_business_declines_total") {
        declines[labels.code || "UNKNOWN"] = val;
      } else {
        gauges[name] = val;
      }
    });
    return {
      gauges: gauges,
      reqByRoute: reqByRoute,
      totalReqs: totalReqs,
      latBuckets: latBuckets,
      latCount: latCount,
      latSum: latSum,
      routeSum: routeSum,
      routeCnt: routeCnt,
      sseBuckets: sseBuckets,
      sseCount: sseCount,
      declines: declines,
      buildLabels: buildLabels
    };
  }

  function quantileMs(buckets, total, q) {
    if (!total || total <= 0) return 0;
    var target = total * q;
    var keys = Object.keys(buckets).filter(function (k) { return k !== "+Inf"; })
      .map(Number).sort(function (a, b) { return a - b; });
    var prevBound = 0;
    var prevCount = 0;
    for (var i = 0; i < keys.length; i++) {
      var b = keys[i];
      var c = buckets[String(b)] || 0;
      if (c >= target) {
        var span = Math.max(c - prevCount, 1);
        var frac = (target - prevCount) / span;
        return (prevBound + frac * (b - prevBound)) * 1000;
      }
      prevBound = b;
      prevCount = c;
    }
    return (keys.length ? keys[keys.length - 1] : 5.0) * 1000;
  }

  function appendCell(tr, text) {
    var td = document.createElement("td");
    td.className = "mono";
    td.textContent = text;
    tr.appendChild(td);
  }

  function render(data) {
    lastData = data;
    var rdy = data.ready;
    var p = data.prom;
    var now = Date.now();
    var rps = 0;
    if (prevReqs !== null && prevAt !== null && now > prevAt && p.totalReqs >= prevReqs) {
      rps = (p.totalReqs - prevReqs) / ((now - prevAt) / 1000);
    }
    prevReqs = p.totalReqs;
    prevAt = now;

    document.getElementById("obs-meta").textContent =
      "env=" + (rdy.envLabel || "SIM") + " · profile=" + (rdy.profile || "local") +
      " · outbox_seq=" + (p.gauges.bank_outbox_latest_seq || 0);

    document.getElementById("val-ready").textContent = rdy.ready
      ? (lang === "ar" ? "جاهز (200)" : "READY (200)")
      : (lang === "ar" ? "معزول / غير جاهز" : "NOT READY (503)");
    var leaseEl = document.getElementById("badge-lease");
    leaseEl.textContent = "token=" + (p.gauges.bank_writer_fencing_token || 0) +
      " · active=" + (p.gauges.bank_writer_lease_active || 0);
    leaseEl.className = "badge " + (rdy.ready ? "ok" : "bad");

    document.getElementById("val-reqs").textContent = fmtNum(p.totalReqs, 0);
    document.getElementById("val-rps").textContent = fmtNum(rps, 1) + " req/s";

    var techErrs = p.gauges.bank_http_technical_errors_total || 0;
    var errRate = p.totalReqs > 0 ? (techErrs / p.totalReqs) * 100 : 0;
    document.getElementById("val-tech-err").textContent =
      fmtNum(techErrs, 0) + " (" + fmtNum(errRate, 3) + "%)";
    var sloErr = document.getElementById("badge-slo-err");
    sloErr.className = "badge " + (errRate <= 0.1 ? "ok" : "bad");
    sloErr.textContent = errRate <= 0.1 ? "SLO PASS (<0.1%)" : "SLO BREACH";

    var p50 = quantileMs(p.latBuckets, p.latCount, 0.5);
    var p95 = quantileMs(p.latBuckets, p.latCount, 0.95);
    var p99 = quantileMs(p.latBuckets, p.latCount, 0.99);
    document.getElementById("val-lat").textContent =
      fmtNum(p50, 1) + " / " + fmtNum(p95, 1) + " / " + fmtNum(p99, 1) + " ms";

    document.getElementById("val-pool").textContent =
      fmtNum(p.gauges.bank_db_pool_active || 0, 0) + " / " +
      fmtNum(p.gauges.bank_db_pool_idle || 0, 0) + " / " +
      fmtNum(p.gauges.bank_db_pool_max || 0, 0);
    document.getElementById("val-pool-to").textContent =
      "timeouts: " + fmtNum(p.gauges.bank_db_pool_borrow_timeouts_total || 0, 0);

    var sseConn = p.gauges.bank_sse_active_connections || 0;
    var within2 = p.sseBuckets["2.0"] !== undefined ? p.sseBuckets["2.0"] : p.sseCount;
    var ssePct = p.sseCount > 0 ? (within2 / p.sseCount) * 100 : 100;
    document.getElementById("val-sse").textContent =
      fmtNum(sseConn, 0) + " · " + fmtNum(ssePct, 1) + "%";
    var sloSse = document.getElementById("badge-slo-sse");
    sloSse.className = "badge " + (ssePct >= 95 ? "ok" : "bad");
    sloSse.textContent = ssePct >= 95 ? "SLO PASS (>=95%)" : "SLO BREACH";

    var tbody = document.getElementById("routes-tbody");
    tbody.replaceChildren();
    Object.keys(p.reqByRoute).sort().forEach(function (route) {
      var tr = document.createElement("tr");
      var cnt = p.routeCnt[route] || 0;
      var avg = cnt > 0 ? ((p.routeSum[route] || 0) / cnt) * 1000 : 0;
      appendCell(tr, route);
      appendCell(tr, fmtNum(p.reqByRoute[route], 0));
      appendCell(tr, fmtNum(avg, 2));
      tbody.appendChild(tr);
    });

    var decKeys = Object.keys(p.declines).sort();
    document.getElementById("declines-list").textContent = decKeys.length
      ? decKeys.map(function (k) { return k + "=" + p.declines[k]; }).join("  ·  ")
      : (lang === "ar" ? "لا يوجد" : "None recorded");
  }

  async function poll() {
    try {
      var [readyRes, metricsRes] = await Promise.all([
        fetch("/readyz", { cache: "no-store" }),
        fetch("/metrics", { cache: "no-store" })
      ]);
      var readyJson = await readyRes.json();
      var metricsText = await metricsRes.text();
      render({ ready: readyJson, prom: parseProm(metricsText) });
    } catch (err) {
      document.getElementById("obs-meta").textContent = "poll error: " + String(err);
    }
  }

  document.getElementById("lang-btn").addEventListener("click", function () {
    lang = lang === "ar" ? "en" : "ar";
    applyLang();
  });
  document.getElementById("refresh-btn").addEventListener("click", poll);
  applyLang();
  poll();
  setInterval(poll, 2000);
})();
