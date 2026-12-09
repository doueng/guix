//! The pure modules bench/main.zig measures: the EDN reader, the config
//! compiler and the engine. Under src/ so their relative imports resolve.
pub const edn = @import("edn.zig");
pub const config = @import("config.zig");
pub const engine = @import("engine.zig");
