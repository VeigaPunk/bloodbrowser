const steps = [];
chrome.runtime.onMessage.addListener((message, sender, answer) => {
  // The popup asks how far the page's message got.
  if (message.steps) { answer({ steps: steps.join(" ") }); return false; }
  steps.push("heard");
  (async () => {
    try {
      const { pages } = await chrome.storage.local.get({ pages: 0 });
      steps.push(`read:${pages}`);
      await chrome.storage.local.set({ pages: pages + 1 });
      steps.push("wrote");
      await chrome.action.setBadgeText({ text: String(pages + 1) });
      steps.push("badge");
      answer({ pages: pages + 1, title: sender.tab?.title });
    } catch (e) {
      steps.push(`failed:${e?.message}`);
      answer({ pages: `(${e?.message})` });
    }
  })();
  return true;
});
