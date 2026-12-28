chrome.runtime.onMessage.addListener((message, sender, answer) => {
  chrome.storage.local.get({ pages: 0 }).then(async ({ pages }) => {
    await chrome.storage.local.set({ pages: pages + 1 });
    await chrome.action.setBadgeText({ text: String(pages + 1) });
    answer({ pages: pages + 1, title: sender.tab?.title });
  });
  return true;
});
