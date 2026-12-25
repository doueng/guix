// Enough of <metal_stdlib> for a C++ compiler to type-check TermShaders.metal. Never shipped.
#define constant const
#define device
#define vertex
#define fragment

using ushort = unsigned short;
using uint = unsigned int;

struct float2 {
    float x, y;
    float2(float a, float b) : x(a), y(b) {}
    float2() {}
};
struct uint2 {
    uint x, y;
    explicit uint2(float2 v) : x(v.x), y(v.y) {}
};
struct float3 {
    union { float x, r; };
    union { float y, g; };
    union { float z, b; };
    float3(float a, float c, float d) : x(a), y(c), z(d) {}
    explicit float3(float a) : float3(a, a, a) {}
    float3() {}
};
struct bool3 { bool x, y, z; };
struct float4 {
    union { float x, r; };
    union { float y, g; };
    union { float z, b; };
    union { float w, a; };
    float4(float p, float q, float s, float t) : x(p), y(q), z(s), w(t) {}
    float4(float3 v, float t) : float4(v.x, v.y, v.z, t) {}
    float4() {}
};

#define SHIM_OP(op) \
    inline float2 operator op(float2 p, float2 q) { return {p.x op q.x, p.y op q.y}; } \
    inline float3 operator op(float3 p, float3 q) { return {p.x op q.x, p.y op q.y, p.z op q.z}; } \
    inline float3 operator op(float3 p, float q) { return p op float3(q); } \
    inline float3 operator op(float p, float3 q) { return float3(p) op q; }
SHIM_OP(+)
SHIM_OP(-)
SHIM_OP(*)
SHIM_OP(/)

bool3 operator<=(float3, float);
float3 select(float3, float3, bool3);
float3 pow(float3, float);
float3 mix(float3, float3, float);
float dot(float3, float3);
float max3(float, float, float);
float min3(float, float, float);
float abs(float);
float2 floor(float2);

enum class access { read };
template <typename T, access A>
struct texture2d {
    float4 read(uint2) const;
};
