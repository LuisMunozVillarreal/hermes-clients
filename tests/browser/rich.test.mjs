import {before, after, test} from 'node:test';
import assert from 'node:assert/strict';
import {existsSync} from 'node:fs';
import {readFile} from 'node:fs/promises';
import {chromium} from './driver.mjs';

const origin = 'https://appassets.androidplatform.net';
const csp = "default-src 'none'; script-src 'self'; style-src 'self' 'unsafe-inline'; frame-src 'self'; img-src 'self' data:; base-uri 'none'; form-action 'none'";
let browser;
before(async () => {
  const executablePath = [process.env.PLAYWRIGHT_CHROMIUM_EXECUTABLE, '/usr/bin/google-chrome',
    '/usr/bin/chromium', chromium.executablePath()].find(p => p && existsSync(p));
  browser = await chromium.launch({executablePath});
});
after(() => browser?.close());

async function render(t, text) {
  const page = await browser.newPage({viewport: {width: 360, height: 740}});
  page.setDefaultTimeout(3000);
  const unexpected = [];
  page.on('pageerror', err => unexpected.push(err.name));
  page.on('popup', () => unexpected.push('popup'));
  await page.route('**/*', async route => {
    const url = route.request().url();
    if (url === origin + '/') return route.fulfill({contentType: 'text/html',
      headers: {'Content-Security-Policy': csp},
      body: '<!doctype html><link href="rich.css" rel="stylesheet"><main></main>'});
    const path = url.slice(origin.length);
    if (url.startsWith(origin + '/') && /^\/(rich\.(css|js)|vendor\/(highlight|markdown|diagram|math)\.js)$/.test(path)) {
      const file = new URL('../../web' + path, import.meta.url);
      return route.fulfill({body: existsSync(file) ? await readFile(file) : '',
        contentType: path.endsWith('.js') ? 'text/javascript' : 'text/css'});
    }
    unexpected.push(route.request().resourceType());
    await route.abort();
  });
  t.after(async () => {
    await page.close();
    assert.deepEqual(unexpected, []);
  });
  await page.goto(origin);
  const mounted = await page.evaluate(async source => {
    const {renderRich} = await import('./rich.js');
    window.draw = text => renderRich(document.querySelector('main'), text);
    if (!renderRich) return false;
    window.clean = window.draw(source);
    return typeof window.clean === 'function';
  }, text);
  assert.ok(mounted, 'renderRich must mount and return a disposer');
  return page;
}

test('GFM, details and scoped notes with safe citations and no automatic external loads', async t => {
  const page = await render(t, `# Report

| Name | Value |
|:---|---:|
| A | ~~old~~ |

- [x] done
- [ ] todo

1. first
2. second

<details><summary>More</summary>

**Extra**

</details>

Source [1] and [notes](https://example.org/a). See this[^x].

[1]: https://example.org/cite
[^x]: Here it is.

![tracker](https://example.org/image)
[bad](javascript:alert%281%29) [private](https://name:password@example.org/)
<img src="https://example.org/track" onerror="window.hit=1"><iframe srcdoc="hi"></iframe>`);
  const text = sel => page.locator(sel).allTextContents();
  assert.deepEqual(await text('h1, td del, main > ol li'), ['Report', 'old', 'first', 'second']);
  assert.equal(await page.locator('ul input:disabled').count(), 2);
  assert.equal(await page.locator('ul input:checked').count(), 1);
  assert.equal(await page.locator('details strong').isVisible(), false);
  await page.locator('summary').click();
  assert.equal(await page.locator('details strong').isVisible(), true);
  assert.deepEqual(await text('a.rich-citation'), ['1']);
  assert.equal(await page.locator('a[href="https://example.org/a"]').getAttribute('rel'), 'noopener noreferrer');
  assert.equal(await page.locator('iframe, img, script, [onerror], a[href*="password"], a[href^="javascript:"]').count(), 0);
  const note = page.locator('sup a');
  await note.click();
  assert.match(await page.locator('li:focus').textContent(), /Here it is/);
  assert.equal(page.url(), origin + '/');
  await page.locator('li a').click();
  assert.ok(await note.evaluate(a => a === document.activeElement));
  await page.evaluate(() => clean());
  assert.equal(await page.locator('main').textContent(), '');
});

