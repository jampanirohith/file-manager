package com.personalserver.app.office

import java.security.MessageDigest
import java.util.Base64

/**
 * Real pages for word-processor documents.
 *
 * A DOCX / ODT file has no page boundaries of its own: where a page ends depends on the fonts, so every program works it out
 * when it lays the text out. The renderers therefore hand over one continuous flow per section, plus the page size, margins and
 * the header / footer of that section ([section]). This file holds the small, fixed script that then cuts the flow into
 * separate pages at line and row boundaries, repeats the header and footer on each page and fills in page numbers.
 *
 * Without script the same markup is simply one tall sheet per section (what older versions showed), so a WebView that cannot run
 * the script still shows the whole document.
 *
 * Safety: the script is written here, never taken from a document. The page's Content-Security-Policy allows exactly this one
 * script by its SHA-256 hash ([cspSource]), so no script, event handler or `javascript:` link that a document might smuggle in
 * can run, and the script touches only the document's own DOM (no network, no storage, no bridge to the app).
 */
internal object Pager {

    /** The page and margin sizes for one section, all in CSS px. */
    class Box(val w: Double, val h: Double, val top: Double, val right: Double, val bottom: Double, val left: Double, val headerAt: Double, val footerAt: Double)

    /** One section as markup: the sheet used when the script cannot run, and everything the script needs to cut it into pages. */
    fun section(box: Box, columns: Int, background: String?, fallbackStyle: String, titlePage: Boolean, headFirst: String?, headDefault: String?, footFirst: String?, footDefault: String?, firstIsShown: Boolean, flow: String): String {
        val sb = StringBuilder(flow.length + 512)
        sb.append("<section class=\"paper sec\" data-pg=\"")
            .append(Html.num(box.w)).append(',').append(Html.num(box.h)).append(',').append(Html.num(box.top)).append(',').append(Html.num(box.right)).append(',')
            .append(Html.num(box.bottom)).append(',').append(Html.num(box.left)).append(',').append(Html.num(box.headerAt)).append(',').append(Html.num(box.footerAt)).append('"')
        if (columns > 1) sb.append(" data-cols=\"").append(columns).append('"')
        if (titlePage) sb.append(" data-tp=\"1\"")
        if (background != null) sb.append(" data-bg=\"").append(Html.esc(background)).append('"')
        sb.append(" style=\"").append(fallbackStyle).append("\">")
        fun band(kind: String, first: String?, default: String?) {
            // Both variants travel with the section; the one that is not the sheet's own is hidden until the script copies it onto a page.
            if (first != null) sb.append("<div class=\"hf ").append(kind).append(if (firstIsShown) "" else " x").append("\" data-k=\"first\">").append(first).append("</div>")
            if (default != null) sb.append("<div class=\"hf ").append(kind).append(if (firstIsShown && first != null) " x" else "").append("\" data-k=\"def\">").append(default).append("</div>")
        }
        band("hh", headFirst, headDefault)
        sb.append("<div class=\"flow\">").append(flow).append("</div>")
        band("ff", footFirst, footDefault)
        sb.append("</section>")
        return sb.toString()
    }

    const val CSS = ".sec .hf.x{display:none}" +
        ".secpages{display:flex;flex-direction:column;align-items:center;width:100%}" +
        ".pg{flex:none;overflow:hidden;contain:strict;box-shadow:0 0 0 1px rgba(0,0,0,.18),0 2px 8px rgba(0,0,0,.35)}" +
        ".pg .pb{position:absolute;overflow:hidden}" +
        ".pg .pgb{position:absolute}" +
        ".pg .pgbrk,.pg .pgbrk-i{display:none}" +
        ".pg img{max-height:100%;object-fit:contain}"

