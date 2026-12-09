(function () {
  if (window.__owBridgeBooted) return;
  window.__owBridgeBooted = true;

  let activeAjaxTimer = null;

  window.addEventListener("beforeunload", () => {
    if (activeAjaxTimer) {
      clearInterval(activeAjaxTimer);
      activeAjaxTimer = null;
    }
  });

  async function sendToAndroid(payload) {
    try {
      const res = await browser.runtime.sendNativeMessage("srmBridge", payload);
      if (res !== undefined && res !== null) return res;
    } catch (e) {}
    return await browser.runtime.sendMessage(payload);
  }

  function isLoggedInDom() {
    return !!(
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

  function sanitizeHtml(html) {
    if (!html) return "";
    return html
      .replace(/<script\b[^>]*>[\s\S]*?<\/script>/gi, "")
      .replace(/<style\b[^>]*>[\s\S]*?<\/style>/gi, "")
      .replace(/data:image\/[^"'\s)]+/gi, "");
  }

  function getSectionHtml() {
    let out = "";
    const main = document.getElementById("divMainDetails");
    if (main) out += main.innerHTML;
    const ac = document.getElementById("divAcademicCalenderDetails");
    if (ac && (!main || !main.contains(ac))) out += "\n" + ac.outerHTML;
    if (!out.trim() && document.body) out = document.body.innerHTML;
    return sanitizeHtml(out);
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

  function triggerFormId(formId) {
    // 1. Direct call into page JS context (same as Playwright page.evaluate)
    try {
      const fn = window.wrappedJSObject && window.wrappedJSObject.funSetFormId;
      if (typeof fn === "function") {
        fn.call(window.wrappedJSObject, Number(formId));
        return "wrappedJSObject";
      }
    } catch (e) {}

    // 2. Click matching portal link (supports 1-arg and multi-arg onclick)
    try {
      const links = document.querySelectorAll('[onclick*="funSetFormId"]');
      const rx = new RegExp("funSetFormId\\s*\\(\\s*['\"]?" + formId + "['\"]?\\s*[,)]");
      for (const el of links) {
        const oc = el.getAttribute("onclick") || "";
        if (rx.test(oc)) {
          el.click();
          return "click";
        }
      }
    } catch (e) {}

    // 3. Inline script fallback
    try {
      const s = document.createElement("script");
      s.textContent = 'if(typeof funSetFormId==="function"){funSetFormId(' + Number(formId) + ");}";
      (document.head || document.documentElement).appendChild(s);
      s.remove();
      return "script";
    } catch (e) {}

    return "none";
  }

  function navigateFormAndWatchAjax(formId, readySelector) {
    if (activeAjaxTimer) {
      clearInterval(activeAjaxTimer);
      activeAjaxTimer = null;
    }
    const prevHtml = getSectionHtml();
    const startedAt = Date.now();
    triggerFormId(formId);

    // If funSetFormId triggers a full page navigation, beforeunload cancels this timer
    // and the new document's reportCurrentPage() reports LOGGED_IN.
    // If funSetFormId updates #divMainDetails via AJAX, this timer captures the updated DOM.
    activeAjaxTimer = setInterval(async () => {
      const elapsed = Date.now() - startedAt;
      const currentHtml = getSectionHtml();
      const hasSel = !readySelector || !!document.querySelector(readySelector);
      const changed = currentHtml !== prevHtml && currentHtml.length > 60;
      const allowSame = (Number(formId) === 17 && elapsed >= 2800) || elapsed >= 6000;

      if ((changed && hasSel && elapsed >= 550) || (allowSame && hasSel) || elapsed >= 7500) {
        clearInterval(activeAjaxTimer);
        activeAjaxTimer = null;
        try {
          const reply = await sendToAndroid({
            type: "LOGGED_IN",
            html: currentHtml,
            url: window.location.href
          });
          handleCommand(reply);
        } catch (e) {}
      }
    }, 400);
  }

  function handleCommand(reply) {
    if (!reply || !reply.action) return;
    if (reply.action === "AUTOFILL") {
      autofillLogin(reply.username || "", reply.password || "");
    } else if (reply.action === "NAVIGATE_FORM") {
      navigateFormAndWatchAjax(reply.formId, reply.readySelector || "#divMainDetails");
    }
  }

  async function reportCurrentPage() {
    if (isLoggedInDom()) {
      let attempts = 0;
      while (attempts < 10) {
        const d = document.getElementById("divMainDetails");
        const hasContent = d && d.innerHTML.trim().length > 150 &&
          (d.querySelector("table") || d.querySelector(".card") || document.querySelector("tr.ac-tr"));
        if (hasContent) break;
        await new Promise((r) => setTimeout(r, 350));
        attempts++;
      }
      try {
        const reply = await sendToAndroid({
          type: "LOGGED_IN",
          html: getSectionHtml(),
          url: window.location.href
        });
        handleCommand(reply);
      } catch (e) {}
    } else if (isLoginDom()) {
      try {
        const reply = await sendToAndroid({
          type: "LOGIN_PAGE",
          url: window.location.href
        });
        handleCommand(reply);
      } catch (e) {}
    }
  }

  setTimeout(reportCurrentPage, 350);
})();