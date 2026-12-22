// SPDX-License-Identifier: GPL-3.0-or-later
// The system's name in the home page's headline. Once, on its own, it goes through the systems
// iDroid runs and comes back to iOS; a tap on the name puts in the next one, a tap on a system
// under the headline that one, and either ends the tour. What it says of a system is what the
// system's card on the page (its id is the button's data-sys) says.
(function () {
  var name = document.querySelector(".sysname"), pick = document.querySelector(".pick"), picked = document.querySelector(".picked");
  if (!name || !pick || !picked) return;
  var word = name.querySelector("b"), what = picked.querySelector(".what");
  var buttons = [].slice.call(pick.querySelectorAll("button")), at = 0, timer = 0;
  var still = matchMedia("(prefers-reduced-motion: reduce)").matches;

  function show(i) {
    at = i % buttons.length;
    var b = buttons[at], card = document.getElementById(b.dataset.sys);
    buttons.forEach(function (o) { o.setAttribute("aria-pressed", o === b); });
    word.textContent = b.textContent;
    what.textContent = card.querySelector(".tag").textContent + " · " + card.querySelector(".state").textContent;
    picked.hash = card.id;
    if (!still && word.animate) {
      word.animate([{ opacity: 0 }, { opacity: 1 }], { duration: 280, easing: "ease-out" });
    }
  }
  function choose(i) { clearInterval(timer); timer = 0; show(i); }

  name.addEventListener("click", function () { choose(at + 1); });
  buttons.forEach(function (b, i) { b.addEventListener("click", function () { choose(i); }); });

  if (still) return;
  timer = setInterval(function () {
    // Not while the reader is about to choose, or is not looking.
    if (document.hidden || [name, pick, picked].some(function (e) { return e.matches(":hover, :focus, :focus-within"); })) return;
    show(at + 1);
    if (at === 0) clearInterval(timer);
  }, 2200);
})();
