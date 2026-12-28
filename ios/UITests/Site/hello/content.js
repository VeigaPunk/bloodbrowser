chrome.runtime.sendMessage({ hello: location.href }).then((r) => {
  const p = document.createElement("p");
  p.textContent = `Hello extension saw page ${r.pages}`;
  document.body.prepend(p);
});
