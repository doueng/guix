const std = @import("std");
const headless = @import("../headless.zig");
const Editor = @import("../editor.zig").Editor;
const engine = @import("../vim/engine.zig");
const lisp = @import("lisp.zig");
const gpa = std.heap.page_allocator;

fn check(contents: []const u8, ks: []const u8, want: []const u8) !void {
    const ed = try gpa.create(Editor);
    defer gpa.destroy(ed);
    ed.* = .{};
    try ed.init();
    ed.arrange();
    var v = engine.Vim{ .ed = ed };
    lisp.install(&v);
    try headless.runNamed(ed, &v, "t.clj", contents, ks);
    var out: std.ArrayList(u8) = .empty;
    defer out.deinit(gpa);
    try headless.json(ed, &v, &out);
    try std.testing.expectEqualStrings(want, out.items);
}

test "parinfer closes what you type" {
    try check("", "i(defn f [x<Esc>", "{\"lines\":[\"(defn f [x])\"],\"line\":1,\"col\":9,\"mode\":\"normal\"}");
    try check("(let [a 1])\nb\n", "jI  <Esc>", "{\"lines\":[\"(let [a 1]\",\"  b)\"],\"line\":2,\"col\":1,\"mode\":\"normal\"}");
    try check("(defn f []\n  (g x)\n  (h y))\n", "Gdd", "{\"lines\":[\"(defn f []\",\"  (g x))\"],\"line\":2,\"col\":2,\"mode\":\"normal\"}");
}

test "a new line takes the indent its parens give it" {
    try check("(defn add [a b]\n  (+ a b))\n", "jo(defn sq [x]<Esc>", "{\"lines\":[\"(defn add [a b]\",\"  (+ a b))\",\"(defn sq [x])\"],\"line\":3,\"col\":11,\"mode\":\"normal\"}");
    try check("", "i(defn f [x]<CR>x<Esc>", "{\"lines\":[\"(defn f [x]\",\"  x)\"],\"line\":2,\"col\":2,\"mode\":\"normal\"}");
    try check("(let [a 1]\n  a)\n", "o(inc a)<Esc>", "{\"lines\":[\"(let [a 1]\",\"  (inc a)\",\"  a)\"],\"line\":2,\"col\":8,\"mode\":\"normal\"}");
}

test "structural commands" {
    try check("(a b) c\n", "l:sexp-slurp-forward<CR>", "{\"lines\":[\"(a b c)\"],\"line\":1,\"col\":1,\"mode\":\"normal\"}");
    try check("(a b c)\n", "l:sexp-barf-forward<CR>", "{\"lines\":[\"(a b) c\"],\"line\":1,\"col\":1,\"mode\":\"normal\"}");
    try check("(f (g x) y)\n", "fx:sexp-raise<CR>", "{\"lines\":[\"(f x y)\"],\"line\":1,\"col\":3,\"mode\":\"normal\"}");
    try check("(f (g x) y)\n", "fg:sexp-splice<CR>", "{\"lines\":[\"(f g x y)\"],\"line\":1,\"col\":3,\"mode\":\"normal\"}");
    try check("(f a b)\n", "fa:sexp-drag-forward<CR>", "{\"lines\":[\"(f b a)\"],\"line\":1,\"col\":5,\"mode\":\"normal\"}");
    try check("(f a b)\n", "fa:sexp-wrap-round<CR>", "{\"lines\":[\"(f ( a) b)\"],\"line\":1,\"col\":4,\"mode\":\"normal\"}");
}

test "= indents Clojure" {
    try check("(defn f [x]\nx)\n", "=G", "{\"lines\":[\"(defn f [x]\",\"  x)\"],\"line\":1,\"col\":0,\"mode\":\"normal\"}");
    try check("(foo a\nb)\n", "=G", "{\"lines\":[\"(foo a\",\"     b)\"],\"line\":1,\"col\":0,\"mode\":\"normal\"}");
}