    /** The one script. ASCII only, no `$` and no `</script`, so it can sit in an HTML page and in a Kotlin raw string untouched. */
    val SCRIPT: String = """
(function () {
  'use strict';
  var d = document;
  var root = d.querySelector('.doc');
  if (!root) return;
  var secs = Array.prototype.slice.call(root.querySelectorAll('section.sec'));
  if (!secs.length) return;
  var wrap = d.querySelector('.uvfit');
  if (wrap) wrap.style.zoom = '1';
  var pages = [];
  var T0 = Date.now(), BUDGET = 6000;

  function Chars(p) {
    var w = d.createTreeWalker(p, NodeFilter.SHOW_TEXT, null), n;
    this.nodes = []; this.starts = []; this.len = 0;
    while ((n = w.nextNode())) {
      if (!n.nodeValue.length) continue;
      this.nodes.push(n); this.starts.push(this.len); this.len += n.nodeValue.length;
    }
  }
  Chars.prototype.pos = function (i) {
    var lo = 0, hi = this.nodes.length - 1;
    while (lo < hi) { var m = (lo + hi + 1) >> 1; if (this.starts[m] <= i) lo = m; else hi = m - 1; }
    return { n: this.nodes[lo], o: i - this.starts[lo] };
  };
  Chars.prototype.rect = function (i) {
    var ps = this.pos(i), r = d.createRange();
    r.setStart(ps.n, ps.o); r.setEnd(ps.n, ps.o + 1);
    var rs = r.getClientRects();
    for (var k = 0; k < rs.length; k++) if (rs[k].height > 0) return rs[k];
    return null;
  };
  Chars.prototype.probe = function (i) {
    var k, j, r;
    for (k = 0; k < 16; k++) { j = i + k; if (j >= this.len) break; r = this.rect(j); if (r) return r; }
    for (k = 1; k < 16; k++) { j = i - k; if (j < 0) break; r = this.rect(j); if (r) return r; }
    return null;
  };
  /* The first character whose box satisfies pred (pred must be false for every earlier line and true from some point on). */
  Chars.prototype.first = function (pred) {
    var lo = 0, hi = this.len;
    while (lo < hi) {
      var m = (lo + hi) >> 1, r = this.probe(m);
      if (r && pred(r)) hi = m; else lo = m + 1;
    }
    return lo < this.len ? lo : -1;
  };
  function lineStart(ch, k) {
    var r = ch.probe(k);
    if (!r) return k;
    var thr = (r.top + r.bottom) / 2 - 0.45 * (r.bottom - r.top);
    var s = ch.first(function (q) { return (q.top + q.bottom) / 2 > thr; });
    return (s < 0 || s > k) ? k : s;
  }
  function lineHeightOf(p) {
    var cs = getComputedStyle(p), lh = parseFloat(cs.lineHeight);
    return lh > 0 ? lh : (parseFloat(cs.fontSize) || 14) * 1.2;
  }
  function hasContent(el) {
    return (el.textContent || '').replace(/[\s\u00a0]+/g, '').length > 0 || !!el.querySelector('img,table');
  }

  /* Cuts a paragraph that crosses the bottom edge between two lines. Returns the part for the next page, or null. */
  function splitPara(p, lim, pageIsEmpty) {
    var ch = new Chars(p);
    if (!ch.len) return null;
    var k = ch.first(function (r) { return r.bottom > lim + 0.6; });
    if (k <= 0) return null;
    var s = lineStart(ch, k);
    if (s <= 0) return null;
    var lh = lineHeightOf(p), box = p.getBoundingClientRect();
    if (!pageIsEmpty) {
      var r0 = ch.probe(s);
      if (r0 && box.bottom - r0.top < lh * 1.7) {
        var s2 = lineStart(ch, s - 1), r2 = ch.probe(s2);
        if (s2 > 0 && r2 && r2.top - box.top >= lh * 1.7) s = s2;
      }
      var rs = ch.probe(s);
      if (rs && rs.top - box.top < lh * 1.7 && box.height >= lh * 3.4) return null;
    }
    var ps = ch.pos(s), rg = d.createRange();
    rg.setStart(ps.n, ps.o); rg.setEnd(p, p.childNodes.length);
    var oldMb = p.style.marginBottom;
    var frag = rg.extractContents();
    var tail = p.cloneNode(false);
    tail.appendChild(frag);
    tail.style.textIndent = '0';
    tail.style.marginTop = '0';
    p.style.marginBottom = '0';
    if (p.getBoundingClientRect().bottom > lim + 0.6) {
      while (tail.firstChild) p.appendChild(tail.firstChild);
      p.style.marginBottom = oldMb;
      return null;
    }
    return tail;
  }

  /* Cuts a table between two rows (never through a row span). Returns the table for the next page, or null. */
  function splitTable(t, lim) {
    var rows = t.rows;
    if (rows.length < 2) return null;
    var cut = -1, i;
    for (i = 0; i < rows.length; i++) { if (rows[i].getBoundingClientRect().bottom > lim + 0.6) { cut = i; break; } }
    if (cut < 1) return null;
    var reach = 0, safe = [], c, cells;
    for (i = 0; i < rows.length; i++) {
      safe[i] = reach <= i;
      cells = rows[i].cells;
      for (c = 0; c < cells.length; c++) reach = Math.max(reach, i + cells[c].rowSpan);
    }
    var b = cut;
    while (b > 0 && !safe[b]) b--;
    if (b < 1) return null;
    var t2 = t.cloneNode(false), cg = t.querySelector('colgroup');
    if (cg) t2.appendChild(cg.cloneNode(true));
    var tb = d.createElement('tbody'), moving = [];
    t2.appendChild(tb);
    for (i = b; i < rows.length; i++) moving.push(rows[i]);
    for (i = 0; i < moving.length; i++) tb.appendChild(moving[i]);
    t2.style.marginTop = '0';
    return t2;
  }

  /* A hard page break inside a paragraph: what follows it starts the next page. Returns { tail, headEmpty } or null. */
  function splitAtBreak(p) {
    var br = p.querySelector('.pgbrk-i');
    if (!br) return null;
    var rg = d.createRange();
    rg.setStartAfter(br); rg.setEnd(p, p.childNodes.length);
    var frag = rg.extractContents();
    br.parentNode.removeChild(br);
    var tail = p.cloneNode(false);
    tail.appendChild(frag);
    var more = tail.querySelector('.pgbrk-i');
    if (!hasContent(tail) && !more) {
      tail = d.createElement('div'); tail.className = 'pgbrk';
    } else {
      tail.style.textIndent = '0'; tail.style.marginTop = '0';
    }
    tail.setAttribute('data-brk', '1');
    return { tail: tail, headEmpty: !hasContent(p) };
  }

  function paginate(sec) {
    var spec = (sec.getAttribute('data-pg') || '').split(',').map(Number), i;
    if (spec.length < 8 || Date.now() - T0 > BUDGET) return;
    for (i = 0; i < spec.length; i++) if (isNaN(spec[i])) return;
    if ((+sec.getAttribute('data-cols') || 1) > 1) return;
    var flow = sec.querySelector('.flow');
    if (!flow) return;
    var W = spec[0], H = spec[1], mt = spec[2], mr = spec[3], mb = spec[4], ml = spec[5], hd = spec[6], fd = spec[7];
    var bg = sec.getAttribute('data-bg');
    function band(cls, k) { return sec.querySelector('.hf.' + cls + '[data-k="' + k + '"]'); }
    var tp = sec.getAttribute('data-tp') === '1';
    var hFirst = band('hh', 'first'), hDef = band('hh', 'def');
    var fFirst = band('ff', 'first'), fDef = band('ff', 'def');

    var holder = d.createElement('div');
    holder.className = 'secpages';
    sec.parentNode.insertBefore(holder, sec);
    sec.style.display = 'none';
    sec.uvHolder = holder;

    var mine = [], pb = null, avail = 0, empty = true;

    function addBand(pg, src, cls, edge) {
      if (!src) return 0;
      var c = src.cloneNode(true);
      c.className = 'hf pgb ' + cls;
      c.removeAttribute('data-k');
      c.style.left = ml + 'px'; c.style.right = mr + 'px'; c.style[edge] = (edge === 'top' ? hd : fd) + 'px';
      pg.appendChild(c);
      return c.getBoundingClientRect().height;
    }
    function newPage() {
      var n = mine.length, pg = d.createElement('div');
      pg.className = 'paper pg';
      pg.style.width = W + 'px'; pg.style.height = H + 'px';
      if (bg) pg.style.background = bg;
      holder.appendChild(pg);
      var hh = addBand(pg, (n === 0 && tp) ? hFirst : hDef, 'hdr', 'top');
      var fh = addBand(pg, (n === 0 && tp) ? fFirst : fDef, 'ftr', 'bottom');
      var top = Math.max(mt, hh ? hd + hh : 0), bot = Math.max(mb, fh ? fd + fh : 0);
      if (top + bot > H * 0.7) { top = mt; bot = mb; }
      avail = Math.max(40, H - top - bot);
      pb = d.createElement('div');
      pb.className = 'pb';
      pb.style.left = ml + 'px'; pb.style.top = top + 'px'; pb.style.width = Math.max(40, W - ml - mr) + 'px'; pb.style.height = avail + 'px';
      pg.appendChild(pb);
      mine.push(pg); pages.push(pg);
      empty = true;
    }
    function limit() { return pb.getBoundingClientRect().top + avail; }
    function fits(el) { return el.getBoundingClientRect().bottom <= limit() + 0.6; }

    var queue = [], kids = Array.prototype.slice.call(flow.cloneNode(true).children), j;
    for (j = 0; j < kids.length; j++) {
      if (kids[j].className === 'notes') {
        var inner = Array.prototype.slice.call(kids[j].children);
        for (var q = 0; q < inner.length; q++) queue.push(inner[q]);
      } else queue.push(kids[j]);
    }

    newPage();
    var brk = false, guard = 0;
    while (queue.length && guard++ < 200000) {
      if (Date.now() - T0 > BUDGET) {
        /* a huge document: the rest stays one continuous sheet rather than keeping the reader waiting */
        var rest0 = d.createElement('div');
        rest0.className = 'paper pg';
        rest0.style.cssText = 'contain:none;width:' + W + 'px;height:auto;padding:' + mt + 'px ' + mr + 'px ' + mb + 'px ' + ml + 'px';
        if (bg) rest0.style.background = bg;
        holder.appendChild(rest0);
        while (queue.length) rest0.appendChild(queue.shift());
        mine.push(rest0); pages.push(rest0);
        empty = false;
        break;
      }
      var el = queue.shift();
      if (el.hasAttribute('data-brk')) { brk = true; el.removeAttribute('data-brk'); }
      if (el.className === 'pgbrk') { brk = true; continue; }
      if (brk) { if (!empty) newPage(); brk = false; }
      if (el.tagName === 'P') {
        var sp = splitAtBreak(el);
        if (sp) {
          queue.unshift(sp.tail);
          if (sp.headEmpty) continue;
        }
      }
      if (empty && mine.length > 1) el.style.marginTop = '0';
      pb.appendChild(el);
      if (fits(el)) { empty = false; continue; }
      var rest = null;
      if (el.tagName === 'P') rest = splitPara(el, limit(), empty);
      else if (el.tagName === 'TABLE') rest = splitTable(el, limit());
      if (rest) { empty = false; queue.unshift(rest); newPage(); continue; }
      if (!empty) { pb.removeChild(el); queue.unshift(el); newPage(); continue; }
      empty = false;
    }
    if (empty && mine.length > 1) { var lastPg = mine.pop(); lastPg.parentNode.removeChild(lastPg); pages.pop(); }
    sec.parentNode.removeChild(sec);
  }

  for (var s = 0; s < secs.length; s++) {
    try { paginate(secs[s]); }
    catch (e) {
      var h = secs[s].uvHolder;
      if (h && h.parentNode) {
        for (var x = 0; x < h.children.length; x++) { var i = pages.indexOf(h.children[x]); if (i >= 0) pages.splice(i, 1); }
        h.parentNode.removeChild(h);
      }
      secs[s].style.display = '';
    }
  }
  var total = pages.length;
  for (var n = 0; n < total; n++) {
    var f = pages[n].querySelectorAll('.pgn');
    for (var m = 0; m < f.length; m++) f[m].textContent = String(f[m].getAttribute('data-f') === 'n' ? total : n + 1);
  }
  if (wrap) wrap.style.zoom = '';
})();
""".trimIndent()

    /** `<script>` element holding [SCRIPT], exactly as hashed. */
    val TAG: String = "<script>$SCRIPT</script>"

    /** The CSP source that admits that one script and nothing else. */
    val cspSource: String by lazy {
        "'sha256-" + Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(SCRIPT.toByteArray(Charsets.UTF_8))) + "'"
    }

    /** True for a page that carries the script, so the WebView is given JavaScript for that page only. */
    fun wantsScript(html: String): Boolean = html.lastIndexOf(TAG) >= 0
}
