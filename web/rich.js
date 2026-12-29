import {Marked, footnote} from './vendor/markdown.js';

function el(tag, className, text) {
  const node = document.createElement(tag);
  if (className) node.className = className;
  if (text !== undefined) node.textContent = text;
  return node;
}

// Template contents live in an inert document: no custom elements, scripts or resource loads.
// Never attach or clone these nodes. Rebuild only the presentation elements we need.
function inert(markup) {
  const template = el('template');
  template.innerHTML = markup;
  return template.content;
}

function external(href) {
  if (!/^https?:\/\//i.test(href)) return null;
  try {
    const url = new URL(href);
    return url.username || url.password ? null : url.href;
  } catch {
    return null;
  }
}

function link(source, notes) {
  const href = source.getAttribute('href') || '';
  const target = external(href);
  if (target) {
    const a = el('a', /^\[?\d+\]?$/.test(source.textContent) ? 'rich-citation' : '');
    a.href = target;
    a.target = '_blank';
    a.rel = 'noopener noreferrer';
    a.title = target;
    return a;
  }
  if (!href.startsWith('#footnote-')) return el('span');
  const a = el('a');
  a.href = '#';
  a.setAttribute('aria-label', source.hasAttribute('data-footnote-backref')
    ? 'Back to reference' : `Footnote ${source.textContent}`);
  a.addEventListener('click', event => {
    event.preventDefault();
    event.stopPropagation();
    const dest = notes.get(href.slice(1));
    dest?.focus({preventScroll: true});
    dest?.scrollIntoView({block: 'nearest'});
  });
  return a;
}

const prose = new Set(('p br hr blockquote pre code em strong b i del kbd mark sub sup h1 h2 h3 h4 h5 h6 ' +
  'ul ol li a input details summary span section table thead tbody tfoot tr td th').split(' '));

function button(label, action) {
  const node = el('button', '', label);
  node.type = 'button';
  node.addEventListener('click', action);
  return node;
}

async function highlight(code, language, text) {
  if (!language || text.length > 50000) return;
  try {
    const {default: hljs} = await import('./vendor/highlight.js');
    if (!hljs.getLanguage(language)) return;
    const output = inert(hljs.highlight(text, {language}).value);
    // Only the highlighter's token spans, never markup from the snippet itself.
    for (const span of output.querySelectorAll('*')) {
      if (span.localName !== 'span' || span.getAttributeNames().some(k => k !== 'class')) return;
    }
    if (output.textContent === text) code.replaceChildren(output);
  } catch { /* Plain code is already visible. */ }
}

function jsonTree(key, value) {
  if (value === null || typeof value !== 'object') return el('div', '', key + JSON.stringify(value));
  const branch = el('details');
  const count = Object.keys(value).length;
  branch.append(el('summary', '', key + (Array.isArray(value) ? `[${count}]` : `{${count}}`)));
  // Materialize just one level at a time, including for deeply nested arrays.
  branch.addEventListener('toggle', () => {
    if (!branch.open || branch.childElementCount > 1) return;
    for (const [name, child] of Object.entries(value)) branch.append(jsonTree(`${name}: `, child));
  });
  return branch;
}

function switchView(bar, source, preview, label, show = true) {
  function select(active) {
    source.hidden = active;
    preview.hidden = !active;
    toggle.textContent = active ? 'Source' : label;
  }
  const toggle = button(label, () => select(preview.hidden));
  bar.append(toggle);
  select(show);
}

async function diagram(panel, bar, pre, text) {
  // Bound synchronous graph layout and avoid arbitrary style/click directives.
  if (text.length > 10000 || text.split(/[;\n]|--|==|->/).length > 250 ||
      /(?:^|[;\n])\s*(?:classDef|linkStyle|style|click)\s|\b(?:__proto__|constructor|prototype)\b/i.test(text)) return;
  try {
    const {renderMermaid} = await import('./vendor/diagram.js');
    const graph = /^(?:graph|flowchart)\s/i.test(text) ? text.replaceAll(';', '\n') : text;
    const svg = await renderMermaid(graph, {bg: '#f5faf7', fg: '#123c40', accent: '#046e64'});
    // SVG image mode disables scripts, navigation, and external resources. Never inline it.
    const image = el('img', 'rich-diagram');
    image.alt = 'Mermaid diagram';
    image.draggable = false;
    image.src = 'data:image/svg+xml,' + encodeURIComponent(svg);
    await image.decode();
    panel.append(image);
    switchView(bar, pre, image, 'Diagram');
  } catch { /* Unsupported or unfinished diagram: leave the source visible. */ }
}

// Even a sandbox with allow-scripts could navigate its own frame. Both modes deny
// scripts, navigation targets and resource loads. Only native state and CSS can interact.
const previewTags = new Set([...prose, ...('article aside main header footer nav div address small ' +
  'figure figcaption dl dt dd caption time cite q abbr s u bdi bdo wbr style meter progress').split(' ')]);
previewTags.delete('input');
const previewAttrs = new Set('class id style title lang dir open start colspan rowspan value min max'.split(' '));

// Opt in to CSS filters (:checked, :has) without accepting free text, file pickers,
// submissions or event handlers. Never copy a raw input type or default to text.
const controls = new Map([
  ['input', ['checked', 'disabled', 'step', 'aria-label']],
  ['label', ['for']],
  ['select', ['disabled', 'multiple', 'aria-label']],
  ['option', ['disabled', 'selected']],
  ['optgroup', ['disabled', 'label']],
]);

function previewMarkup(root, interactive) {
  let result = '';
  for (const child of root.childNodes) {
    if (child.nodeType === Node.TEXT_NODE) {
      result += escapeText(child.data);
      continue;
    }
    const tag = child.localName;
    const extra = interactive ? controls.get(tag) : null;
    if ((!previewTags.has(tag) && !extra) || child.namespaceURI !== 'http://www.w3.org/1999/xhtml') continue;
    if (tag === 'input' && !['checkbox', 'radio', 'range'].includes(child.type)) continue;
    if (tag === 'style') {
      // Raw text element. No '<' can cross the serialization boundary.
      if (!child.textContent.includes('<')) result += `<style>${child.textContent}</style>`;
      continue;
    }
    result += `<${tag}`;
    if (tag === 'input') result += ` type="${child.type}"`;
    for (const {name, value} of child.attributes) {
      const radioGroup = tag === 'input' && child.type === 'radio' && name === 'name';
      if (previewAttrs.has(name) || extra?.includes(name) || radioGroup) {
        result += ` ${name}="${escapeText(value).replaceAll('"', '&quot;')}"`;
      }
    }
    result += '>';
    if (!['br', 'hr', 'wbr', 'input'].includes(tag)) result += previewMarkup(child, interactive) + `</${tag}>`;
  }
  return result;
}

function artifactFrame(text, interactive) {
  const frame = el('iframe');
  frame.title = interactive ? 'Interactive HTML preview' : 'Static HTML preview';
  frame.setAttribute('sandbox', '');
  frame.referrerPolicy = 'no-referrer';
  frame.srcdoc = `<!doctype html><meta charset="utf-8">
    <meta http-equiv="Content-Security-Policy" content="default-src 'none'; style-src 'unsafe-inline'; base-uri 'none'; form-action 'none'">
    <style>body{font:16px/1.5 system-ui;overflow-wrap:anywhere}</style>` + previewMarkup(inert(text), interactive);
  return frame;
}

function artifact(panel, bar, pre, text) {
  const holder = el('div');
  const dialog = el('dialog', 'rich-fullscreen');
  dialog.setAttribute('aria-label', 'HTML artifact');
  holder.append(panel, dialog);
  const preview = button('Preview', () => show(pre.hidden ? 'source' : 'static'));
  const toggle = button('Interactive', () => show(toggle.ariaPressed === 'true' ? 'static' : 'interactive'));
  toggle.title = 'Local controls and CSS only. Scripts stay disabled.';
  function show(mode) {
    const interactive = mode === 'interactive';
    panel.querySelector('iframe')?.remove();
    if (mode !== 'source') panel.append(artifactFrame(text, interactive));
    pre.hidden = mode !== 'source';
    preview.textContent = pre.hidden ? 'Source' : 'Preview';
    toggle.hidden = !pre.hidden;
    toggle.ariaPressed = String(interactive);
    bar.firstChild.textContent = interactive ? 'HTML · no scripts' : 'HTML · static';
  }
  const expand = button('Fullscreen', () => {
    if (dialog.open) return dialog.close();
    dialog.append(panel);
    expand.textContent = '×';
    expand.setAttribute('aria-label', 'Exit fullscreen');
    dialog.setAttribute('closedby', 'any');
    dialog.showModal();
    expand.focus();
  });
  dialog.addEventListener('close', () => {
    holder.prepend(panel);
    expand.textContent = 'Fullscreen';
    expand.removeAttribute('aria-label');
    expand.focus({preventScroll: true});
  });
  bar.append(preview, toggle, expand);
  show('source');
  return holder;
}

function codePanel(language, text) {
  const panel = el('div', 'rich-panel');
  const bar = el('div', 'rich-bar');
  const pre = el('pre');
  const code = el('code', '', text);
  pre.append(code);
  panel.append(bar, pre);
  bar.append(el('span', '', language || 'Code'));
  const copy = button('Copy', async () => {
    try {
      await navigator.clipboard.writeText(text);
      copy.textContent = 'Copied';
    } catch {
      copy.textContent = 'Copy failed';
    }
    setTimeout(() => { copy.textContent = 'Copy'; }, 1800);
  });
  bar.append(copy);
  if (language === 'mermaid') diagram(panel, bar, pre, text);
  else highlight(code, language, text);

  if (['html', 'htm', 'artifact'].includes(language)) return artifact(panel, bar, pre, text);
  if (language === 'diff' || language === 'patch') {
    const diff = el('details', 'rich-diff');
    diff.open = true;
    diff.append(el('summary', '', 'Changes'), panel);
    return diff;
  }
  if (language === 'json' && text.length <= 100000) {
    try {
      const tree = jsonTree('', JSON.parse(text));
      tree.className = 'rich-json';
      tree.open = true;
      panel.append(tree);
      switchView(bar, pre, tree, 'Tree');
    } catch { /* Incomplete or invalid JSON stays as source. */ }
  }
  return panel;
}

function markdownNodes(source, parent, notes) {
  for (const child of source.childNodes) {
    if (child.nodeType === Node.TEXT_NODE) {
      parent.append(child.data);
      continue;
    }
    const tag = child.localName;
    if (!prose.has(tag) || child.namespaceURI !== 'http://www.w3.org/1999/xhtml') continue;
    if (tag === 'span') {
      const display = child.className === 'display';
      const node = el('span', display ? 'rich-display' : 'rich-inline', child.textContent);
      parent.append(node);
      typeset(node, child.textContent, display);
      continue;
    }
    if (tag === 'pre') {
      const language = child.firstElementChild?.classList[0]?.replace(/^language-/, '').toLowerCase() || '';
      parent.append(codePanel(language, child.textContent.replace(/\n$/, '')));
      continue;
    }
    const node = tag === 'a' ? link(child, notes) : el(tag);
    if (child.id.startsWith('footnote-')) {
      notes.set(child.id, node);
      if (tag === 'li') node.tabIndex = -1;
    }
    if (tag === 'input') {
      node.type = 'checkbox';
      node.disabled = true;
      node.checked = child.checked;
    }
    if (tag === 'details') node.open = child.open;
    if (tag === 'ol') node.start = child.start;
    if (tag === 'td' || tag === 'th') node.align = child.align;
    if (tag === 'section') node.className = 'rich-notes';
    markdownNodes(child, node, notes);
    parent.append(node);
  }
}

function escapeText(text) {
  return text.replaceAll('&', '&amp;').replaceAll('<', '&lt;').replaceAll('>', '&gt;');
}

// Do not let a details tag consume the following Markdown as a raw HTML block.
const disclosure = {
  name: 'disclosure', level: 'block',
  tokenizer(src) {
    const match = /^ {0,3}(?:<details(?:\s+open)?>|<\/details>|<summary>(.*?)<\/summary>)[ \t]*\n?/i.exec(src);
    if (match) return {type: 'disclosure', raw: match[0], title: match[1]};
  },
  renderer({raw, title}) {
    return title === undefined ? raw : `<summary>${escapeText(title)}</summary>`;
  },
};

// Keep delimiter parsing inside the inline lexer so fenced and inline code stay literal.
const formula = {
  name: 'formula', level: 'inline',
  start: src => src.search(/\$|\\[[(]/),
  tokenizer(src) {
    const block = /^(?:\$\$([\s\S]+?)\$\$|\\\[([\s\S]+?)\\\])/.exec(src);
    const match = block || /^(?:\$(?![\s$])((?:\\[^\n]|[^\\$\n])+?)(?<!\s)\$(?!\d)|\\\((.+?)\\\))/.exec(src);
    if (match) return {type: 'formula', raw: match[0], text: match[1] ?? match[2], display: !!block};
  },
  renderer({text, display}) {
    return `<span class="${display ? 'display' : 'inline'}">${escapeText(text)}</span>`;
  },
};

async function typeset(node, text, displayMode) {
  if (text.length > 4096) return;
  try {
    const {default: temml} = await import('./vendor/math.js');
    const math = inert(temml.renderToString(text, {
      displayMode, trust: false, throwOnError: true, maxExpand: 500, maxSize: [20, 20],
    }));
    // Native MathML only. No HTML, embedded graphics, links or user-defined styles.
    for (const part of math.querySelectorAll('*')) {
      if (part.namespaceURI !== 'http://www.w3.org/1998/Math/MathML' || !/^m[a-z]+$/.test(part.localName)) return;
      for (const name of part.getAttributeNames()) {
        if (!/^(display|stretchy|fence|form|lspace|rspace|mathvariant|accent|accentunder|movablelimits|largeop|displaystyle|scriptlevel|width|height|depth|linethickness|columnalign|rowalign)$/.test(name)) {
          part.removeAttribute(name);
        }
      }
    }
    node.replaceChildren(math);
  } catch { /* Keep invalid or unfinished TeX readable. */ }
}

function parse(text) {
  const md = new Marked(footnote({backRefLabel: 'Back to reference'}), {
    extensions: [disclosure, formula],
    renderer: {
      html: ({text}) => /^<\/details>\s*$/i.test(text) ? '</details>' : escapeText(text),
      image(token) { return this.link(token); }, // A remote image must never be fetched on read.
    },
  });
  return inert(md.parse(text));
}

const mounted = new WeakMap();
export function renderRich(element, text) {
  mounted.get(element)?.();
  element.classList.add('clients-rich');
  const dispose = () => {
    if (mounted.get(element) !== dispose) return;
    mounted.delete(element);
    element.replaceChildren();
    element.classList.remove('clients-rich');
  };
  mounted.set(element, dispose);
  const fragment = document.createDocumentFragment();
  try {
    if (/^\s*<(?:!doctype\s+html\b|html\b)/i.test(text)) fragment.append(codePanel('html', text));
    else markdownNodes(parse(text), fragment, new Map());
    element.replaceChildren(fragment);
  } catch {
    // Preserve the original text on parser failure, never its diagnostics.
    element.replaceChildren(el('pre', 'rich-plain', text));
  }
  return dispose;
}
