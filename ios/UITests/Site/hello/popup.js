chrome.tabs.query({ active: true, currentWindow: true }).then(([t]) => { document.getElementById("tab").textContent = `On ${t.title}`; });
