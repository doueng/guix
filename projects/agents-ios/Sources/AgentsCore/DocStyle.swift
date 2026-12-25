import Foundation

/// How a laptop explainer is set on the phone: the app's paper and type over the page's own rules.
public enum DocStyle {
    /// The page may use what it carries and nothing from a network.
    static let policy =
        "<meta http-equiv=\"Content-Security-Policy\" content=\"default-src 'none'; img-src data:; font-src data:; style-src 'unsafe-inline'; script-src 'unsafe-inline'\">"

    /// `html` with the policy as the first thing in its head. The doctype stays first, since a page
    /// without one is laid out by other rules.
    public static func sealed(_ html: String) -> String {
        for start in [#"<head(\s[^>]*)?>"#, #"<html(\s[^>]*)?>"#, #"<!doctype[^>]*>"#] {
            if let r = html.range(of: start, options: [.regularExpression, .caseInsensitive]) {
                return html.replacingCharacters(in: r.upperBound..<r.upperBound, with: policy)
            }
        }
        return "<!doctype html>" + policy + html
    }

    static let css = """
        :root{--bg:#fff1e5;--fg:#33302e;--mut:#66605c;--card:#fffaf5;--line:#ccc1b7;color-scheme:light}
        html{-webkit-text-size-adjust:100%}
        body{background:#fff1e5!important;color:#33302e!important;font:17.5px/1.5 ui-serif,'New York',Georgia,serif!important;margin:0}
        main,body>article{padding:8px 18px 40px!important;max-width:none!important}
        h1{font:400 29px/1.2 ui-serif,Georgia,serif!important;color:#000!important;letter-spacing:-.01em;border-bottom:1px solid #000;padding-bottom:16px}
        h2{font:600 21px/1.3 ui-serif,Georgia,serif!important;color:#000!important}
        h3{font:600 18px/1.3 ui-serif,Georgia,serif!important;color:#000!important}
        a{color:#0d7680!important}
        code,pre{font-family:'JetBrains Mono',ui-monospace,monospace!important;font-size:.84em!important;background:#f2dfce!important;overflow-wrap:anywhere}
        pre{white-space:pre-wrap;padding:12px!important;border-radius:8px}
        img,svg,video{max-width:100%;height:auto}
        table,th,td,svg text{font-variant-numeric:tabular-nums}
        .agents-source{display:flex;gap:10px;align-items:baseline;padding:4px 18px;font:12.5px 'JetBrains Mono',ui-monospace,monospace;color:#66605c}
        .agents-source b{color:#990f3d;border-left:3px solid #990f3d;background:#990f3d1f;padding:2px 6px}
        .agents-source span{overflow-wrap:anywhere;flex:1}
        .agents-halo{paint-order:stroke;stroke:#fff1e5;stroke-width:5px;stroke-linejoin:round}
        """

    /// Puts the style in, the line that says where the doc is from, and a paper halo on each chart
    /// label that a dashed reference line runs through, with the line moved below the label.
    public static func script(thread: String, source: String, day: String) -> String {
        let given: JSON = ["css": .string(css), "thread": .string(thread), "source": .string(source), "day": .string(day)]
        return "const given = " + String(decoding: given.bytes, as: UTF8.self) + ";\n" + body
    }

    private static let body = """
        (() => {
          const make = (tag, text) => { const e = document.createElement(tag); e.textContent = text; return e; };
          document.head.append(make('style', given.css));
          const line = make('div', '');
          line.className = 'agents-source';
          if (given.thread) line.append(make('b', given.thread));
          line.append(make('span', given.source), make('time', given.day));
          document.body.prepend(line);
          const meet = (a, b) => a.left < b.right && b.left < a.right && a.top < b.bottom && b.top < a.bottom;
          for (const svg of document.querySelectorAll('svg')) {
            const labels = [...svg.querySelectorAll('text')];
            for (const ref of svg.querySelectorAll('line[stroke-dasharray],path[stroke-dasharray]')) {
              const at = ref.getBoundingClientRect();
              const hit = labels.filter(t => meet(at, t.getBoundingClientRect()));
              hit.forEach(t => t.classList.add('agents-halo'));
              const first = hit.find(t => ref.compareDocumentPosition(t) & Node.DOCUMENT_POSITION_PRECEDING);
              if (first && first.parentNode === ref.parentNode) first.before(ref);
            }
          }
        })();
        """
}
