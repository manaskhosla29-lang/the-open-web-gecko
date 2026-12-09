browser.runtime.onConnect.addListener((contentPort) => {
  const nativePort = browser.runtime.connectNative("srmBridge");
  contentPort.onMessage.addListener((msg) => {
    try { nativePort.postMessage(msg); } catch (e) {}
  });
  nativePort.onMessage.addListener((msg) => {
    try { contentPort.postMessage(msg); } catch (e) {}
  });
  contentPort.onDisconnect.addListener(() => {
    try { nativePort.disconnect(); } catch (e) {}
  });
  nativePort.onDisconnect.addListener(() => {
    try { contentPort.disconnect(); } catch (e) {}
  });
});