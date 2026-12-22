/*
 * The theme before anything is drawn (in the <head>, before the style sheets): the choice saved in this browser, or
 * the system's. Without it every page change flashed white with the dark theme. The color-scheme meta tells the
 * browser what colour the empty page is in the instant before the CSS arrives.
 */
(function () {
    var themeName = null;
    try { themeName = localStorage.getItem('theme'); } catch (e) { }
    if (themeName !== 'light' && themeName !== 'dark') themeName = window.matchMedia('(prefers-color-scheme: dark)').matches ? 'dark' : 'light';
    document.documentElement.setAttribute('data-theme', themeName);
    var m = document.createElement('meta');
    m.name = 'color-scheme';
    m.content = themeName;
    document.head.appendChild(m);
})();