test('fences copy exact code, highlight markup as text, fold JSON and diff', async t => {
  const code = 'const text = "<img src=x>";';
  const page = await render(t, `~~~js
${code}
~~~

~~~json
{"nested":[{"note":"Hello"}]}
~~~

~~~diff
- old
+ new
~~~`);
  await page.evaluate(() => Object.defineProperty(navigator, 'clipboard', {
    value: {writeText(value) { window.copied = value; }},
  }));
  assert.equal(await page.locator('.hljs-keyword').first().textContent(), 'const');
  assert.equal(await page.locator('img').count(), 0);
  await page.getByRole('button', {name: 'Copy'}).first().click();
  assert.equal(await page.evaluate(() => window.copied), code);
  const json = page.locator('.rich-json');
  await json.locator('summary').nth(1).click();
  await json.locator('summary').nth(2).click();
  await json.getByText('note: "Hello"', {exact: true}).waitFor();
  await page.getByRole('button', {name: 'Source'}).click();
  assert.equal(await page.locator('pre').nth(1).innerText(), '{"nested":[{"note":"Hello"}]}');
  const diff = page.locator('details.rich-diff');
  await diff.locator('.hljs-addition').waitFor();
  assert.equal(await diff.locator('.hljs-deletion').textContent(), '- old');
  await diff.locator('summary').click();
  assert.equal(await diff.locator('pre').isVisible(), false);
  await page.evaluate(() => { draw('new content'); clean(); });
  assert.equal(await page.locator('main').innerText(), 'new content');
});

test('math delimiters respect code and prices, TeX cannot insert links or images', async t => {
  const page = await render(t, String.raw`Inline $x^2$ and \(\sqrt{y}\), $5 to $10.

$$
\frac{1}{2}
$$

\[a+b\]

~~~txt
$not_math$
~~~

$\href{https://example.org/}{unsafe}$ and $\includegraphics{https://example.org/image}$`);
  await page.locator('math mfrac').waitFor();
  assert.equal(await page.locator('math msup, math msqrt').count(), 2);
  assert.equal(await page.locator('.rich-display math').count(), 2);
  assert.equal(await page.locator('main').locator('[href], img, [src]').count(), 0);
  assert.match(await page.locator('main').innerText(), /\$5 to \$10/);
  assert.equal(await page.locator('code').innerText(), '$not_math$');
});

test('Mermaid is an image, not active SVG; invalid diagrams keep their source', async t => {
  const page = await render(t, `~~~mermaid
graph TD; A[Start] --> B[End];
~~~

~~~mermaid
sequenceDiagram
Alice->>Bob: Hi
~~~

~~~mermaid
not a diagram
~~~`);
  await page.locator('img').nth(1).waitFor();
  const images = await page.locator('img').evaluateAll(nodes => Promise.all(nodes.map(async node => {
    await node.decode();
    return node.naturalWidth > 0 && node.src.startsWith('data:image/svg+xml,') && !decodeURIComponent(node.src).includes('@import');
  })));
  assert.deepEqual(images, [true, true]);
  assert.equal(await page.locator('svg').count(), 0);
  await page.getByRole('button', {name: 'Source'}).first().click();
  assert.match(await page.locator('pre').first().innerText(), /A\[Start\]/);
  assert.ok(await page.getByText('not a diagram', {exact: true}).isVisible());
});

test('HTML is static, offline and opaque, even in fullscreen; source is unchanged', async t => {
  const html = `<!doctype html><html><head>
    <style>@import url('/forbidden.css'); h2{color:rgb(1,2,3);background:url(/forbidden.png)}
      body{background:url(https://example.org/bg)}</style>
    <base href="https://example.org/" target="_top">
    <meta http-equiv="refresh" content="0;url=https://example.org/">
    <link rel="preload" as="image" href="https://example.org/load">
    </head><body onload="window.hit=1"><h2>Preview title</h2>
    <a href="https://example.org/" target="_self" ping="/ping">Try link</a>
    <a href="https://example.org/" target="_top">Try top</a>
    <form action="https://example.org/"><input name="password" type="password"></form>
    <img src="https://example.org/track" onerror="parent.hit=1">
    <iframe src="https://example.org/child"></iframe><object data="/test"></object>
    <svg><a href="https://example.org/"><text>Try SVG</text></a></svg>
    <script>window.hit=1;parent.hit=1;fetch('/test')</script>
  </body></html>`;
  const page = await render(t, '~~~html\n' + html + '\n~~~');
  assert.equal(await page.locator('iframe').count(), 0);
  await page.getByRole('button', {name: 'Preview'}).click();
  const frame = page.locator('iframe');
  assert.equal(await frame.getAttribute('sandbox'), '');
  assert.equal(await frame.getAttribute('referrerpolicy'), 'no-referrer');
  const artifact = frame.contentFrame();
  const title = artifact.getByText('Preview title');
  assert.equal(await title.evaluate(h => getComputedStyle(h).color), 'rgb(1, 2, 3)');
  assert.equal(await artifact.locator('input, script, iframe, object, [href], [src], [onload], [onerror], [ping], [target], form, base, link, meta[http-equiv=refresh]').count(), 0);
  await artifact.getByText('Try link').click();
  await artifact.getByText('Try top').click();
  assert.ok(await title.evaluate(() => {
    const denied = fn => { try { fn(); return false; } catch { return true; } };
    return !window.hit && self.origin === 'null' && denied(() => parent.document) && denied(() => parent.bridgeHost) &&
      denied(() => document.cookie) && denied(() => localStorage) && location.href === 'about:srcdoc';
  }));
  assert.equal(await page.evaluate(() => window.hit), undefined);
  assert.equal(page.url(), origin + '/');
  await page.getByRole('button', {name: 'Fullscreen'}).click();
  assert.ok(await page.locator('dialog:modal').isVisible());
  await title.waitFor();
  assert.ok(await title.evaluate(() => self.origin === 'null'));
  assert.equal((await page.locator('dialog:modal').boundingBox()).width, 360);
  await page.getByRole('button', {name: 'Source'}).click();
  assert.equal(await page.locator('pre code').textContent(), html);
  await page.keyboard.press('Escape');
  await page.getByRole('button', {name: 'Fullscreen'}).click();
  await page.evaluate(() => clean());
  assert.equal(await page.locator('dialog, iframe').count(), 0);
});

