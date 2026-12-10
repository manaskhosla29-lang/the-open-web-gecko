(function () {
  if (window.__owBridgeBooted) return;
  window.__owBridgeBooted = true;

  let port = null;
  let isUnloading = false;
  let navTimers = [];

  function clearNavTimers() {
    for (const id of navTimers) {
      clearTimeout(id);
      clearInterval(id);
    }
    navTimers = [];
  }

  window.addEventListener("beforeunload", () => {
    isUnloading = true;
    clearNavTimers();
  });

  function isLoggedInDom() {
    return !!(
      document.querySelector('a[onclick*="funSetFormId"]') ||
      document.querySelector('[onclick*="funSetFormId"]') ||
      (window.wrappedJSObject && typeof window.wrappedJSObject.funSetFormId === "function")
    );
  }

  function isLoginDom() {
    return !!(
      document.getElementById("username") ||
      document.querySelector('input[name="txtAN"]') ||
      document.querySelector('input[type="password"]')
    );
  }

  function autofillLogin(username, password) {
    const u = document.getElementById("username") || document.querySelector('input[name="txtAN"]');
    const p = document.getElementById("password") || document.querySelector('input[type="password"]');
    const c = document.getElementById("captcha") || document.querySelector('input[name="ccode"]');
    if (u && username && !u.dataset.owFilled) {
      u.dataset.owFilled = "1";
      u.value = username;
      u.dispatchEvent(new Event("input", { bubbles: true }));
      u.dispatchEvent(new Event("change", { bubbles: true }));
    }
    if (p && password && !p.dataset.owFilled) {
      p.dataset.owFilled = "1";
      p.value = password;
      p.dispatchEvent(new Event("input", { bubbles: true }));
      p.dispatchEvent(new Event("change", { bubbles: true }));
    }
    if (c && username) {
      try {
        c.focus();
        c.scrollIntoView({ behavior: "smooth", block: "center" });
      } catch (e) {}
    }
  }

  function matchesStepMarker(step) {
    const main = document.getElementById("divMainDetails");
    const fullTxt = ((main ? main.innerText : "") + "\n" + (document.body ? document.body.innerText : "")).trim();
    switch (Number(step)) {
      case 0: return /general details|register no\.|student name/i.test(fullTxt);
      case 1: return (/max\.\s*hours/i.test(fullTxt) && /att\.\s*hours/i.test(fullTxt)) || (/course wise attendance/i.test(fullTxt) && /total percentage/i.test(fullTxt));
      case 2: return /mark\s*\/\s*max/i.test(fullTxt);
      case 3: return !!document.querySelector("#subjectTab") || /assigned faculty/i.test(fullTxt);
      case 4: return !!document.querySelector("#divAcademicCalenderDetails .ac-tr, tr.ac-tr");
      case 5: return /provisional results|no online results/i.test(fullTxt);
      case 6: return /exam time table/i.test(fullTxt) && (/date\s*&\s*session/i.test(fullTxt) || /subject code/i.test(fullTxt));
      default: return fullTxt.length > 80;
    }
  }

  function getSectionHtml(step) {
    const main = document.getElementById("divMainDetails");
    let out = main ? main.innerHTML : "";
    const ac = document.getElementById("divAcademicCalenderDetails");
    if (ac && (!main || !main.contains(ac))) {
      out += "\n" + ac.outerHTML;
    }
    if (Number(step) >= 0) {
      const s = Number(step);
      const hasInOut =
        (s === 0 && /general details|register no/i.test(out)) ||
        (s === 1 && (/max\.\s*hours/i.test(out) || /total percentage/i.test(out))) ||
        (s === 2 && /mark\s*\/\s*max/i.test(out)) ||
        (s === 3 && (/subjectTab/i.test(out) || /assigned faculty/i.test(out))) ||
        (s === 4 && /ac-tr/i.test(out)) ||
        (s === 5 && /provisional results/i.test(out)) ||
        (s === 6 && /exam time table/i.test(out));
      if (!hasInOut && document.body) {
        out = document.body.innerHTML;
      }
    }
    if (!out.trim() && document.body) {
      out = document.body.innerHTML;
    }
    return out;
  }

  async function fetchMarkComponentsHtml() {
    try {
      const btns = Array.from(document.querySelectorAll('button[onclick*="funViewComponentWiseMarks"], [onclick*="funViewComponentWiseMarks"]'));
      if (!btns.length) return "";
      const url = new URL("../../students/report/studentInternalMarkDetailsInner.jsp", window.location.href).href;
      const tasks = [];
      const seen = new Set();

      for (const btn of btns) {
        const oc = btn.getAttribute("onclick") || "";
        const m = oc.match(/funViewComponentWiseMarks\(\s*['"]([^'"]+)['"]\s*,\s*['"]([^'"]+)['"][\s\S]*?,\s*['"]?(\d+)['"]?\s*\)/);
        if (!m) continue;
        const subId = m[1];
        const code = m[2];
        const status = m[3] || "1";
        if (seen.has(code)) continue;
        seen.add(code);

        const body = "iden=1&hdnSubjectId=" + encodeURIComponent(subId) + "&status=" + encodeURIComponent(status);
        tasks.push(
          fetch(url, {
            method: "POST",
            credentials: "include",
            headers: {
              "Content-Type": "application/x-www-form-urlencoded; charset=UTF-8",
              "X-Requested-With": "XMLHttpRequest"
            },
            body: body
          })
            .then((r) => (r.ok ? r.text() : ""))
            .then((txt) => {
              if (!txt || !txt.trim()) return "";
              return '<div class="ow-mark-components" data-code="' + code.replace(/"/g, "") + '" data-subject-id="' + subId.replace(/"/g, "") + '">' + txt + "</div>";
            })
            .catch(() => "")
        );
      }

      if (!tasks.length) return "";
      const timeoutPromise = new Promise((resolve) => setTimeout(() => resolve([]), 5500));
      const results = await Promise.race([Promise.all(tasks), timeoutPromise]);
      return Array.isArray(results) ? results.filter(Boolean).join("\n") : "";
    } catch (e) {
      return "";
    }
  }

  function getTextPreview() {
    const main = document.getElementById("divMainDetails") || document.body;
    const raw = main ? (main.innerText || "") : "";
    return raw.replace(/\s+/g, " ").trim().slice(0, 220);
  }

  function sendPort(obj) {
    if (!port) return;
    try {
      port.postMessage(obj);
    } catch (e) {}
  }

  function callWrapped(numId) {
    try {
      const w = window.wrappedJSObject;
      if (w && typeof w.funSetFormId === "function") {
        w.funSetFormId(numId);
        return { ok: true, method: "wrappedJSObject" };
      }
      return { ok: false, method: "wrappedJSObject", err: "not_a_function" };
    } catch (e) {
      return { ok: false, method: "wrappedJSObject", err: String(e) };
    }
  }

  function clickMenuLink(numId) {
    try {
      const rx = new RegExp("funSetFormId\\s*\\(\\s*['\"]?" + numId + "['\"]?\\s*[,)]");
      const links = document.querySelectorAll('a[onclick*="funSetFormId"], [onclick*="funSetFormId"], a[href*="funSetFormId"]');
      for (const el of links) {
        const attr = (el.getAttribute("onclick") || "") + " " + (el.getAttribute("href") || "");
        if (rx.test(attr)) {
          el.dispatchEvent(new MouseEvent("click", { bubbles: true, cancelable: true, view: window }));
          el.click();
          return { ok: true, method: "menuClick" };
        }
      }
      return { ok: false, method: "menuClick", err: "no_link" };
    } catch (e) {
      return { ok: false, method: "menuClick", err: String(e) };
    }
  }

  function runScriptTag(numId) {
    try {
      const s = document.createElement("script");
      s.textContent = "try{if(typeof funSetFormId==='function'){funSetFormId(" + numId + ");}}catch(e){}";
      (document.head || document.documentElement).appendChild(s);
      s.remove();
      return { ok: true, method: "scriptTag" };
    } catch (e) {
      return { ok: false, method: "scriptTag", err: String(e) };
    }
  }

  async function finalizeAndSendSection(numStep, matched, note, baseHtml) {
    let finalHtml = baseHtml || "";
    if (Number(numStep) === 2 && matched) {
      const compHtml = await fetchMarkComponentsHtml();
      if (compHtml) {
        finalHtml += "\n" + compHtml;
      }
    }
    if (isUnloading) return;
    sendPort({
      type: "SECTION_DATA",
      step: numStep,
      matched: matched,
      chars: finalHtml.length,
      note: note,
      preview: getTextPreview(),
      html: finalHtml
    });
  }

  function waitAndCapture(step) {
    clearNavTimers();
    const numStep = Number(step);
    const startedAt = Date.now();
    let done = false;
    const iv = setInterval(() => {
      if (done || isUnloading) {
        clearInterval(iv);
        return;
      }
      const elapsed = Date.now() - startedAt;
      const matched = matchesStepMarker(numStep);
      const html = getSectionHtml(numStep);

      if ((matched && html.trim().length > 40) || elapsed >= 10000) {
        done = true;
        clearInterval(iv);
        finalizeAndSendSection(numStep, matched, "reload_capture matched=" + matched + " ms=" + elapsed, html);
      }
    }, 200);
    navTimers.push(iv);
  }

  function triggerNavigation(formId, step) {
    clearNavTimers();
    const numId = Number(formId);
    const numStep = Number(step);
    const prevHtml = getSectionHtml(-1);
    const startedAt = Date.now();
    const trace = [];
    let done = false;

    const r1 = callWrapped(numId);
    trace.push(r1.method + ":" + (r1.ok ? "ok" : r1.err));

    if (!r1.ok) {
      const r2 = clickMenuLink(numId);
      trace.push(r2.method + ":" + (r2.ok ? "ok" : r2.err));
      if (!r2.ok) {
        const r3 = runScriptTag(numId);
        trace.push(r3.method + ":" + (r3.ok ? "ok" : r3.err));
      }
    }

    navTimers.push(setTimeout(() => {
      if (isUnloading || done) return;
      if (!matchesStepMarker(numStep) && getSectionHtml(-1) === prevHtml) {
        const r2 = clickMenuLink(numId);
        trace.push("retry1200_" + r2.method + ":" + (r2.ok ? "ok" : r2.err));
      }
    }, 1200));

    navTimers.push(setTimeout(() => {
      if (isUnloading || done) return;
      if (!matchesStepMarker(numStep) && getSectionHtml(-1) === prevHtml) {
        const r3 = runScriptTag(numId);
        trace.push("retry2400_" + r3.method + ":" + (r3.ok ? "ok" : r3.err));
      }
    }, 2400));

    const ajaxWatch = setInterval(() => {
      if (done || isUnloading) {
        clearInterval(ajaxWatch);
        return;
      }
      const elapsed = Date.now() - startedAt;
      const curHtml = getSectionHtml(numStep);
      const matched = matchesStepMarker(numStep);
      const changed = curHtml !== prevHtml && curHtml.trim().length > 60;

      if ((matched && (changed || elapsed >= 1500)) || elapsed >= 9000) {
        done = true;
        clearInterval(ajaxWatch);
        finalizeAndSendSection(numStep, matched, "same_page matched=" + matched + " ms=" + elapsed + " [" + trace.join("; ") + "]", curHtml);
      }
    }, 250);
    navTimers.push(ajaxWatch);
  }

  function handleCommand(cmd) {
    if (!cmd || !cmd.action) return;
    if (cmd.action === "AUTOFILL") {
      autofillLogin(cmd.username || "", cmd.password || "");
    } else if (cmd.action === "NAVIGATE_FORM") {
      triggerNavigation(cmd.formId, cmd.step);
    } else if (cmd.action === "CAPTURE_SECTION") {
      waitAndCapture(cmd.step);
    }
  }

  function connectAndAnnounce() {
    try {
      port = browser.runtime.connectNative("srmBridge");
    } catch (e) {
      try {
        port = browser.runtime.connect({ name: "srmBridgeProxy" });
      } catch (e2) {
        return;
      }
    }

    port.onMessage.addListener((msg) => {
      handleCommand(msg);
    });

    if (isLoggedInDom()) {
      let fnSrc = "";
      try {
        if (window.wrappedJSObject && typeof window.wrappedJSObject.funSetFormId === "function") {
          fnSrc = String(window.wrappedJSObject.funSetFormId).replace(/\s+/g, " ").slice(0, 220);
        }
      } catch (e) {}
      const linkCount = document.querySelectorAll('[onclick*="funSetFormId"]').length;
      sendPort({
        type: "PAGE_LOADED",
        state: "PORTAL",
        url: window.location.href,
        fnSrc: fnSrc,
        linkCount: linkCount,
        hasMain: !!document.getElementById("divMainDetails"),
        preview: getTextPreview()
      });
    } else if (isLoginDom()) {
      sendPort({
        type: "PAGE_LOADED",
        state: "LOGIN",
        url: window.location.href
      });
    }
  }

  setTimeout(connectAndAnnounce, 200);
})();