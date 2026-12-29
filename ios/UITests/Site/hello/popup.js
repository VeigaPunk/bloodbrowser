chrome.tabs.query({ active: true, currentWindow: true }).then(([t]) => { document.getElementById("tab").textContent = `On ${t.title}`; });
chrome.runtime.sendMessage({ steps: true }).then(
  (r) => { document.getElementById("steps").textContent = `Steps: ${r?.steps}`; },
  (e) => { document.getElementById("steps").textContent = `No steps: ${e.message}`; },
);
