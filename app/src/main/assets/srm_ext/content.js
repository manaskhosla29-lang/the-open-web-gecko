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

  function getMainDetailsHtml() {
    const main = document.getElementById("divMainDetails");
    let out = main ? main.innerHTML : "";
    const ac = document.getElementById("divAcademicCalenderDetails");
    if (ac && (!main || !main.contains(ac))) {
      out += "\n" + ac.outerHTML;
    }
    return out;
  }

  function sendPort(obj) {
    if (!port) return;
    try {
      port.postMessage(obj);
    } catch (e) {}
  }

  function runScriptTag(numId) {
    try {
      const s = document.createElement("script");
      s.textContent = "try{if(typeof funSetFormId==='function'){funSetFormId(" + numId + ");}}catch(e){}";
      (document.head || document.documentElement).appendChild(s);
      s.remove();
      return true;
    } catch (e) {
      return false;
    }
  }

  function clickMenuLink(numId) {
    try {
      const rx = new RegExp("funSetFormId\\s*\\(\\s*['\"]?" + numId + "['\"]?\\s*[,)]");
      const links = document.querySelectorAll('a[onclick*="funSetFormId"], [onclick*="funSetFormId"]');
      for (const el of links) {
        const oc = el.getAttribute("onclick") || "";
        if (rx.test(oc)) {
          el.click();
          return true;
        }
      }
    } catch (e) {}
    return false;
  }

  function runWrappedOrJsUrl(numId) {
    try {
      if (window.wrappedJSObject && typeof window.wrappedJSObject.funSetFormId === "function") {
        window.wrappedJSObject.funSetFormId(numId);
        return true;
      }
    } catch (e) {}
    try {
      window.location.href = "javascript:funSetFormId(" + numId + ");void(0);";
      return true;
    } catch (e) {}
    return false;
  }

  function waitAndCapture(step, readySelector) {
    clearNavTimers();
    const startedAt = Date.now();
    const iv = setInterval(() => {
      if (isUnloading) {
        clearInterval(iv);
        return;
      }
      const elapsed = Date.now() - startedAt;
      const hasReady = readySelector ? !!document.querySelector(readySelector) : true;
      const html = getMainDetailsHtml();

      if ((hasReady && html.trim().length > 40) || elapsed >= 12000) {
        clearInterval(iv);
        sendPort({
          type: "SECTION_DATA",
          step: Number(step),
          matched: hasReady,
          chars: html.length,
          html: html
        });
      }
    }, 200);
    navTimers.push(iv);
  }

  function triggerNavigation(formId, step, readySelector) {
    clearNavTimers();
    const numId = Number(formId);
    const prevHtml = getMainDetailsHtml();
    const startedAt = Date.now();

    // 1. Primary: Main-world <script> execution (exact equivalent of server.py page.evaluate)
    runScriptTag(numId);

    // 2. Fallback at 900ms if page has not started unloading or updated
    navTimers.push(setTimeout(() => {
      if (isUnloading) return;
      if (getMainDetailsHtml() === prevHtml) {
        if (!clickMenuLink(numId)) {
          runWrappedOrJsUrl(numId);
        }
      }
    }, 900));

    // 3. Second fallback at 2000ms if still on same DOM
    navTimers.push(setTimeout(() => {
      if (isUnloading) return;
      if (getMainDetailsHtml() === prevHtml) {
        runWrappedOrJsUrl(numId);
      }
    }, 2000));

    // 4. In-place AJAX detector (only fires if SRM updates #divMainDetails without reloading page)
    const ajaxWatch = setInterval(() => {
      if (isUnloading) {
        clearInterval(ajaxWatch);
        return;
      }
      const elapsed = Date.now() - startedAt;
      const curHtml = getMainDetailsHtml();
      const changed = curHtml !== prevHtml && curHtml.trim().length > 60;
      const hasReady = readySelector ? !!document.querySelector(readySelector) : true;

      if ((changed && hasReady && elapsed >= 700) || elapsed >= 11000) {
        clearInterval(ajaxWatch);
        sendPort({
          type: "SECTION_DATA",
          step: Number(step),
          matched: hasReady && changed,
          chars: curHtml.length,
          html: curHtml
        });
      }
    }, 250);
    navTimers.push(ajaxWatch);
  }

  function handleCommand(cmd) {
    if (!cmd || !cmd.action) return;
    if (cmd.action === "NAVIGATE_FORM") {
      triggerNavigation(cmd.formId, cmd.step, cmd.readySelector || "#divMainDetails");
    } else if (cmd.action === "CAPTURE_SECTION") {
      waitAndCapture(cmd.step, cmd.readySelector || "#divMainDetails");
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
      sendPort({
        type: "PAGE_LOADED",
        state: "PORTAL",
        url: window.location.href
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