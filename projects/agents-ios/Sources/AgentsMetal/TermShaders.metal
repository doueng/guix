#include <metal_stdlib>
using namespace metal;

// The same 16 bytes as GpuCell in AgentsCore/TermLayout.swift.
struct GpuCell {
    ushort glyph;
    ushort attrs;
    uint fg;
    uint bg;
    ushort col;
    ushort row;
};

struct TermUniforms {
    float2 viewport;    // pixels
    float2 origin;      // pixels, moves with the scroll
    float2 cell;        // pixels, always whole
    float line;         // thickness of one drawn rule, in pixels
    ushort slotsPerRow; // atlas slots
};

constant ushort UNDERLINE = 1 << 2;
constant ushort CURSOR = 1 << 3;
constant ushort PREDICTED = 1 << 4;
constant ushort STRIKE = 1 << 5;
constant ushort LINK = 1 << 6;
constant ushort CUSTOM_BACKGROUND = 1 << 7;

constant float3 INK = float3(0.2000, 0.1882, 0.1804);
constant float3 MUTED = float3(0.4000, 0.3765, 0.3608);
constant float3 IVORY = float3(1.0000, 0.9804, 0.9608);
constant float3 WHEAT = float3(0.9490, 0.8745, 0.8078);
constant float3 CLARET = float3(0.6000, 0.0588, 0.2392);
constant float3 TEAL = float3(0.0510, 0.4627, 0.5020);
constant float MAX_INK_LUMINANCE = 0.14;

struct CellOut {
    float4 position [[position]];
    float2 inCell;
    float2 atlas [[flat]];
    float3 ink [[flat]];
    float3 surface [[flat]];
    ushort attrs [[flat]];
};

static float3 unpackColor(uint c) { return float3(c & 0xFF, (c >> 8) & 0xFF, (c >> 16) & 0xFF) / 255.0; }

static float3 toLinear(float3 c) {
    return select(pow((c + 0.055) / 1.055, 2.4), c / 12.92, c <= 0.04045);
}

static float3 toEncoded(float3 c) {
    return select(1.055 * pow(c, 1.0 / 2.4) - 0.055, c * 12.92, c <= 0.0031308);
}

// Paper.ink, step for step.
static float3 paperInk(float3 c) {
    float3 l = toLinear(c);
    float y = dot(l, float3(0.2126, 0.7152, 0.0722));
    float chroma = max3(c.r, c.g, c.b) - min3(c.r, c.g, c.b);
    if (chroma < 0.12) return y > 0.35 ? INK : MUTED;
    if (y <= MAX_INK_LUMINANCE) return c;
    return toEncoded(l * (MAX_INK_LUMINANCE * 0.985 / y));
}

// Paper.surface, step for step.
static float3 paperSurface(float3 c) {
    float top = max3(c.r, c.g, c.b);
    float chroma = top - min3(c.r, c.g, c.b);
    if (chroma < 0.12) return top > 0.12 && top < 0.9 ? WHEAT : IVORY;
    return IVORY - 0.16 * (1.0 - c / top);
}

vertex CellOut term_vertex(uint corner [[vertex_id]],
                           uint at [[instance_id]],
                           const device GpuCell *cells [[buffer(0)]],
                           constant TermUniforms &u [[buffer(1)]]) {
    GpuCell c = cells[at];
    float2 unit = float2(corner & 1, corner >> 1);
    float2 px = u.origin + (float2(c.col, c.row) + unit) * u.cell;

    CellOut out;
    out.position = float4(px.x / u.viewport.x * 2.0 - 1.0, 1.0 - px.y / u.viewport.y * 2.0, 0.0, 1.0);
    out.inCell = unit * u.cell;
    out.atlas = float2(c.glyph % u.slotsPerRow, c.glyph / u.slotsPerRow) * u.cell;
    out.attrs = c.attrs;
    float3 fg = unpackColor(c.fg), bg = unpackColor(c.bg);
    out.ink = paperInk(fg);
    out.surface = c.attrs & CUSTOM_BACKGROUND ? paperSurface(bg) : IVORY;
    if (c.attrs & LINK) out.ink = TEAL;
    if (c.attrs & CURSOR) {
        out.ink = IVORY;
        out.surface = CLARET;
    }
    return out;
}

fragment float4 term_fragment(CellOut in [[stage_in]],
                              constant TermUniforms &u [[buffer(1)]],
                              texture2d<float, access::read> atlas [[texture(0)]]) {
    float coverage = atlas.read(uint2(in.atlas + floor(in.inCell))).r;
    float fromBottom = u.cell.y - in.inCell.y;
    if ((in.attrs & (UNDERLINE | LINK)) && fromBottom > u.line && fromBottom <= u.line * 2.0) coverage = 1.0;
    if ((in.attrs & STRIKE) && abs(in.inCell.y - u.cell.y * 0.55) <= u.line * 0.5) coverage = 1.0;
    float3 color = mix(in.surface, in.ink, coverage);
    // A guess the laptop has not confirmed yet.
    if ((in.attrs & PREDICTED) && fromBottom <= 1.0) color = MUTED;
    return float4(color, 1.0);
}
