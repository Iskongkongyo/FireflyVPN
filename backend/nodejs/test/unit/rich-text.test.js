// @vitest-environment jsdom
import { afterEach, describe, expect, it, vi } from "vitest";
import "../../public/console/rich-text.js";

const rich = window.FireflyRichText;
const mobile = { platform: "mobile", kind: "notice", contentWidth: 272, fontScale: 1, density: 3 };
const pc = { platform: "pc", kind: "notice", contentWidth: 310, fontSize: 14 };
const textRuns = model => model.blocks.flatMap(block => block.runs || []);
const text = blocks => blocks.filter(block => block.kind !== "break").map(block => block.kind === "list"
  ? block.items.map(item => `${item.marker} ${text(item.blocks)}`).join("\n")
  : block.runs?.map(run => run.text || "").join("") || "").join("\n");
const render = (source, options = mobile) => rich.renderProjection(rich.projection(source, options));

afterEach(() => { rich.dispose(); document.body.replaceChildren(); vi.useRealTimers(); });

describe("client HTML projections", () => {
  it("uses compact Android paragraphs and preserves explicit trailing lines", () => {
    expect(text(rich.projection("<p>one</p><p>two</p>", mobile).blocks)).toBe("one\ntwo");
    expect(text(rich.projection("one<br><br/>two", mobile).blocks)).toBe("one\n\ntwo");
    expect(text(rich.projection("<p>one<br><br/></p>", mobile).blocks)).toBe("one\n\n");
    expect(text(rich.projection("one\r\ntwo\n", mobile).blocks)).toBe("one\ntwo\n");
  });

  it("does not decode entities or parse angle brackets in Android plain text", () => {
    expect(text(rich.projection("1 < 2 &amp; 3 > 2", mobile).blocks)).toBe("1 < 2 &amp; 3 > 2");
    expect(text(rich.projection("<p>one  \n two&nbsp;three</p>", mobile).blocks)).toBe("one two\u00a0three");
  });

  it("collapses PC br repetitions and empty blocks", () => {
    expect(text(rich.projection("one<br><br>two<p></p><p>three</p>", pc).blocks)).toBe("one\ntwo\nthree");
  });

  it("keeps PC pre whitespace while mobile unwraps unsupported code layouts", () => {
    expect(text(rich.projection("<pre>  a\n  b</pre>", pc).blocks)).toBe("  a\n  b");
    expect(text(rich.projection("<pre>  a\n  b</pre>", mobile).blocks)).toBe("a b");
  });

  it("applies each platform's different visibility rules", () => {
    const source = '<p hidden>hidden</p><p style="display:none">none</p><p style="visibility:hidden">invisible</p><p>visible</p>';
    expect(text(rich.projection(source, mobile).blocks)).toBe("visible");
    expect(text(rich.projection(source, pc).blocks)).toBe("hidden\nnone\ninvisible\nvisible");
    expect(text(rich.projection('<ul><li style="visibility:hidden">kept</li><li hidden>omitted</li></ul>', mobile).blocks)).toBe("• kept");
  });

  it("never attaches executable markup, event handlers, or unsupported browser layouts", () => {
    const source = '<script>alert(1)</script><style>body{display:none}</style><iframe src="https://example.com/">hidden</iframe><table><tr><td>readable</td></tr></table><input value="x"><svg onload="alert(1)"><text>vector text</text></svg><a href="javascript:alert(1)" onclick="alert(2)">safe text</a>';
    for (const options of [pc, mobile]) {
      const output = render(source, options);
      expect(output.querySelector("script,style,iframe,table,input,svg,[onclick],[onload]")).toBeNull();
      expect(output.textContent).not.toContain("alert(");
      expect(output.textContent).toContain("readable");
      expect(output.querySelector('[href^="javascript:"]')).toBeNull();
    }
  });

  it.each([
    [mobile, "h1", 22.5], [mobile, "h6", 15], [pc, "h1", 22], [pc, "h6", 16],
  ])("projects heading sizes for %j %s", (options, heading, expected) => {
    const style = textRuns(rich.projection(`<${heading}>heading</${heading}>`, options))[0].style;
    expect(style.size).toBeCloseTo(expected); expect(style.weight).toBe(700);
  });

  it.each([
    [mobile, "999px", 28], [mobile, "1px", 10], [mobile, "2rem", 28],
    [{ ...mobile, kind: "update" }, "1.5rem", 21], [mobile, "12pt", 16],
    [pc, "999px", 32], [pc, "0", 10], [{ ...pc, fontSize: 20 }, "1.5rem", 21],
    [{ ...pc, fontSize: 20 }, "150%", 21],
  ])("converts and clamps %j %s", (options, size, expected) => {
    const run = textRuns(rich.projection(`<span style="font-size:${size}">text</span>`, options))[0];
    expect(run.style.size).toBeCloseTo(expected);
  });

  it("applies fontScale even to explicit Android px sizes", () => {
    expect(render('<span style="font-size:18px">scaled</span>', { ...mobile, fontScale: 1.5 }).querySelector("span").style.fontSize).toBe("27px");
  });

  it("respects Android important declarations and its font-family whitelist", () => {
    const run = textRuns(rich.projection('<span style="COLOR:red!important;color:blue;font-family:\'serif\', sans-serif">text</span>', mobile))[0];
    expect(run.style.color).toBe("#ff0000"); expect(run.style.family).toBe("serif");
    expect(textRuns(rich.projection('<span style="font-family:Arial,serif">text</span>', mobile))[0].style.family).toBeUndefined();
  });

  it("converts Android color names and AARRGGBB instead of browser RGBA hex", () => {
    expect(rich.parseColor("green", "mobile")).toBe("#00ff00");
    expect(rich.parseColor("gray", "mobile")).toBe("#888888");
    expect(rich.parseColor("#80ff0000", "mobile")).toBe(`rgba(255, 0, 0, ${128 / 255})`);
    expect(rich.parseColor("#80ff0000", "pc")).toBe(`rgba(255, 0, 0, ${128 / 255})`);
    expect(rich.parseColor("rgba(100%,0%,0%,50%)", "mobile")).toBe("rgba(255, 0, 0, 0.5)");
    expect(rich.parseColor("hsl(0,100%,50%)", "mobile")).toBeNull();
  });

  it("supports combined decorations and resets them on flat projected runs", () => {
    const runs = textRuns(rich.projection('<a href="/help"><s>both</s><span style="text-decoration:none">plain</span></a>', pc));
    expect(runs[0].style).toMatchObject({ underline: true, strike: true });
    expect(runs[1].style).toMatchObject({ underline: false, strike: false });
  });

  it("preserves explicit PC mark colors, but ignores arbitrary background CSS", () => {
    const runs = textRuns(rich.projection('<span style="color:red"><mark>marked</mark></span><span style="background-color:blue">normal</span>', pc));
    expect(runs[0].style).toMatchObject({ color: "red", background: "var(--mark-bg)" });
    expect(runs[1].style.background).toBeUndefined();
  });

  it("handles start/value/nesting, and Android reversed independently of PC", () => {
    const source = '<ol start="3" reversed><li>one<ul><li>inner</li></ul></li><li value="8">two</li><li>three</li></ol><p>end</p>';
    const a = rich.projection(source, mobile).blocks;
    const b = rich.projection(source, pc).blocks;
    expect(a[0].items.map(item => item.marker)).toEqual(["3.", "8.", "7."]);
    expect(b[0].items.map(item => item.marker)).toEqual(["3.", "8.", "9."]);
    expect(a[0].items[0].blocks.find(block => block.kind === "list").items[0].marker).toBe("•");
    expect(a.at(-1).context.depth).toBe(0);
    expect(rich.projection('<ol start="2147483647"><li>a</li><li>b</li></ol>', pc).blocks[0].items[1].marker).toBe("2147483648.");
  });

  it("uses inherited PC list marker styles before li text styling", () => {
    const item = rich.projection('<ol style="font-size:18px"><li style="font-size:28px">large</li></ol>', pc).blocks[0].items[0];
    expect(item.style.size).toBe(18); expect(item.blocks[0].runs[0].style.size).toBe(28);
  });

  it("keeps the PC quote marker on the first text paragraph", () => {
    const output = render("<blockquote><p>quoted text</p><p>next paragraph</p></blockquote>", pc);
    expect(output.children).toHaveLength(2);
    expect(output.children[0].textContent).toBe("❯ quoted text");
  });

  it("keeps linked images clickable without attaching source HTML", () => {
    const output = render('<a href="https://example.com/help"><img src="javascript:alert(1)" onerror="alert(2)" alt="image"></a>', pc);
    expect(output.querySelector(".rich-image-link").getAttribute("href")).toBe("https://example.com/help");
    expect(output.querySelector("[onerror]")).toBeNull();
  });

  it("resolves client-relative URLs and enforces platform-specific protocols", () => {
    const options = { ...pc, baseUrl: "https://api.example/" };
    expect(rich.resourceUrl("images/a.png", true, options)).toBe("https://api.example/images/a.png");
    expect(rich.resourceUrl("//cdn.example/a.png", true, options)).toBe("https://cdn.example/a.png");
    expect(rich.resourceUrl("/notes", false, { ...options, baseUrl: "" })).toBeNull();
    expect(rich.resourceUrl("http://example.com/a.png", true, options)).toBeNull();
    expect(rich.resourceUrl("http://example.com/a.png", true, mobile)).toBe("http://example.com/a.png");
    expect(rich.resourceUrl("tel:+123", false, options)).toBeNull();
    expect(rich.resourceUrl("tel:+123", false, mobile)).toBe("tel:+123");
    expect(rich.resourceUrl("data:image/svg+xml;base64,PHN2Zz4=", true, options)).toBeNull();
    expect(rich.resourceUrl("blob:https://example.com/id", true, options)).toBeNull();
  });

  it("shows link targets without navigating", () => {
    const action = vi.fn();
    const output = rich.renderProjection(rich.projection('<a href="/notes">notes</a>', { ...pc, baseUrl: "https://api.example/" }), undefined, action);
    const click = new MouseEvent("click", { bubbles: true, cancelable: true });
    output.querySelector("a").dispatchEvent(click);
    expect(click.defaultPrevented).toBe(true); expect(action).toHaveBeenCalledWith("链接目标：https://api.example/notes");
  });

  it("uses exact mobile dimensions with proportional clamping, and PC upper bounds", () => {
    const model = { width: 400, height: 200, maxWidth: null, contentWidth: 272 };
    expect(rich.imageBox(model, mobile, 100, 100)).toMatchObject({ width: 272, height: 136 });
    expect(rich.imageBox({ ...model, width: 240, height: 120, contentWidth: 310 }, pc, 100, 100)).toMatchObject({ width: 120, height: 120 });
    const mobileImage = rich.projection('<img width="80" style="width:auto" src="/a.png">', mobile).blocks[0].runs[0];
    expect(mobileImage.width).toBeNull();
    const pcImage = rich.projection('<img style="width:50%;height:50%" src="/a.png">', pc).blocks[0];
    expect(pcImage.width).toBe(150); expect(pcImage.height).toBeCloseTo(110);
  });
});

