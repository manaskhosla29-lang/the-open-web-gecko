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
      return await browser.runtime.sendNativeMessage("srmBridge", payload);
    } catch (e) {
      return await browser.runtime.sendMessage(payload);
    }
  }

  function isLoggedInDom() {
    return !!document.querySelector('a[onclick*="funSetFormId"]');
  }

  function isLoginDom() {
    return !!(
      document.getElementById("username") ||
      document.querySelector('input[name="txtAN"]') ||
      document.querySelector('input[type="password"]')
    );
  }

  function getSectionHtml() {
    let out = "";
    const main = document.getElementById("divMainDetails");
    if (main) out += main.innerHTML;
    const ac = document.getElementById("divAcademicCalenderDetails");
    if (ac && (!main || !main.contains(ac))) out += "\n" + ac.outerHTML;
    if (!out.trim() && document.body) out = document.body.innerHTML;
    return out;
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
    const links = document.querySelectorAll('a[onclick*="funSetFormId"]');
    const rx = new RegExp("funSetFormId\\s*\\(\\s*['\"]?" + formId + "['\"]?\\s*\\)");
    for (const a of links) {
      const oc = a.getAttribute("onclick") || "";
      if (rx.test(oc)) {
        a.click();
        return true;
      }
    }
    try {
      if (window.wrappedJSObject && typeof window.wrappedJSObject.funSetFormId === "function") {
        window.wrappedJSObject.funSetFormId(formId);
        return true;
      }
    } catch (e) {}
    try {
      const s = document.createElement("script");
      s.textContent = 'if(typeof funSetFormId==="function"){funSetFormId(' + Number(formId) + ");}";
      (document.head || document.documentElement).appendChild(s);
      s.remove();
      return true;
    } catch (e) {}
    return false;
  }

  function navigateFormAndWatchAjax(formId, readySelector) {
    if (activeAjaxTimer) {
      clearInterval(activeAjaxTimer);
      activeAjaxTimer = null;
    }
    const prevHtml = getSectionHtml();
    const startedAt = Date.now();
    triggerFormId(formId);

    // If funSetFormId reloads the whole page, beforeunload cancels this timer and the new page reports LOGGED_IN.
    // If funSetFormId updates #divMainDetails via AJAX, this detects the new DOM and continues cleanly.
    activeAjaxTimer = setInterval(async () => {
      const elapsed = Date.now() - startedAt;
      const currentHtml = getSectionHtml();
      const hasSel = !readySelector || !!document.querySelector(readySelector);
      const changed = currentHtml !== prevHtml && currentHtml.length > 60;
      const allowSame = (formId === 17 && elapsed >= 3200) || elapsed >= 8500;

      if ((changed && hasSel && elapsed >= 650) || (allowSame && hasSel) || elapsed >= 9500) {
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
    }, 450);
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
      // Wait briefly if #divMainDetails is still populating
      let attempts = 0;
      while (attempts < 8) {
        const d = document.getElementById("divMainDetails");
        if (d && d.innerHTML.trim().length > 100) break;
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

  setTimeout(reportCurrentPage, 300);
})();