test('HTML controls are opt-in, filter a chart with CSS and reset on return to source', async t => {
  const html = `<!doctype html><style>
    #large:checked ~ figure .small {display:none}
    body:has(option[value=west]:checked) .east {display:none}
    #relative:checked ~ figure meter {width:160px}
  </style>
  <input type="checkbox" id="large"><label for="large">Large only</label>
  <label>Region <select><option>All</option><option value="west">West</option></select></label>
  <input type="radio" name="scale" id="actual" checked><label for="actual">Actual</label>
  <input type="radio" name="scale" id="relative"><label for="relative">Relative</label>
  <figure><meter class="small" max="10" value="1"></meter>
    <meter class="east" max="10" value="6"></meter><meter max="10" value="9"></meter></figure>
  <label>Threshold <input type="range" min="2" max="10" step="2" value="4"></label>`;
  const page = await render(t, html);
  const frame = page.locator('iframe').contentFrame();
  const controls = page.getByRole('button', {name: 'Interactive', exact: true});
  const preview = page.getByRole('button', {name: 'Preview', exact: true});
  await preview.click();
  await frame.locator('figure').waitFor();
  assert.equal(await frame.locator('input, select').count(), 0);
  assert.equal(await controls.getAttribute('aria-pressed'), 'false');
  await controls.click();
  assert.equal(await controls.getAttribute('aria-pressed'), 'true');
  await frame.getByLabel('Large only').waitFor();
  const bars = frame.locator('meter:visible');
  assert.equal(await bars.count(), 3);
  await frame.getByText('Large only').click();
  assert.equal(await bars.count(), 2);
  await frame.getByLabel('Region').selectOption('west');
  assert.equal(await bars.count(), 1);
  assert.notEqual((await bars.boundingBox()).width, 160);
  await frame.getByLabel('Relative').check();
  assert.equal(await frame.getByLabel('Actual').isChecked(), false);
  assert.equal((await bars.boundingBox()).width, 160);
  const slider = frame.getByLabel('Threshold');
  await slider.press('ArrowRight');
  assert.equal(await slider.inputValue(), '6');
  await controls.click();
  await frame.locator('figure').waitFor();
  assert.equal(await frame.locator('input, select').count(), 0);
  await controls.click();
  await frame.getByLabel('Large only').check();
  await page.getByRole('button', {name: 'Source'}).click();
  assert.equal(await page.locator('iframe').count(), 0);
  assert.equal(await page.locator('pre code').textContent(), html);
  await preview.click();
  await frame.locator('figure').waitFor();
  assert.equal(await controls.getAttribute('aria-pressed'), 'false');
  assert.equal(await frame.locator('input, select').count(), 0);
});

