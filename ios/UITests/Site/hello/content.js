const p = document.createElement("p");
p.textContent = "Hello extension is here";
document.body.prepend(p);
chrome.runtime.sendMessage({ hello: location.href }).then(
  (r) => { p.textContent = `Hello extension saw page ${r?.pages}`; },
  (e) => { p.textContent = `Hello extension got no answer: ${e.message}`; },
);