describe("dialog and editor behavior", () => {
  const options = { ...mobile, theme: "dark", fontFamily: "sans-serif", dialogWidth: 320, viewportWidth: 360, fontSize: 14, windowHeight: 800, scrim: .32, imageState: "failed" };
  const update = { kind: "update", version: "3.2", content: "", force: false, downloadUrl: "https://example.com/app" };
  const mountPreview = (settings, data) => {
    const result = rich.preview(settings, data); document.body.append(result.host);
    return result.host.shadowRoot;
  };

  it("keeps titles literal and distinguishes empty and whitespace-only Android changelogs", () => {
    const root = mountPreview(options, { kind: "notice", title: "<b>title</b>", content: "", force: false });
    expect(root.querySelector(".popup-title").textContent).toBe("<b>title</b>");
    expect(root.querySelector(".popup-title b")).toBeNull();
    expect(mountPreview(options, update).querySelector(".rich-viewport")).toBeNull();
    expect(mountPreview(options, { ...update, content: "   " }).querySelector(".rich-viewport")).not.toBeNull();
  });

  it("builds optional Android actions and only one forced update action", () => {
    expect([...mountPreview(options, update).querySelectorAll("button")].map(node => node.textContent)).toEqual(["忽略当前新版本更新内容", "稍后更新", "立即更新"]);
    const root = mountPreview(options, { ...update, force: true });
    expect([...root.querySelectorAll("button")].map(node => node.textContent)).toEqual(["立即更新"]);
    root.querySelector(".client-mask").click();
    expect(root.querySelector(".client-dialog").hidden).toBe(false);
  });

  it("builds PC notification and forced scopes with the correct body widths", () => {
    const optional = mountPreview({ ...options, platform: "pc" }, { ...update, content: "<p>text</p>" });
    expect(optional.querySelector(".notification-icon")).not.toBeNull();
    expect([...optional.querySelectorAll("button")].map(node => node.textContent)).toEqual(["关闭", "前往下载"]);
    const forced = mountPreview({ ...options, platform: "pc" }, { ...update, force: true, content: "<mark>important</mark>" });
    expect(forced.querySelector(".client-preview").dataset.mode).toBe("forced");
    expect(forced.querySelector(".forced-warning").textContent).toContain("此窗口不能关闭");
    expect(forced.querySelector(".notification-icon")).toBeNull();
  });

  it("wraps selected source, leaves HTML unchanged during preview, and excludes calibration controls from saving", () => {
    vi.useFakeTimers();
    const form = document.createElement("form");
    form.innerHTML = '<input name="noticeTitle" value="title">' + rich.editorHtml("noticeContent", "公告正文", "hello", "HTML");
    document.body.append(form); rich.mountEditors(form);
    const textarea = form.querySelector("textarea");
    textarea.setSelectionRange(0, 5); form.querySelector('[data-html-tool="strong"]').click();
    expect(textarea.value).toBe("<strong>hello</strong>");
    const before = textarea.value;
    form.querySelector('[data-editor-mode="split"]').click();
    form.querySelector('[data-client-platform="pc"]').click();
    form.querySelector('[data-editor-mode="edit"]').click();
    expect(textarea.value).toBe(before);
    const width = form.querySelector('[data-preview-option="dialogWidth"]');
    width.value = "9999";
    expect(width.form).toBeNull(); expect(form.checkValidity()).toBe(true);
    expect(new FormData(form).get("noticeContent")).toBe(before);
  });
});

