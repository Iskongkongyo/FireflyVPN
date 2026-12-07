(() => {
  "use strict";

  // Client projections, not a browser rendering of the submitted document.
  // Only newly created nodes and explicitly parsed properties reach the preview.
  const scriptUrl = document.currentScript?.src || new URL("./assets/rich-text.js", location.href).href;
  const stylesheetUrl = new URL("rich-text.css", scriptUrl).href;
  const sampleImageUrl = new URL("firefly.jpg", scriptUrl).href;
  const escapeHtml = value => String(value ?? "").replace(/[&<>"']/g, c => ({ "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;" })[c]);
  const clamp = (value, min, max) => Math.min(max, Math.max(min, value));
  const blockTags = new Set(["p", "div", "section", "article", "header", "footer", "h1", "h2", "h3", "h4", "h5", "h6", "blockquote"]);
  const androidColors = { black: "#000000", white: "#ffffff", red: "#ff0000", green: "#00ff00", blue: "#0000ff", yellow: "#ffff00", cyan: "#00ffff", aqua: "#00ffff", magenta: "#ff00ff", fuchsia: "#ff00ff", darkgray: "#444444", darkgrey: "#444444", gray: "#888888", grey: "#888888", lightgray: "#cccccc", lightgrey: "#cccccc", lime: "#00ff00", maroon: "#800000", navy: "#000080", olive: "#808000", purple: "#800080", silver: "#c0c0c0", teal: "#008080", transparent: "rgba(0, 0, 0, 0)" };
  const pcHeadings = [22, 20, 18, 16, 16, 16];
  let disposeEditors = () => {};
  let sharedPreviewStylesheet = null;

  function element(tag, className, text) {
    const node = document.createElement(tag);
    if (className) node.className = className;
    if (text !== undefined) node.textContent = text;
    return node;
  }

  function attachPreviewStyles(shadow) {
    // The console already loaded this trusted, same-origin stylesheet. Reuse
    // its rules synchronously so a new shadow root never paints without CSS.
    if (typeof CSSStyleSheet === "function" && typeof CSSStyleSheet.prototype.replaceSync === "function" && "adoptedStyleSheets" in shadow) {
      try {
        if (sharedPreviewStylesheet === null) {
          const source = [...document.styleSheets].find(sheet => sheet.href === stylesheetUrl);
          if (source) {
            const sheet = new CSSStyleSheet();
            sheet.replaceSync([...source.cssRules].map(rule => rule.cssText).join("\n"));
            sharedPreviewStylesheet = sheet;
          }
        }
        if (sharedPreviewStylesheet !== null) {
          shadow.adoptedStyleSheets = [sharedPreviewStylesheet];
          return Promise.resolve();
        }
      } catch {
        // Older engines can use the external sheet behind the readiness gate.
      }
    }
    return new Promise((resolve, reject) => {
      const link = element("link"); link.rel = "stylesheet"; link.href = stylesheetUrl;
      link.onload = resolve;
      link.onerror = () => reject(new Error("Preview stylesheet could not be loaded"));
      shadow.append(link);
    });
  }

  function createBitmapCache() {
    const entries = new Map();
    let disposed = false;
    function trim() {
      for (const [source, entry] of entries) {
        if (entries.size <= 16) break;
        if (entry.references === 0 && entry.state === "ready") {
          entries.delete(source); URL.revokeObjectURL(entry.url);
        }
      }
    }
    return {
      acquire(source) {
        let entry = entries.get(source);
        if (entry === undefined) {
          const controller = new AbortController();
          entry = { controller, references: 0, state: "loading", url: null };
          const target = entry;
          target.timer = setTimeout(() => controller.abort(), 10_000);
          target.ready = bitmapSource(source, controller.signal).then(async url => {
            if (disposed) { URL.revokeObjectURL(url); throw new Error("Preview was disposed"); }
            target.url = url;
            const bitmap = new Image();
            if (typeof bitmap.decode === "function") { bitmap.src = url; await bitmap.decode(); }
            else await new Promise((resolve, reject) => { bitmap.onload = resolve; bitmap.onerror = reject; bitmap.src = url; });
            if (disposed) throw new Error("Preview was disposed");
            target.width = bitmap.naturalWidth; target.height = bitmap.naturalHeight;
            target.state = "ready"; trim();
            return target;
          }).catch(error => {
            if (entries.get(source) === target) entries.delete(source);
            if (target.url) URL.revokeObjectURL(target.url);
            throw error;
          }).finally(() => clearTimeout(target.timer));
          entries.set(source, target);
        } else {
          entries.delete(source); entries.set(source, entry);
        }
        entry.references++;
        let released = false;
        return { entry, ready: entry.ready, release() { if (!released) { released = true; entry.references--; trim(); } } };
      },
      dispose() {
        disposed = true;
        for (const entry of entries.values()) {
          clearTimeout(entry.timer); entry.controller.abort();
          if (entry.url) URL.revokeObjectURL(entry.url);
        }
        entries.clear();
      },
    };
  }

  function declarations(value, platform) {
    const result = {};
    const important = new Set();
    const parts = platform === "mobile"
      ? String(value || "").match(/(?:[^;"'()]|"[^"]*"|'[^']*'|\([^)]*\))+/g) || []
      : String(value || "").split(";");
    for (const part of parts) {
      const separator = part.indexOf(":");
      if (separator < 0) continue;
      const key = part.slice(0, separator).trim().toLowerCase();
      let val = part.slice(separator + 1).trim();
      if (!val) continue;
      if (platform === "mobile") {
        const priority = /\s*!important\s*$/i.test(val);
        if (important.has(key) && !priority) continue;
        val = val.replace(/\s*!important\s*$/i, "").trim();
        if (priority) important.add(key);
      }
      result[key] = val;
    }
    return result;
  }

  function parseColor(value, platform) {
    if (!value) return null;
    const color = value.trim().toLowerCase();
    if (/^#[\da-f]{8}$/i.test(color)) {
      return `rgba(${parseInt(color.slice(3, 5), 16)}, ${parseInt(color.slice(5, 7), 16)}, ${parseInt(color.slice(7, 9), 16)}, ${parseInt(color.slice(1, 3), 16) / 255})`;
    }
    if (/^#(?:[\da-f]{3}|[\da-f]{6})$/i.test(color)) return color;
    if (platform === "mobile" && androidColors[color]) return androidColors[color];
    const rgb = color.match(/^rgba?\(\s*([^()]+)\s*\)$/);
    if (rgb) {
      const channels = rgb[1].split(",").map(v => v.trim());
      if (channels.length !== (color.startsWith("rgba") ? 4 : 3)) return null;
      if (channels.some(v => !/^[+-]?(?:\d+(?:\.\d*)?|\.\d+)%?$/.test(v))) return null;
      const values = channels.slice(0, 3).map(v => Math.round(clamp(parseFloat(v) * (v.endsWith("%") ? 2.55 : 1), 0, 255)));
      const alpha = channels[3] === undefined ? 1 : clamp(parseFloat(channels[3]) / (channels[3].endsWith("%") ? 100 : 1), 0, 1);
      return `rgba(${values.join(", ")}, ${alpha})`;
    }
    if (platform === "pc" && /^[a-z]+$/.test(color)) {
      const probe = document.createElement("span");
      probe.style.color = color;
      return probe.style.color || null;
    }
    return null;
  }

  function fontSize(value, parent, options) {
    const mobile = options.platform === "mobile";
    const relativeBase = parent ?? (mobile ? options.baseSize : 14);
    let size;
    const raw = String(value || "").trim().toLowerCase();
    if (mobile && /^(small|large)$/.test(raw)) size = relativeBase * (raw === "small" ? .8 : 1.25);
    else {
      const match = raw.match(/^(\d+(?:\.\d+)?)(px|sp|pt|em|rem|%)?$/);
      if (!match || (!mobile && match[2] === "sp")) return null;
      size = Number(match[1]);
      if (mobile && size <= 0) return null;
      if (match[2] === "pt") size *= 4 / 3;
      if (match[2] === "em") size *= relativeBase;
      if (match[2] === "rem") size *= mobile ? options.baseSize : 14;
      if (match[2] === "%") size *= relativeBase / 100;
    }
    return Number.isFinite(size) ? clamp(size, 10, mobile ? 28 : 32) : null;
  }

  function nodeStyle(node, inherited, options, css = declarations(node.getAttribute("style"), options.platform)) {
    const mobile = options.platform === "mobile";
    const tag = node.localName;
    const style = { ...inherited };
    if (/^h[1-6]$/.test(tag)) {
      style.size = mobile ? options.baseSize * (1.6 - Number(tag[1]) / 10) : pcHeadings[Number(tag[1]) - 1];
      style.weight = 700;
    }
    if (["b", "strong"].includes(tag)) style.weight = 700;
    if ((mobile ? ["i", "em", "cite", "dfn"] : ["i", "em"]).includes(tag)) style.italic = true;
    if (tag === "u" || (!mobile && tag === "ins")) style.underline = true;
    if (["s", "del", "strike"].includes(tag)) style.strike = true;
    if (mobile && ["sup", "sub"].includes(tag)) style.vertical = tag;
    if (mobile && ["big", "small"].includes(tag)) style.size = clamp((inherited.size ?? options.baseSize) * (tag === "big" ? 1.25 : .8), 10, 28);
    if ((mobile && tag === "tt") || (!mobile && ["code", "kbd", "pre"].includes(tag))) style.family = "monospace";
    if (!mobile && ["code", "kbd", "pre"].includes(tag) && !style.mark) style.background = "rgba(100,116,139,.12549)";
    if (tag === "mark") {
      style.mark = true;
      style.background = "var(--mark-bg)";
      if (!style.explicitColor) style.color = "var(--mark-fg)";
    }
    if (tag === "a") {
      if (!style.explicitColor && !style.mark) style.color = mobile ? "#00bfa5" : "#1e90ff";
      style.underline = true;
    }
    if (mobile && tag === "font") {
      const color = parseColor(node.getAttribute("color"), options.platform);
      if (color) { style.color = color; style.explicitColor = true; }
      const family = (node.getAttribute("face") || "").toLowerCase();
      if (["sans-serif", "serif", "monospace"].includes(family)) style.family = family;
    }
    const size = fontSize(css["font-size"], inherited.size, options);
    if (size !== null) style.size = size;
    const weight = css["font-weight"]?.toLowerCase();
    if (weight === "normal") style.weight = 400;
    else if (weight === "bold") style.weight = 700;
    else if (weight === "bolder") style.weight = mobile ? 700 : Math.min(900, (style.weight || 400) + 300);
    else if (weight === "lighter" && !mobile) style.weight = Math.max(100, (style.weight || 400) - 300);
    else if (/^\d+$/.test(weight || "")) style.weight = mobile ? (Number(weight) >= 600 ? 700 : 400) : clamp(Number(weight), 100, 900);
    const fontStyle = css["font-style"]?.toLowerCase();
    if (["normal", "italic", "oblique"].includes(fontStyle)) style.italic = fontStyle !== "normal";
    for (const property of mobile ? ["text-decoration"] : ["text-decoration", "text-decoration-line"]) {
      if (css[property] !== undefined) {
        const decoration = css[property].toLowerCase();
        if (mobile || /underline|line-through|\bnone\b/.test(decoration)) {
          style.underline = decoration.includes("underline");
          style.strike = decoration.includes("line-through");
        }
      }
    }
    const color = parseColor(css.color, options.platform);
    if (color) { style.color = color; style.explicitColor = true; }
    if (mobile) {
      const background = parseColor(css["background-color"] ?? css.background, options.platform);
      if (background) style.background = background;
      const family = css["font-family"]?.split(",")[0].trim().replace(/^["']|["']$/g, "").toLowerCase();
      if (["sans-serif", "serif", "monospace"].includes(family)) style.family = family;
      if (blockTags.has(tag) && /^(center|left|start|right|end)$/i.test(css["text-align"] || "")) style.align = css["text-align"].toLowerCase();
    }
    return style;
  }

  function resourceUrl(value, image, options) {
    const raw = String(value || "").trim();
    if (!raw) return null;
    if (image && /^data:/i.test(raw)) {
      if (!/^data:image\/(?:png|jpe?g|gif|webp|bmp);base64,[\da-z+/=\s]+$/i.test(raw)) return null;
      try {
        const bytes = atob(raw.slice(raw.indexOf(",") + 1));
        return bytes.length <= 5 * 1024 * 1024 ? raw : null;
      } catch { return null; }
    }
    try {
      const base = new URL(options.baseUrl);
      const validBase = options.platform === "pc" ? base.protocol === "https:" : ["https:", "http:"].includes(base.protocol);
      const url = validBase ? new URL(raw, base) : new URL(raw);
      const protocols = image ? (options.platform === "pc" ? ["https:"] : ["https:", "http:"]) : (options.platform === "pc" ? ["https:", "http:", "mailto:"] : ["https:", "http:", "mailto:", "tel:"]);
      return protocols.includes(url.protocol) ? url.href : null;
    } catch {
      try {
        const url = new URL(raw);
        const allowed = image ? (options.platform === "pc" ? ["https:"] : ["http:", "https:"]) : (options.platform === "pc" ? ["http:", "https:", "mailto:"] : ["http:", "https:", "mailto:", "tel:"]);
        return allowed.includes(url.protocol) ? url.href : null;
      } catch { return null; }
    }
  }

  function imageLength(value, dimension, options, contentWidth) {
    const raw = String(value || "").trim().toLowerCase();
    const match = raw.match(/^(\d+(?:\.\d+)?)(px|dp|pt|em|rem|%)?$/);
    if (!match || Number(match[1]) <= 0) return null;
    let number = Number(match[1]);
    const unit = match[2] || "px";
    if (options.platform === "mobile") {
      if (!["px", "dp", "%"].includes(unit) || (dimension === "height" && unit === "%")) return null;
      number = Math.min(16384, number);
      return unit === "%" ? contentWidth * number / 100 : number;
    }
    if (unit === "dp") return null;
    const upper = dimension === "height" ? 220 : Math.min(300, contentWidth);
    if (unit === "%") number *= upper / 100;
    if (unit === "pt") number *= 4 / 3;
    if (unit === "em") number *= upper;
    if (unit === "rem") number *= 14;
    return Number.isFinite(number) ? number : null;
  }

  function imageModel(node, options, contentWidth) {
    const css = declarations(node.getAttribute("style"), options.platform);
    const attribute = name => css[name] !== undefined ? css[name] : node.getAttribute(name);
    return {
      kind: "image", src: resourceUrl(node.getAttribute("src"), true, options), alt: node.getAttribute("alt") || "",
      width: imageLength(attribute("width"), "width", options, contentWidth),
      height: imageLength(attribute("height"), "height", options, contentWidth),
      maxWidth: options.platform === "mobile" ? imageLength(css["max-width"], "width", options, contentWidth) : null,
      contentWidth,
    };
  }

  function integerAttribute(node, name, fallback, platform) {
    const raw = (node.getAttribute(name) || "").trim();
    if (!/^[+-]?\d+$/.test(raw)) return fallback;
    const value = Number(raw);
    return Number.isSafeInteger(value) && (platform !== "pc" || (value >= -2147483648 && value <= 2147483647)) ? value : fallback;
  }

  function projection(value, input = {}) {
    const options = { platform: "mobile", kind: "notice", baseUrl: "https://api.example.invalid/", contentWidth: 272, ...input };
    options.baseSize = options.platform === "mobile" ? (options.kind === "notice" ? 15 : 14) : (options.fontSize || 14);
    const mobile = options.platform === "mobile";
    const template = document.createElement("template");
    const source = String(value ?? "").replace(/\r\n?/g, "\n");
    const plain = mobile && !/<\/?[a-z][^>]*>/i.test(source);
    if (!plain) template.innerHTML = source;
    const blocks = [];
    let current = null;
    let explicitBreak = false;
    const initial = { size: mobile ? options.baseSize : null, weight: 400, italic: false, underline: false, strike: false };
    const baseContext = { depth: 0, quote: 0, contentWidth: options.contentWidth };

    function paragraph(style, context) {
      if (!current) {
        current = { kind: "paragraph", runs: [], style: { ...style }, context: { ...context } };
        blocks.push(current);
        if (!mobile && context.quotePrefix?.pending) {
          current.runs.push({ kind: "text", text: "❯ ", style: { ...style, weight: 700 } });
          context.quotePrefix.pending = false;
        }
      }
      return current;
    }
    function boundary(explicit = false, style = initial, context = baseContext) {
      if (mobile && explicit) {
        paragraph(style, context);
        blocks.push({ kind: "break", explicit: true });
        current = null;
        explicitBreak = true;
      } else if (current?.runs.length) {
        if (mobile) blocks.push({ kind: "break", explicit: false });
        current = null;
        explicitBreak = false;
      }
    }
    function text(value, style, context, preserve = false) {
      let content = preserve ? value : value.replace(mobile ? /[\t\n\r\f ]+/g : /\s+/g, " ");
      const existing = current?.runs.at(-1);
      if (!preserve && (!current?.runs.length || existing?.text?.endsWith(" "))) content = content.replace(/^ +/, "");
      if (!content) return;
      if (mobile && preserve && content.includes("\n")) {
        content.split("\n").forEach((part, i) => { if (i) boundary(true, style, context); if (part) text(part, style, context, true); });
        return;
      }
      paragraph(style, context).runs.push({ kind: "text", text: content, style: { ...style } });
      explicitBreak = false;
    }
    function children(node, style, context) { for (const child of node.childNodes) visit(child, style, context); }
    function visit(node, inherited, context) {
      if (node.nodeType === 3) { text(node.nodeValue, inherited, context, context.pre); return; }
      if (node.nodeType !== 1) return;
      const tag = node.localName;
      if ((mobile ? ["head", "title", "script", "style", "template"] : ["script", "style", "iframe", "object", "embed"]).includes(tag)) return;
      const css = declarations(node.getAttribute("style"), options.platform);
      if (mobile && (node.hasAttribute("hidden") || css.display?.toLowerCase() === "none" || (tag !== "li" && css.visibility?.toLowerCase() === "hidden"))) return;
      const style = nodeStyle(node, inherited, options, css);
      if (tag === "a") style.href = resourceUrl(node.getAttribute("href"), false, options);
      if (tag === "br") { boundary(mobile, style, context); return; }
      if (tag === "hr") {
        boundary(); blocks.push({ kind: "rule", context: { ...context } }); current = null; return;
      }
      if (tag === "img") {
        const image = { ...imageModel(node, options, context.contentWidth), style };
        if (mobile) paragraph(style, context).runs.push(image);
        else { boundary(); blocks.push(image); }
        return;
      }
      if (tag === "ol" || tag === "ul") {
        boundary();
        const nested = [];
        const reversed = mobile && node.hasAttribute("reversed");
        let counter = integerAttribute(node, "start", reversed ? [...node.children].filter(child => child.localName === "li").length : 1, options.platform);
        for (const child of node.children) {
          if (child.localName !== "li") continue;
          const liCss = declarations(child.getAttribute("style"), options.platform);
          if (mobile && (child.hasAttribute("hidden") || liCss.display?.toLowerCase() === "none")) continue;
          counter = integerAttribute(child, "value", counter, options.platform);
          const marker = tag === "ol" ? `${counter}.` : "•";
          counter += reversed ? -1 : 1;
          const before = blocks.length;
          const bodyStyle = nodeStyle(child, style, options, liCss);
          const itemContext = { ...context, depth: context.depth + 1, contentWidth: mobile ? Math.max(1, context.contentWidth - 18) : Math.max(1, context.contentWidth - 26) };
          children(child, bodyStyle, itemContext);
          boundary();
          const itemBlocks = blocks.splice(before);
          nested.push({ marker, style: mobile ? bodyStyle : style, blocks: itemBlocks, context: itemContext });
        }
        blocks.push({ kind: "list", items: nested, context: { ...context } }); current = null;
        return;
      }
      const block = blockTags.has(tag) || (!mobile && tag === "pre");
      if (block) boundary();
      const nextContext = { ...context, pre: !mobile && (context.pre || tag === "pre"), quote: context.quote + (tag === "blockquote" ? 1 : 0) };
      if (!mobile && tag === "blockquote") nextContext.quotePrefix = { pending: true };
      children(node, style, nextContext);
      if (block) boundary();
    }
    if (plain) text(source, initial, baseContext, true);
    else children(template.content, initial, baseContext);
    while (blocks.at(-1)?.kind === "break" && !blocks.at(-1).explicit) blocks.pop();
    if (mobile && explicitBreak) blocks.push({ kind: "paragraph", runs: [], style: initial, context: baseContext, trailing: true });
    return { blocks, options };
  }

  function applyRunStyle(node, style, options) {
    if (style.size !== null && style.size !== undefined) node.style.fontSize = `${style.size * (options.platform === "mobile" ? options.fontScale || 1 : 1)}px`;
    node.style.fontWeight = String(style.weight || 400);
    node.style.fontStyle = style.italic ? "italic" : "normal";
    node.style.textDecoration = [style.underline && "underline", style.strike && "line-through"].filter(Boolean).join(" ") || "none";
    if (style.color) node.style.color = style.color;
    if (style.background) node.style.backgroundColor = style.background;
    if (style.family) node.style.fontFamily = style.family === "monospace" ? "Consolas, monospace" : style.family;
    if (style.vertical) node.style.verticalAlign = style.vertical === "sup" ? "super" : "sub";
  }

  function imageBox(model, options, intrinsicWidth = 0, intrinsicHeight = 0) {
    if (options.platform === "pc") {
      const widthLimit = Math.max(1, Math.min(300, model.contentWidth, model.width ?? Infinity));
      const heightLimit = Math.max(1, Math.min(220, model.height ?? Infinity));
      const ratio = intrinsicWidth > 0 && intrinsicHeight > 0 ? intrinsicHeight / intrinsicWidth : 1;
      const width = Math.min(widthLimit, heightLimit / ratio);
      return { width, height: width * ratio, widthLimit, heightLimit };
    }
    const density = Math.max(.1, options.density || 3);
    const viewport = Math.max(1, Math.round(model.contentWidth * density));
    const maximum = Math.max(1, Math.min(viewport, (model.maxWidth ?? model.contentWidth) * density));
    const ratio = intrinsicWidth > 0 && intrinsicHeight > 0 ? intrinsicHeight / intrinsicWidth : null;
    const width = model.width !== null ? model.width * density : (model.height !== null && ratio ? model.height * density / ratio : intrinsicWidth || maximum);
    const height = model.height !== null ? model.height * density : ratio ? width * ratio : 64 * density;
    const shrink = Math.min(1, maximum / Math.max(1, width));
    return { width: Math.max(1, Math.min(viewport, Math.round(width * shrink))) / density, height: Math.max(1, Math.round(height * shrink)) / density };
  }

  async function bitmapSource(url, signal) {
    const response = await fetch(url, { signal, credentials: "omit", referrerPolicy: "no-referrer" });
    if (!response.ok || !response.headers.get("content-type")?.toLowerCase().startsWith("image/") || /svg/i.test(response.headers.get("content-type"))) throw new Error("图片响应不可用");
    if (new URL(url, location.href).protocol === "https:" && new URL(response.url || url, location.href).protocol !== "https:") throw new Error("图片跳转协议不可用");
    if (Number(response.headers.get("content-length")) > 5 * 1024 * 1024) { await response.body?.cancel(); throw new Error("图片超过 5 MiB"); }
    const reader = response.body?.getReader();
    if (!reader) throw new Error("图片响应为空");
    const chunks = [];
    let bytes = 0;
    try {
      while (true) {
        const { value, done } = await reader.read();
        if (done) break;
        bytes += value.byteLength;
        if (bytes > 5 * 1024 * 1024) { await reader.cancel(); throw new Error("图片超过 5 MiB"); }
        chunks.push(value);
      }
    } finally { reader.releaseLock(); }
    return URL.createObjectURL(new Blob(chunks, { type: response.headers.get("content-type") }));
  }

  function renderImage(model, options, lifecycle) {
    const mobile = options.platform === "mobile";
    const box = element("span", `client-image ${mobile ? "mobile-image" : "pc-image"}`);
    const placeholder = element("span", "image-placeholder");
    const text = element("span", "image-placeholder-text");
    const image = element("img");
    image.alt = model.alt;
    image.title = model.alt;
    image.hidden = true;
    box.append(placeholder, image);
    const size = (width, height, loaded = false) => {
      const bounds = imageBox(model, options, width, height);
      if (mobile) {
        box.style.width = `${bounds.width}px`; box.style.height = `${bounds.height}px`;
        image.style.width = "100%"; image.style.height = "100%";
      } else if (loaded) {
        box.style.width = `${bounds.width}px`; box.style.height = `${bounds.height}px`;
        image.style.width = `${bounds.width}px`; image.style.height = `${bounds.height}px`;
      } else { box.style.maxWidth = `${bounds.widthLimit}px`; }
    };
    function state(mode, reason = "") {
      box.dataset.state = mode;
      placeholder.replaceChildren();
      if (mobile && mode === "loading") placeholder.append(element("span", "image-spinner"));
      text.textContent = mobile ? (mode === "loading" ? "图片加载中……" : model.alt.trim() || "图片加载失败") : (model.alt || (mode === "loading" ? "图片加载中…" : reason === "invalid" ? "图片无法显示" : "图片加载失败"));
      placeholder.append(text);
      box.title = reason && reason !== "invalid" ? `${text.textContent}；${reason}` : model.alt;
    }
    size(0, 0);
    state("loading");
    if (options.imageState === "loading") return box;
    if (options.imageState === "failed" || (!model.src && options.imageState !== "sample")) { state("failed", "invalid"); return box; }
    const source = options.imageState === "sample" ? sampleImageUrl : model.src;
    if (lifecycle.bitmaps) {
      const lease = lifecycle.bitmaps.acquire(source);
      lifecycle.releases.push(lease.release);
      const display = bitmap => {
        if (lifecycle.disposed) return;
        size(bitmap.width, bitmap.height, true);
        image.src = bitmap.url; image.hidden = false; placeholder.hidden = true; box.dataset.state = "success";
      };
      if (lease.entry.state === "ready") display(lease.entry);
      else lease.ready.then(display, () => { if (!lifecycle.disposed) state("failed", "下载或解码失败；外部图片需允许浏览器跨域读取"); });
      return box;
    }
    const controller = new AbortController();
    lifecycle.controllers.push(controller);
    const timer = setTimeout(() => controller.abort(), 10_000);
    image.onload = () => {
      clearTimeout(timer);
      if (lifecycle.disposed) return;
      size(image.naturalWidth, image.naturalHeight, true);
      placeholder.hidden = true; image.hidden = false; box.dataset.state = "success";
    };
    image.onerror = () => { clearTimeout(timer); if (!lifecycle.disposed) state("failed", "下载或解码失败；外部图片需允许浏览器跨域读取"); };
    bitmapSource(source, controller.signal).then(url => {
      if (lifecycle.disposed) { URL.revokeObjectURL(url); return; }
      lifecycle.urls.push(url); image.src = url;
    }).catch(() => { clearTimeout(timer); if (!lifecycle.disposed) state("failed", "下载或解码失败；外部图片需允许浏览器跨域读取"); });
    return box;
  }

  function renderProjection(model, lifecycle = { controllers: [], urls: [], disposed: false }, onAction = () => {}) {
    const { options } = model;
    const mobile = options.platform === "mobile";
    const root = element("div", `rich-flow ${mobile ? "mobile-flow" : "pc-flow"}`);
    function appendImage(model, target) {
      const image = renderImage(model, options, lifecycle);
      if (!model.style?.href) { target.append(image); return; }
      const link = element("a", "rich-image-link");
      link.href = model.style.href; link.title = model.style.href;
      link.addEventListener("click", event => { event.preventDefault(); onAction(`链接目标：${model.style.href}`); });
      link.append(image); target.append(link);
    }
    function blocksInto(blocks, target) {
      for (let index = 0; index < blocks.length; index++) {
        const block = blocks[index];
        if (block.kind === "break") {
          // Block boundaries already separate lines. Explicit repeated breaks
          // additionally create empty line boxes, including trailing blank lines.
          if (block.explicit && (index === 0 || blocks[index - 1].kind === "break")) target.append(element("div", "mobile-empty-line", "\u200b"));
          continue;
        }
        if (block.kind === "rule") { target.append(element("div", "rich-rule")); continue; }
        if (block.kind === "image") { appendImage(block, target); continue; }
        if (block.kind === "list") {
          const list = element("div", "rich-list");
          for (const item of block.items) {
            const row = element("div", "rich-item");
            const marker = element("span", `rich-marker${mobile && item.marker === "•" ? " bullet-marker" : ""}`, item.marker + (mobile && item.marker !== "•" ? " " : ""));
            applyRunStyle(marker, item.style, options);
            const body = element("div", "rich-flow rich-item-body");
            blocksInto(item.blocks, body);
            if (!body.childNodes.length) body.append(element("div", "flow-block", "\u200b"));
            row.append(marker, body); list.append(row);
          }
          target.append(list); continue;
        }
        const paragraph = element("div", `flow-block${block.context.pre ? " rich-pre" : ""}`);
        if (mobile && block.style.align) paragraph.style.textAlign = block.style.align;
        if (mobile && block.context.quote) {
          paragraph.style.borderInlineStart = `${2 * block.context.quote / (options.density || 3)}px solid #0000ff`;
          paragraph.style.paddingInlineStart = `${2 * block.context.quote / (options.density || 3)}px`;
        }
        for (const run of block.runs) {
          if (run.kind === "image") { appendImage(run, paragraph); continue; }
          const span = element(run.style.href ? "a" : "span", run.style.href ? "rich-link" : "", run.text);
          applyRunStyle(span, run.style, options);
          if (run.style.href) {
            span.href = run.style.href; span.title = run.style.href;
            span.addEventListener("click", event => { event.preventDefault(); onAction(`链接目标：${run.style.href}`); });
          }
          paragraph.append(span);
        }
        if (!paragraph.childNodes.length) paragraph.append(document.createTextNode("\u200b"));
        target.append(paragraph);
      }
    }
    blocksInto(model.blocks, root);
    return root;
  }

  function preview(options, data, onAction = () => {}, bitmapCache = null) {
    const lifecycle = { controllers: [], urls: [], releases: [], disposed: false, bitmaps: bitmapCache || createBitmapCache() };
    const mobile = options.platform === "mobile";
    const forced = data.kind === "update" && data.force;
    const host = element("div", "client-preview-host");
    const frameWidth = mobile ? options.viewportWidth : options.desktopWidth || 720;
    host.style.width = `${frameWidth}px`; host.style.height = `${options.windowHeight}px`;
    host.style.visibility = "hidden";
    host.dataset.previewState = "pending";
    host.setAttribute("aria-hidden", "true");
    const shadow = host.attachShadow({ mode: "open" });
    const frame = element("div", `client-preview ${mobile ? "android-preview" : "desktop-preview"}`);
    frame.dataset.theme = options.theme;
    frame.dataset.kind = data.kind;
    frame.dataset.mode = forced ? "forced" : "optional";
    frame.style.setProperty("--frame-w", `${frameWidth}px`);
    frame.style.setProperty("--frame-h", `${options.windowHeight}px`);
    frame.style.setProperty("--font-scale", options.fontScale);
    frame.style.setProperty("--client-font-size", `${options.fontSize}px`);
    frame.style.setProperty("--dialog-w", `${options.dialogWidth}px`);
    frame.style.setProperty("--scrim", options.scrim);
    frame.style.fontFamily = options.fontFamily;
    const mask = element("div", "client-mask");
    const card = element("div", "client-dialog");
    card.setAttribute("role", "dialog"); card.setAttribute("aria-label", data.kind === "notice" ? "公告预览" : "更新预览");
    const column = element("div", "content-column");
    const heading = element("div", "popup-title");
    heading.textContent = data.kind === "notice" ? (data.title === "" ? (mobile ? "公告" : "通知") : data.title) : mobile ? "发现新版本" : `${forced ? "必须更新流萤加速器" : "发现流萤加速器新版本"} ${data.version}`;
    column.append(heading);
    if (mobile && data.kind === "update") column.append(element("div", "popup-version", `版本: ${data.version}`));
    if (!mobile && forced) column.append(element("div", "forced-warning", "当前版本已停止使用，请完成更新后继续。此窗口不能关闭。"));
    const contentWidth = mobile ? Math.max(1, Math.min(options.dialogWidth, options.viewportWidth) - 48) : forced ? 440 : 310;
    if (data.kind === "notice" || data.content !== "") {
      const viewport = element("div", "rich-viewport");
      const model = projection(data.content, { ...options, kind: data.kind, contentWidth });
      viewport.append(renderProjection(model, lifecycle, onAction)); column.append(viewport);
    }
    if (!mobile && forced) column.append(element("div", "download-status", "准备打开下载页面。"));
    const actions = element("div", "client-actions");
    function close() {
      if (forced) { onAction("强制更新不能通过返回键或窗口外点击关闭。"); return; }
      card.hidden = true; mask.hidden = true; onAction("已关闭预览弹窗，可点击“重新显示”恢复。");
    }
    function button(label, outlined, action, target = actions) {
      const slot = element("div", "button-slot");
      const control = element("button", `client-button${outlined ? " outlined" : ""}`);
      control.type = "button"; control.append(element("span", "button-label", label));
      control.addEventListener("click", action); slot.append(control); target.append(slot);
    }
    const download = () => {
      onAction(data.downloadUrl ? `下载目标：${data.downloadUrl}（预览不发起下载）` : "尚未填写下载地址。");
      if (!mobile && forced) {
        column.querySelector(".download-status").textContent = data.downloadUrl ? "已模拟打开下载页面，请完成更新。" : "未配置下载地址。";
        actions.querySelector(".button-label").textContent = data.downloadUrl ? "重新打开下载页面" : "立即更新";
        column.querySelector(".download-status").classList.toggle("download-error", !data.downloadUrl);
      }
    };
    if (data.kind === "notice") button(mobile ? "我知道了" : "知道啦", false, close);
    else if (mobile && !forced) {
      const ignore = element("div", "ignore-row");
      button("忽略当前新版本更新内容", true, () => { close(); onAction(`已模拟忽略版本 ${data.version}，未写入客户端忽略记录。`); }, ignore);
      actions.append(ignore);
      const row = element("div", "action-row");
      button("稍后更新", true, close, row); button("立即更新", false, download, row); actions.append(row);
    } else if (!mobile && !forced) {
      button("关闭", true, close); button("前往下载", false, download);
    } else button("立即更新", false, download);
    column.append(actions);
    if (!mobile && !forced) card.append(element("div", "notification-icon", "ⓘ"));
    card.append(column);
    mask.addEventListener("click", close);
    frame.append(mask, card);
    frame.tabIndex = 0;
    frame.addEventListener("keydown", event => { if (event.key === "Escape") { event.preventDefault(); event.stopPropagation(); close(); } });
    shadow.append(frame);
    const stylesReady = attachPreviewStyles(shadow);
    // A disposed, never-presented preview can still receive a late link error.
    void stylesReady.catch(() => {});
    function calibrate() {
      if (lifecycle.disposed || !host.isConnected) return;
      if (mobile) {
        for (const row of card.querySelectorAll(".rich-item")) {
          const marker = row.querySelector(":scope > .rich-marker");
          const columnWidth = `${marker.getBoundingClientRect().width + parseFloat(getComputedStyle(marker).marginRight)}px`;
          if (row.style.getPropertyValue("--marker-column") !== columnWidth) row.style.setProperty("--marker-column", columnWidth);
        }
      }
      if (card.offsetHeight > frame.clientHeight) onAction("当前窗口高度不足以容纳完整弹窗，请调整可用高度、字体或宽度；小屏真机仍需实际校准。");
    }
    const observer = typeof ResizeObserver === "function" ? new ResizeObserver(() => { if (host.dataset.previewState === "ready") calibrate(); }) : null;
    observer?.observe(card);
    return {
      host,
      async prepare() {
        await stylesReady;
        if (lifecycle.disposed || !host.isConnected) return false;
        // Force layout while hidden, then finish font and list measurements
        // before the first visible paint. No fixed presentation delay is used.
        frame.getBoundingClientRect();
        if (document.fonts?.status === "loading") await document.fonts.ready;
        if (lifecycle.disposed || !host.isConnected) return false;
        calibrate();
        return true;
      },
      present() { host.dataset.previewState = "ready"; host.style.visibility = ""; host.removeAttribute("aria-hidden"); calibrate(); },
      dispose() {
        lifecycle.disposed = true; observer?.disconnect();
        lifecycle.controllers.forEach(controller => controller.abort()); lifecycle.urls.forEach(url => URL.revokeObjectURL(url));
        lifecycle.releases.forEach(release => release());
        if (bitmapCache === null) lifecycle.bitmaps.dispose();
      },
      show() { card.hidden = false; mask.hidden = false; },
    };
  }

  const commonTools = [["strong", "粗体", "B"], ["em", "斜体", "I"], ["u", "下划线", "U"], ["s", "删除线", "S"], ["mark", "高亮", "高亮"], ["p", "段落", "段落"], ["br", "换行", "换行"], ["ul", "无序列表", "• 列表"], ["ol", "有序列表", "1. 列表"], ["blockquote", "引用", "引用"], ["hr", "分隔线", "分隔线"], ["link", "插入链接", "链接"], ["image", "插入图片", "图片"]];

  function editorHtml(name, label, value, placeholder) {
    const platform = name === "pcChangelog" ? "pc" : "mobile";
    const notice = name === "noticeContent";
    return `<div class="wide rich-text-field rte" data-rich-text-field="${escapeHtml(name)}" data-preview-platform="${platform}">
      <div class="rich-text-field-head"><label for="${escapeHtml(name)}">${escapeHtml(label)}</label><div class="update-tabs rich-text-tabs" role="group" aria-label="${escapeHtml(label)}显示模式"><button class="active" type="button" data-editor-mode="edit" aria-pressed="true">编辑</button><button type="button" data-editor-mode="split" aria-pressed="false">编辑并预览</button><button type="button" data-editor-mode="preview" aria-pressed="false">预览</button></div></div>
      <div class="rte-toolbar" role="toolbar" aria-label="${escapeHtml(label)} HTML 快捷输入">
        ${commonTools.map(([tool, title, text]) => `<button type="button" data-html-tool="${tool}" title="${title}">${text}</button>`).join("")}
        <label class="rte-tool-select"><span class="sr-only">标题级别</span><select data-html-heading><option value="">标题</option>${[1, 2, 3, 4, 5, 6].map(n => `<option value="h${n}">H${n} 标题</option>`).join("")}</select></label>
        <label class="rte-tool-select"><span class="sr-only">文字大小</span><select data-html-size><option value="">字号</option>${[10, 12, 14, 15, 16, 18, 20, 24, 28].map(n => `<option value="${n}">${n}px</option>`).join("")}</select></label>
        <label class="rte-color-tool" title="文字颜色"><span>文字色</span><input type="color" value="#00bfa5" data-html-color aria-label="选择文字颜色"></label><button type="button" data-html-tool="color" title="给选中文字应用颜色">应用颜色</button>
        ${notice || platform === "mobile" ? '<label class="rte-tool-select"><span class="sr-only">移动端专属元素</span><select data-html-extra><option value="">移动端元素</option><option value="sup">上标</option><option value="sub">下标</option><option value="big">大字</option><option value="small">小字</option><option value="tt">等宽字</option><option value="center">居中段落</option><option value="right">靠右段落</option></select></label>' : ""}
        ${notice || platform === "pc" ? '<label class="rte-tool-select"><span class="sr-only">PC 端专属元素</span><select data-html-extra><option value="">PC 端元素</option><option value="code">行内代码</option><option value="pre">代码块</option><option value="kbd">按键</option></select></label>' : ""}
      </div>
      <div class="rte-workspace" data-editor-workspace><div class="rte-source"><textarea id="${escapeHtml(name)}" name="${escapeHtml(name)}" maxlength="16384" spellcheck="false" placeholder="${escapeHtml(placeholder)}">${escapeHtml(value || "")}</textarea><div class="rte-source-footer"><span>选中文字后点击按钮可包裹标签；未选中时插入示例。</span><span data-editor-count>${String(value || "").length} / 16384</span></div></div>
      <section class="rte-preview" aria-label="客户端预览" hidden>
        <div class="rte-preview-bar">${notice ? '<div class="update-tabs" role="group" aria-label="预览客户端"><button type="button" data-client-platform="mobile" class="active" aria-pressed="true">移动端</button><button type="button" data-client-platform="pc" aria-pressed="false">PC 端</button></div>' : `<strong>${platform === "mobile" ? "移动端" : "PC 端"}弹窗预览</strong>`}<label>主题<select data-preview-option="theme"><option value="light">浅色</option><option value="dark">深色</option></select></label><button type="button" data-preview-show>重新显示</button></div>
        <details class="rte-preview-options"><summary>预览参数</summary><div class="rte-options-grid">
          <label class="rte-base-url">客户端 API 基址<input type="text" data-preview-option="baseUrl" value="https://api.example.invalid/" placeholder="https://api.example.com/"></label>
          <label>图片状态<select data-preview-option="imageState"><option value="auto">实际加载</option><option value="loading">模拟加载中</option><option value="sample">成功（示意图）</option><option value="failed">模拟失败</option></select></label>
          <label>预览字体<select data-preview-option="fontFamily"><option value='"Noto Sans SC", Roboto, system-ui, sans-serif'>Noto / 系统回退</option><option value="system-ui, sans-serif">系统无衬线</option><option value="serif">系统衬线</option><option value="monospace">系统等宽</option></select></label>
          <label data-option-platform="mobile">弹窗宽度 dp<input type="number" list="rte-dialog-widths" data-preview-option="dialogWidth" min="200" max="600" value="320"></label>
          <label data-option-platform="mobile">字体缩放<select data-preview-option="fontScale"><option value="1">1.0</option><option value="1.15">1.15</option><option value="1.3">1.3</option><option value="1.5">1.5</option></select></label>
          <label data-option-platform="mobile">窗口宽度 dp<input type="number" data-preview-option="viewportWidth" min="240" max="1200" value="360"></label>
          <label data-option-platform="mobile">目标 density<input type="number" data-preview-option="density" min="0.1" max="6" step="0.1" value="3"></label>
          <label data-option-platform="pc" hidden>客户端基准字号<input type="number" data-preview-option="fontSize" min="8" max="20" value="14"></label>
          <label>可用窗口高度<input type="number" data-preview-option="windowHeight" min="240" max="1600" value="800"></label>
          <label>遮罩透明度<input type="number" data-preview-option="scrim" min="0" max="1" step="0.01" value="0.32"></label>
        </div></details>
        <p class="rte-preview-note" data-preview-note></p><div class="rte-preview-scroll"><div data-preview-mount></div></div><p class="rte-preview-feedback" role="status" data-preview-feedback>可点击弹窗按钮体验状态；链接和下载仅显示目标地址。</p><p class="rte-preview-note">外部图片需允许浏览器跨域读取；“成功（示意图）”用于检查图片布局。</p>
      </section></div>
      <p class="rte-help">常用按钮使用双端支持的元素；专属元素以客户端为准。预览为原生布局近似，字体与真机可能有差异。</p>
    </div>`;
  }

  function insertText(textarea, replacement, start, end, selectionStart = replacement.length, selectionEnd = selectionStart) {
    if (textarea.value.length - (end - start) + replacement.length > textarea.maxLength) return false;
    textarea.focus(); textarea.setSelectionRange(start, end);
    // insertText keeps the browser undo history; setRangeText is the fallback.
    if (!document.execCommand?.("insertText", false, replacement)) textarea.setRangeText(replacement, start, end, "end");
    textarea.setSelectionRange(start + selectionStart, start + selectionEnd);
    textarea.dispatchEvent(new Event("input", { bubbles: true }));
    return true;
  }

  function insertDialog(textarea, type, report) {
    document.querySelector(".rte-insert-dialog")?.remove();
    const selection = { start: textarea.selectionStart, end: textarea.selectionEnd };
    const selected = textarea.value.slice(selection.start, selection.end);
    const dialog = element("dialog", "rte-insert-dialog");
    dialog.innerHTML = `<form><h2>${type === "link" ? "插入链接" : "插入图片"}</h2><label>${type === "link" ? "链接地址" : "图片地址"}<input name="url" required maxlength="8192" placeholder="https://example.com/ 或 /相对路径"></label><label>${type === "link" ? "显示文字" : "替代文字 alt"}<input name="text" maxlength="1000" value="${escapeHtml(selected)}" placeholder="${type === "link" ? "查看详情" : "图片说明"}"></label>${type === "image" ? '<div class="rte-insert-size"><label>宽度（可选）<input name="width" placeholder="240 或 100%" pattern="[0-9]+([.][0-9]+)?(px|dp|%)?"></label><label>高度（可选）<input name="height" placeholder="120" pattern="[0-9]+([.][0-9]+)?(px|dp|%)?"></label></div><p>PC 端按尺寸上界等比缩放；移动端指定宽高时可改变比例。</p>' : ""}<div class="dialog-actions"><button class="secondary" type="button" data-cancel>取消</button><button class="primary" type="submit">插入</button></div></form>`;
    document.body.append(dialog);
    const close = () => { dialog.close(); dialog.remove(); textarea.focus(); };
    dialog.querySelector("[data-cancel]").onclick = close;
    dialog.addEventListener("cancel", event => { event.preventDefault(); close(); });
    dialog.querySelector("form").onsubmit = event => {
      event.preventDefault();
      const form = new FormData(event.target);
      const url = escapeHtml(String(form.get("url") || "").trim());
      const text = escapeHtml(form.get("text") || (type === "link" ? "查看详情" : ""));
      const dimensions = ["width", "height"].map(key => form.get(key) ? ` ${key}="${escapeHtml(form.get(key))}"` : "").join("");
      const html = type === "link" ? `<a href="${url}">${text}</a>` : `<img src="${url}" alt="${text}"${dimensions}>`;
      if (!insertText(textarea, html, selection.start, selection.end)) { report("内容超过 16384 字符，请先缩短正文。", "bad"); return; }
      close();
    };
    dialog.showModal();
  }

  function mountEditors(form, report = () => {}) {
    disposeEditors();
    const disposers = [];
    const refreshers = [];
    const bitmapCache = createBitmapCache();
    for (const field of form.querySelectorAll("[data-rich-text-field]")) {
      const textarea = field.querySelector("textarea");
      const panel = field.querySelector(".rte-preview");
      const source = field.querySelector(".rte-source");
      let mode = "edit", currentPreview = null, pendingPreview = null, pendingContainer = null, timer;
      let currentKey = "", pendingKey = "", renderVersion = 0, disposed = false;
      let platform = field.dataset.previewPlatform;
      const feedback = text => { field.querySelector("[data-preview-feedback]").textContent = text; };
      const optionNodes = Object.fromEntries([...field.querySelectorAll("[data-preview-option]")].map(node => [node.dataset.previewOption, node]));
      // Calibration controls are not part of the configuration being saved.
      Object.values(optionNodes).forEach(node => node.setAttribute("form", "rte-preview-calibration"));
      const numeric = (name, fallback, min, max) => {
        const raw = optionNodes[name].value;
        return raw.trim() && Number.isFinite(Number(raw)) ? clamp(Number(raw), min, max) : fallback;
      };
      const previewScroll = field.querySelector(".rte-preview-scroll");
      const previewMount = field.querySelector("[data-preview-mount]");
      let availableWidth = previewScroll.clientWidth;
      const centerPreview = () => { previewScroll.scrollLeft = Math.max(0, (previewScroll.scrollWidth - previewScroll.clientWidth) / 2); };
      function cancelPending() {
        renderVersion++;
        pendingPreview?.dispose();
        pendingContainer?.remove();
        pendingPreview = null; pendingContainer = null; pendingKey = "";
        previewScroll.setAttribute("aria-busy", "false");
      }
      function refresh({ reopen = false } = {}) {
        clearTimeout(timer);
        if (disposed || mode === "edit") return;
        field.querySelectorAll("[data-option-platform]").forEach(node => { node.hidden = node.dataset.optionPlatform !== platform; });
        availableWidth = previewScroll.clientWidth;
        const options = {
          platform, theme: optionNodes.theme.value, baseUrl: optionNodes.baseUrl.value,
          fontFamily: optionNodes.fontFamily.value, imageState: optionNodes.imageState.value,
          fontScale: numeric("fontScale", 1, 1, 1.5), density: numeric("density", 3, .1, 6),
          dialogWidth: numeric("dialogWidth", 320, 200, 600), viewportWidth: numeric("viewportWidth", 360, 240, 1200),
          fontSize: numeric("fontSize", 14, 8, 20), windowHeight: numeric("windowHeight", platform === "mobile" ? 800 : 720, 240, 1600), scrim: numeric("scrim", .32, 0, 1),
        };
        const notice = textarea.name === "noticeContent";
        const prefix = textarea.name === "pcChangelog" ? "pc" : "mobile";
        const value = name => form.elements.namedItem(name)?.value || "";
        const data = { kind: notice ? "notice" : "update", title: value("noticeTitle"), version: value(`${prefix}VersionName`), content: textarea.value, force: !notice && form.elements.namedItem(`${prefix}UpdateForce`).checked, downloadUrl: value(`${prefix}DownloadUrl`) };
        // The PC window can follow the editor width; its client content/body
        // columns retain their fixed DIP dimensions, including in split mode.
        if (platform === "pc") options.desktopWidth = clamp(availableWidth - 2, data.force ? 526 : 422, 720);
        const key = JSON.stringify({ options, data });
        if (key === currentKey) {
          cancelPending();
          if (reopen) { currentPreview.show(); feedback("预览弹窗已重新显示。"); }
          centerPreview();
          return;
        }
        if (key === pendingKey) return;
        cancelPending();
        const version = renderVersion;
        const nextPreview = preview(options, data, text => { if (currentPreview === nextPreview) feedback(text); }, bitmapCache);
        pendingPreview = nextPreview; pendingKey = key;
        const scene = element("div", "rte-preview-scene");
        scene.append(nextPreview.host);
        if (currentPreview) {
          // Keep the visible scene in place while the next one is measured in
          // a clipped staging area that cannot change the current scroll size.
          scene.classList.add("rte-preview-staging");
        }
        previewMount.append(scene); pendingContainer = scene;
        previewScroll.setAttribute("aria-busy", "true");
        void nextPreview.prepare().then(ready => {
          if (!ready || disposed || version !== renderVersion || mode === "edit") return;
          const previous = currentPreview;
          // Promote in place: moving a shadow host would make fallback <link>
          // stylesheets reload and expose another unstyled frame.
          for (const child of [...previewMount.children]) { if (child !== scene) child.remove(); }
          scene.classList.remove("rte-preview-staging");
          currentPreview = nextPreview; currentKey = key;
          pendingPreview = null; pendingContainer = null; pendingKey = "";
          previewScroll.setAttribute("aria-busy", "false");
          const width = options.platform === "mobile" ? Math.max(1, Math.min(options.dialogWidth, options.viewportWidth) - 48) : data.force ? 440 : 310;
          field.querySelector("[data-preview-note]").textContent = options.platform === "mobile"
            ? `Android · 正文 ${width}dp · 最高 360dp · 弹窗宽度与遮罩为可调预览值`
            : `PC · 正文 ${width} DIP · 最高 ${data.force ? 360 : 320} DIP · ${data.force ? "居中强制更新，卡片固定浅色" : "右上角通知"}`;
          feedback("可点击弹窗按钮体验状态；链接和下载仅显示目标地址。");
          nextPreview.present(); centerPreview(); previous?.dispose();
        }, () => {
          if (disposed || version !== renderVersion) return;
          cancelPending();
          feedback("预览样式加载失败，请点击“重新显示”重试。");
        });
      }
      const schedule = () => { clearTimeout(timer); timer = setTimeout(refresh, 120); };
      const resizeObserver = typeof ResizeObserver === "function" ? new ResizeObserver(() => {
        if (availableWidth !== previewScroll.clientWidth) {
          availableWidth = previewScroll.clientWidth;
          if (mode !== "edit" && platform === "pc") schedule();
          else centerPreview();
        }
      }) : null;
      resizeObserver?.observe(previewScroll);
      refreshers.push(schedule);
      field.querySelectorAll("[data-editor-mode]").forEach(button => {
        button.onclick = () => {
          mode = button.dataset.editorMode;
          field.dataset.editorMode = mode;
          panel.hidden = mode === "edit"; source.hidden = mode === "preview";
          field.querySelector(".rte-toolbar").hidden = mode === "preview";
          field.querySelectorAll("[data-editor-mode]").forEach(other => { other.classList.toggle("active", other === button); other.setAttribute("aria-pressed", String(other === button)); });
          if (mode !== "edit") refresh({ reopen: true });
          else { clearTimeout(timer); cancelPending(); }
        };
      });
      field.querySelectorAll("[data-client-platform]").forEach(button => {
        button.onclick = () => {
          platform = button.dataset.clientPlatform;
          optionNodes.windowHeight.value = platform === "mobile" ? "800" : "720";
          field.querySelectorAll("[data-client-platform]").forEach(other => { other.classList.toggle("active", other === button); other.setAttribute("aria-pressed", String(other === button)); });
          refresh();
        };
      });
      if (platform === "pc") optionNodes.windowHeight.value = "720";
      field.querySelector("[data-preview-show]").onclick = () => { refresh({ reopen: true }); };
      field.querySelectorAll("[data-preview-option]").forEach(node => { node.addEventListener("input", schedule); });
      textarea.addEventListener("input", () => { field.querySelector("[data-editor-count]").textContent = `${textarea.value.length} / 16384`; schedule(); });
      function tool(tool, argument) {
        const start = textarea.selectionStart, end = textarea.selectionEnd;
        const selected = textarea.value.slice(start, end);
        if (tool === "link" || tool === "image") { insertDialog(textarea, tool, report); return; }
        let opening = `<${tool}>`, closing = `</${tool}>`, body = selected || "文字";
        if (tool === "br" || tool === "hr") { opening = `<${tool}>`; closing = ""; body = ""; }
        if (tool === "ul" || tool === "ol") body = (selected || "列表项一\n列表项二").split(/\r?\n/).map(line => `<li>${line || "列表项"}</li>`).join("");
        if (tool === "size" || tool === "color") { opening = `<span style="${tool === "size" ? `font-size:${argument}px` : `color:${field.querySelector("[data-html-color]").value}`}">`; closing = "</span>"; }
        if (tool === "center" || tool === "right") { opening = `<p style="text-align:${tool}">`; closing = "</p>"; }
        if (!insertText(textarea, opening + body + closing, start, end, opening.length, opening.length + body.length)) report("内容超过 16384 字符，请先缩短正文。", "bad");
      }
      field.querySelectorAll("[data-html-tool]").forEach(button => { button.onmousedown = event => event.preventDefault(); button.onclick = () => tool(button.dataset.htmlTool); });
      for (const attribute of ["data-html-heading", "data-html-extra", "data-html-size"]) {
        field.querySelectorAll(`[${attribute}]`).forEach(select => {
          select.onchange = () => { if (select.value) tool(attribute === "data-html-size" ? "size" : select.value, select.value); select.value = ""; };
        });
      }
      disposers.push(() => { disposed = true; clearTimeout(timer); cancelPending(); resizeObserver?.disconnect(); currentPreview?.dispose(); });
    }
    const updateHeaders = event => {
      if (/^(noticeTitle|(?:mobile|pc)(?:VersionName|UpdateForce|DownloadUrl))$/.test(event.target.name || "")) refreshers.forEach(refresh => refresh());
    };
    form.addEventListener("input", updateHeaders);
    disposeEditors = () => { disposers.forEach(dispose => dispose()); bitmapCache.dispose(); form.removeEventListener("input", updateHeaders); document.querySelector(".rte-insert-dialog")?.remove(); disposeEditors = () => {}; };
  }

  window.FireflyRichText = Object.freeze({ editorHtml, mountEditors, dispose: () => disposeEditors(), projection, renderProjection, preview, imageBox, parseColor, resourceUrl });
})();
