(function () {
  if (window.__owBridgeBooted) return;
  window.__owBridgeBooted = true;

  const STEP_KEY = "ow_expected_step";
  let activeAjaxTimer = null;

  window.addEventListener("beforeunload", () => {
    if (activeAjaxTimer) {
      clearInterval(activeAjaxTimer);
      activeAjaxTimer = null;
    }
  });

  async function sendToAndroid(payload) {
    try {
      return await browser.runtime.sendNativeMessage("srmBridge", payload);
    } catch (e) {
      return await browser.runtime.sendMessage(payload);
    }
  }

  function isLoggedInDom() {
    return !!(
      document.querySelector('a[onclick*="funSetFormId"]') ||
      document.querySelector('a[href*="funSetFormId"]') ||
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

  function matchesStepMarker(step) {
    const main = document.getElementById("divMainDetails");
    const txt = (main ? main.innerText : (document.body ? document.body.innerText : "")) || "";
    const fullTxt = (document.body ? document.body.innerText : txt) || "";
    switch (Number(step)) {
      case 0: return /general details|register no|student name/i.test(fullTxt);
      case 1: return /max\.\s*hours/i.test(fullTxt) && /att\.\s*hours/i.test(fullTxt);
      case 2: return /mark\s*\/\s*max/i.test(fullTxt) || /internal\s*mark/i.test(fullTxt);
      case 3: return !!document.querySelector("#subjectTab") || /assigned faculty/i.test(fullTxt);
      case 4: return !!document.querySelector("tr.ac-tr");
      case 5: return /provisional results|no online results/i.test(fullTxt);
      default: return txt.trim().length > 80;
    }
  }

  function getSectionHtml(step) {
    let out = "";
    const main = document.getElementById("divMainDetails");
    if (main) out += main.innerHTML;
    const ac = document.getElementById("divAcademicCalenderDetails");
    if (ac && (!main || !main.contains(ac))) out += "\n" + ac.outerHTML;

    if (step !== undefined && step !== null && Number(step) >= 0) {
      const s = Number(step);
      const hasInOut =
        (s === 0 && /general details|register no/i.test(out)) ||
        (s === 1 && /max\.\s*hours/i.test(out)) ||
        (s === 2 && /mark\s*\/\s*max/i.test(out)) ||
        (s === 3 && (/subjectTab/i.test(out) || /assigned faculty/i.test(out))) ||
        (s === 4 && /ac-tr/i.test(out)) ||
        (s === 5 && /provisional results/i.test(out));
      if (!hasInOut && document.body) {
        out = document.body.innerHTML;
      }
    }

    if (!out.trim() && document.body) out = document.body.innerHTML;
    return out;
  }

  function clickFormLink(numId) {
    try {
      const rx = new RegExp("funSetFormId\\s*\\(\\s*['\"]?" + numId + "['\"]?\\s*[,)]");
      const els = document.querySelectorAll('a[onclick*="funSetFormId"], a[href*="funSetFormId"], [onclick*="funSetFormId"]');
      for (const el of els) {
        const attr = (el.getAttribute("onclick") || "") + " " + (el.getAttribute("href") || "");
        if (rx.test(attr)) {
          el.click();
          return true;
        }
      }
    } catch (e) {}
    return false;
  }

  function callWrappedFunSetFormId(numId) {
    try {
      if (window.wrappedJSObject && typeof window.wrappedJSObject.funSetFormId === "function") {
        window.wrappedJSObject.funSetFormId(numId);
        return true;
      }
    } catch (e) {}
    return false;
  }

  function navigateForm(formId, step) {
    if (activeAjaxTimer) {
      clearInterval(activeAjaxTimer);
      activeAjaxTimer = null;
    }

    const numId = Number(formId);
    const numStep = Number(step);
    try { sessionStorage.setItem(STEP_KEY, String(numStep)); } catch (e) {}

    const prevHtml = getSectionHtml(-1);
    const startedAt = Date.now();
    let clickedFallback = false;

    const called = callWrappedFunSetFormId(numId);
    if (!called) {
      clickedFallback = clickFormLink(numId);
    }

    // Handles both full-page reload (beforeunload cancels timer) and in-place AJAX updates cleanly
    activeAjaxTimer = setInterval(async () => {
      const elapsed = Date.now() - startedAt;
      const currentHtml = getSectionHtml(-1);

      if (!clickedFallback && elapsed >= 900 && currentHtml === prevHtml && !matchesStepMarker(numStep)) {
        clickedFallback = true;
        clickFormLink(numId);
      }

      const matched = matchesStepMarker(numStep);
      const changed = currentHtml !== prevHtml && currentHtml.length > 60;

      if ((matched && (changed || elapsed >= 1400)) || elapsed >= 6200) {
        clearInterval(activeAjaxTimer);
        activeAjaxTimer = null;
        try { sessionStorage.removeItem(STEP_KEY); } catch (e) {}
        try {
          const reply = await sendToAndroid({
            type: "LOGGED_IN",
            html: getSectionHtml(numStep),
            step: numStep,
            matched: matched,
            url: window.location.href
          });
          handleCommand(reply);
        } catch (e) {}
      }
    }, 250);
  }

  function handleCommand(reply) {
    if (!reply || !reply.action) return;
    if (reply.action === "NAVIGATE_FORM") {
      navigateForm(reply.formId, reply.step);
    }
  }

  async function reportCurrentPage() {
    if (isLoggedInDom()) {
      let pendingStepStr = "";
      try { pendingStepStr = sessionStorage.getItem(STEP_KEY) || ""; } catch (e) {}

      if (pendingStepStr !== "") {
        const pendingStep = Number(pendingStepStr);
        for (let i = 0; i < 28; i++) {
          if (matchesStepMarker(pendingStep)) break;
          await new Promise((r) => setTimeout(r, 200));
        }
        try { sessionStorage.removeItem(STEP_KEY); } catch (e) {}
        try {
          const reply = await sendToAndroid({
            type: "LOGGED_IN",
            html: getSectionHtml(pendingStep),
            step: pendingStep,
            matched: matchesStepMarker(pendingStep),
            url: window.location.href
          });
          handleCommand(reply);
        } catch (e) {}
      } else {
        for (let i = 0; i < 8; i++) {
          const d = document.getElementById("divMainDetails");
          if (d && d.innerHTML.trim().length > 80) break;
          await new Promise((r) => setTimeout(r, 250));
        }
        try {
          const reply = await sendToAndroid({
            type: "LOGGED_IN",
            html: getSectionHtml(-1),
            step: -1,
            url: window.location.href
          });
          handleCommand(reply);
        } catch (e) {}
      }
    } else if (isLoginDom()) {
      try { sessionStorage.removeItem(STEP_KEY); } catch (e) {}
      try {
        const reply = await sendToAndroid({
          type: "LOGIN_PAGE",
          url: window.location.href
        });
        handleCommand(reply);
      } catch (e) {}
    }
  }

  setTimeout(reportCurrentPage, 250);
})();