describe("preview presentation readiness", () => {
  function editor() {
    const form = document.createElement("form");
    form.innerHTML = '<input name="noticeTitle" value="title">' + rich.editorHtml("noticeContent", "公告正文", "<p>body</p>", "HTML");
    document.body.append(form); rich.mountEditors(form);
    return form;
  }
  const settle = async () => { for (let i = 0; i < 6; i++) await Promise.resolve(); };
  const ready = async host => { host.shadowRoot.querySelector("link").dispatchEvent(new Event("load")); await settle(); };

  it("keeps a new scene hidden until its stylesheet is ready", async () => {
    const form = editor(); form.querySelector('[data-editor-mode="split"]').click();
    const host = form.querySelector(".client-preview-host");
    expect(host.dataset.previewState).toBe("pending");
    expect(host.style.visibility).toBe("hidden");
    expect(form.querySelector(".rte-preview-scroll").getAttribute("aria-busy")).toBe("true");
    await ready(host);
    expect(host.dataset.previewState).toBe("ready");
    expect(host.style.visibility).toBe("");
    expect(form.querySelector(".rte-preview-scroll").getAttribute("aria-busy")).toBe("false");
  });

  it("reuses an unchanged scene across edit and preview mode switches", async () => {
    const form = editor(); form.querySelector('[data-editor-mode="split"]').click();
    const host = form.querySelector(".client-preview-host"); await ready(host);
    for (const mode of ["preview", "edit", "split", "preview"]) form.querySelector(`[data-editor-mode="${mode}"]`).click();
    await settle();
    expect(form.querySelector(".client-preview-host")).toBe(host);
    expect(form.querySelectorAll(".client-preview-host")).toHaveLength(1);
    expect(host.dataset.previewState).toBe("ready");
  });

  it("retains the visible scene while a platform replacement prepares in place", async () => {
    const form = editor(); form.querySelector('[data-editor-mode="split"]').click();
    const first = form.querySelector(".client-preview-host"); await ready(first);
    form.querySelector('[data-client-platform="pc"]').click();
    const next = form.querySelector(".rte-preview-staging .client-preview-host");
    const parent = next.parentElement;
    expect(first.isConnected).toBe(true);
    expect(first.style.visibility).toBe("");
    expect(next.style.visibility).toBe("hidden");
    await ready(next);
    expect(first.isConnected).toBe(false);
    expect(form.querySelectorAll(".client-preview-host")).toHaveLength(1);
    expect(next.parentElement).toBe(parent);
    expect(parent.classList.contains("rte-preview-staging")).toBe(false);
    expect(next.shadowRoot.querySelector(".desktop-preview")).not.toBeNull();
  });

  it("discards late stylesheet completions from cancelled scenes", async () => {
    const form = editor(); form.querySelector('[data-editor-mode="split"]').click();
    const stale = form.querySelector(".client-preview-host");
    form.querySelector('[data-client-platform="pc"]').click();
    const current = form.querySelector(".client-preview-host");
    await ready(stale);
    expect(form.querySelector(".client-preview-host")).toBe(current);
    expect(current.dataset.previewState).toBe("pending");
    await ready(current);
    expect(current.dataset.previewState).toBe("ready");
    expect(current.shadowRoot.querySelector(".desktop-preview")).not.toBeNull();
  });

  it("keeps the previous scene after stylesheet failure and allows retry", async () => {
    const form = editor(); form.querySelector('[data-editor-mode="split"]').click();
    const first = form.querySelector(".client-preview-host"); await ready(first);
    form.querySelector('[data-client-platform="pc"]').click();
    const failed = form.querySelector(".rte-preview-staging .client-preview-host");
    failed.shadowRoot.querySelector("link").dispatchEvent(new Event("error")); await settle();
    expect(form.querySelector(".client-preview-host")).toBe(first);
    expect(form.querySelector("[data-preview-feedback]").textContent).toContain("加载失败");
    form.querySelector("[data-preview-show]").click();
    const retry = form.querySelector(".rte-preview-staging .client-preview-host");
    await ready(retry);
    expect(form.querySelector(".client-preview-host")).toBe(retry);
    expect(retry.dataset.previewState).toBe("ready");
  });

  it("waits for font measurements before presenting a styled scene", async () => {
    const originalFonts = Object.getOwnPropertyDescriptor(document, "fonts");
    let finishFonts;
    Object.defineProperty(document, "fonts", { configurable: true, value: { status: "loading", ready: new Promise(resolve => { finishFonts = resolve; }) } });
    try {
      const form = editor(); form.querySelector('[data-editor-mode="split"]').click();
      const host = form.querySelector(".client-preview-host"); await ready(host);
      expect(host.dataset.previewState).toBe("pending"); expect(host.style.visibility).toBe("hidden");
      finishFonts(); await settle();
      expect(host.dataset.previewState).toBe("ready"); expect(host.style.visibility).toBe("");
    } finally {
      if (originalFonts) Object.defineProperty(document, "fonts", originalFonts);
      else delete document.fonts;
    }
  });
});