test('interactive HTML cannot submit, navigate, load resources or call the host, including fullscreen', async t => {
  const page = await render(t, `~~~artifact
<style>@import '/blocked.css'; #filter:checked + label {background-image:url(/checked.png)}</style>
<meta http-equiv="refresh" content="0;url=/redirect"><base href="/" target="_top">
<link rel="preconnect" href="https://example.org">
<script>parent.postMessage('hit','*'); location.href='/self'</script>
<form id="send" action="/post"><button type="submit">Send</button></form>
<input id="filter" type="CHECKBOX" autofocus form="send" formaction="/go" onchange="parent.bridgeHost.hit()">
<label for="filter" onclick="bridgeHost.hit()">Filter</label>
<select aria-label="View" form="send" oninput="location='/input'">
  <option selected>One</option><option value="&quot; onclick=&quot;alert(1)">Two</option>
</select>
<input type="radio" name="&quot;&gt;&lt;img src=/hidden&gt;" checked disabled>
<input><input type="file" capture><input type="password"><input type="image" src="/image">
<input type="submit" formaction="/post"><input type="checkbox&quot;" type="checkbox">
<textarea>Secret</textarea><div contenteditable>Editable</div>
<a href="/self" ping="/ping" target="_self">Self</a><a href="intent://launch" target="_top">Native</a>
<iframe srcdoc="<script>parent.postMessage('hit','*')</script>"></iframe>
<svg><foreignObject><input type="checkbox"></foreignObject></svg>
~~~`);
  const events = [];
  page.on('filechooser', () => events.push('file'));
  page.on('framenavigated', f => { if (f.url() !== 'about:srcdoc') events.push(f.url()); });
  await page.evaluate(() => {
    window.bridgeHost = {hit() { window.hit = true; }};
    window.addEventListener('message', () => { window.hit = true; });
  });
  await page.getByRole('button', {name: 'Preview'}).click();
  await page.getByRole('button', {name: 'Interactive'}).click();
  const iframe = page.locator('iframe');
  const frame = iframe.contentFrame();
  const forbidden = 'script, form, textarea, button, iframe, svg, img, base, link, meta[http-equiv=refresh], ' +
    '[href], [src], [ping], [target], [autofocus], [form], [formaction], [contenteditable], [onclick], [onchange], [oninput]';
  for (const fullscreen of [false, true]) {
    if (fullscreen) await page.getByRole('button', {name: 'Fullscreen'}).click();
    const filter = frame.getByLabel('Filter');
    await filter.waitFor();
    assert.equal(await iframe.getAttribute('sandbox'), '');
    assert.equal(await iframe.getAttribute('referrerpolicy'), 'no-referrer');
    assert.equal(await frame.locator(forbidden).count(), 0);
    assert.deepEqual(await frame.locator('input').evaluateAll(nodes => nodes.map(n => n.type)), ['checkbox', 'radio']);
    assert.equal(await frame.locator('input[type=radio]:disabled:checked').count(), 1);
    await filter.check();
    await frame.getByLabel('View').selectOption({label: 'Two'});
    await frame.getByText('Self').click();
    await frame.getByText('Native').click();
    assert.ok(await filter.evaluate(node => {
      const denied = fn => { try { fn(); return false; } catch { return true; } };
      return node.checked && self.origin === 'null' && location.href === 'about:srcdoc' &&
        denied(() => parent.document) && denied(() => parent.bridgeHost) && denied(() => localStorage) &&
        denied(() => document.cookie);
    }));
    assert.equal(await page.evaluate(() => window.hit), undefined);
    assert.equal(page.url(), origin + '/');
    assert.deepEqual(events, []);
  }
  await page.evaluate(() => clean());
  assert.equal(await page.locator('iframe, dialog').count(), 0);
});

test('compact disclosures close before following prose and leave code untouched', async t => {
  const page = await render(t, `<details open><summary>Summary</summary>**Body**</details>

After

\`<details>\``);
  assert.equal(await page.locator('details').count(), 1);
  assert.equal(await page.locator('details strong').textContent(), 'Body');
  assert.equal(await page.locator('details').innerText(), 'Summary\n\nBody');
  assert.equal(await page.locator('code').innerText(), '<details>');
});

test('standalone HTML documents use the same opt-in sandbox as fences', async t => {
  const page = await render(t, '<!doctype html><html><body><b>Sample</b></body></html>');
  assert.equal(await page.locator('main b, iframe').count(), 0);
  assert.equal(await page.getByRole('button', {name: 'Preview'}).count(), 1);
  await page.getByRole('button', {name: 'Preview'}).click();
  const frame = page.locator('iframe');
  assert.equal(await frame.getAttribute('sandbox'), '');
  assert.equal(await frame.contentFrame().locator('b').textContent(), 'Sample');
});

test('notices include all runtime packages, including pre-bundled dependencies', async () => {
  const notices = await readFile(new URL('../../web/vendor/NOTICES.txt', import.meta.url), 'utf8');
  const lock = JSON.parse(await readFile(new URL('../../web/build/package-lock.json', import.meta.url), 'utf8'));
  for (const [path, {dev, version}] of Object.entries(lock.packages)) {
    if (!path || dev) continue;
    const pkg = path.replace(/^node_modules\//, '');
    assert.ok(notices.includes(`${pkg} ${version}\n`), pkg);
  }
});
