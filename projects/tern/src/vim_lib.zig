//! Pure-Zig Vim engine library exported from Tern for reuse by monorepo apps (e.g. oilfm).
pub const keys = @import("keys.zig");
pub const Key = keys.Key;
pub const editor = @import("editor.zig");
pub const Editor = editor.Editor;
pub const Buffer = @import("core/buffer.zig").Buffer;
pub const text = @import("core/text.zig");
pub const engine = @import("vim/engine.zig");
pub const Vim = engine.Vim;
pub const Mode = engine.Mode;
pub const ex = @import("vim/ex.zig");
pub const motion = @import("vim/motion.zig");
pub const search = @import("vim/search.zig");
