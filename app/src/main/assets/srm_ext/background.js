browser.runtime.onMessage.addListener((msg) => {
  return browser.runtime.sendNativeMessage("srmBridge", msg);
});