# Offline message rendering

`web/rich.js` exports `renderRich(element, text)`. Call the returned function to release a message, including an open preview. Include `web/rich.css` and ship `web/vendor/` alongside the module. Only the Markdown parser loads eagerly. The other modules load from the same origin when needed.

Rebuild or test with Node 22 from `web/build/`:

```sh
npm ci --ignore-scripts
npm run build
npm test
```

The browser tests in `tests/browser/` use a local Chrome/Chromium via Playwright Core. Set `PLAYWRIGHT_CHROMIUM_EXECUTABLE` if the browser is not in a standard location. Browser requests are intercepted and unexpected loads fail the tests. The build removes upstream font imports and generates `NOTICES.txt` from the pinned production packages. The `marked-footnote` license is copied from the upstream repository because npm omits it.

The host needs `script-src 'self'; style-src 'self' 'unsafe-inline'; img-src data:; frame-src 'self'`. Inline **styles** are for the static HTML preview, which inherits the parent CSP. Scripts do not need inline or eval permissions. Ordinary HTTP(S) links use native anchors for the host's delegated click handler. Remote Markdown images become links rather than tracking requests.

HTML documents and `html`, `htm` or `artifact` fences show source first. Preview rebuilds a limited HTML/CSS subset inside a sandboxed, opaque `srcdoc` with its own deny-by-default CSP. It omits scripts, forms, navigation and resource attributes. Do not add `allow-scripts`: a script can navigate its own frame even with `connect-src 'none'`.

Math uses native MathML. Mermaid supports flowcharts, state, sequence, class and ER diagrams via Beautiful Mermaid. It renders to SVG **image** mode, not inline DOM. Unsupported or oversized diagrams and incomplete expressions fall back to source.
