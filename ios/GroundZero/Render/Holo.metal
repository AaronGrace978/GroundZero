#include <metal_stdlib>
using namespace metal;

// Metal port of android/.../render/Shaders.kt. Same vertex layout (11 floats) and the same
// four ingredients: barycentric wireframe glow, Fresnel rim, radial fade, scan/pulse animation.

struct HoloVertex {
    float3 pos  [[attribute(0)]];
    float3 nrm  [[attribute(1)]];
    float3 bary [[attribute(2)]];
    float2 attr [[attribute(3)]];
};

struct Frame {
    float4x4 viewProj;
    float4 camPos;      // xyz
    float4 anchor;      // xyz
    float4 color;       // rgb
    float4 accent;      // rgb
    float4 sunDir;      // xyz, world space (CITY mode)
    float radius;
    float time;
    float intensity;
    float daylight;     // 0 night .. 1 day (CITY mode)
};

struct Draw {
    float4x4 model;
    float4x4 normalMat;  // rotation only
    int layer;           // 0 building, 1 road, 2 area, 3 pin/marker
    float selected;
    float fill;
    float clip;
    float scale;         // floor m per map m (path)
    float total;         // route length (path)
    float pad0;
    float pad1;
};

struct VOut {
    float4 position [[position]];
    float3 world;
    float3 nrm;
    float3 bary;
    float2 attr;
    float3 local;
};

vertex VOut holo_vertex(HoloVertex in [[stage_in]],
                        constant Frame& f [[buffer(1)]],
                        constant Draw& d [[buffer(2)]]) {
    VOut o;
    float4 w = d.model * float4(in.pos, 1.0);
    o.world = w.xyz;
    o.nrm = normalize((d.normalMat * float4(in.nrm, 0.0)).xyz);
    o.bary = in.bary;
    o.attr = in.attr;
    o.local = in.pos;
    o.position = f.viewProj * w;
    return o;
}

static float edgeMask(float3 b, float widthPx) {
    float3 d = max(fwidth(b), float3(1e-5));
    float3 a = smoothstep(float3(0.0), d * widthPx, b);
    return 1.0 - min(min(a.x, a.y), a.z);
}

static float radialOf(float3 world, constant Frame& f) { return length(world.xz - f.anchor.xz) / f.radius; }
static float radialFade(float r) { return 1.0 - smoothstep(0.80, 1.0, r); }
static float pulse(float r, float t) {
    float p = fract(t * 0.22) * 1.15;
    float x = (r - p) * 22.0;
    return exp(-x * x) * (1.0 - p * 0.6);
}
static float scan(float3 w, float t) { return 0.82 + 0.18 * sin(w.y * 520.0 - t * 5.0); }
static float flicker(float3 w, float t) { return 0.95 + 0.05 * sin(t * 41.0 + w.x * 30.0 + w.z * 17.0); }

fragment float4 holo_fragment(VOut in [[stage_in]],
                              constant Frame& f [[buffer(1)]],
                              constant Draw& d [[buffer(2)]]) {
    float r = radialOf(in.world, f);
    if (d.clip > 0.5 && r > 1.0) discard_fragment();
    float fade = d.clip > 0.5 ? radialFade(r) : 1.0;

    float3 N = normalize(in.nrm);
    float3 V = normalize(f.camPos.xyz - in.world);
    float fres = pow(1.0 - abs(dot(N, V)), 2.4);
    float core = edgeMask(in.bary, 1.1);
    float halo = edgeMask(in.bary, 4.5);
    float3 col = f.color.rgb;
    float fill = d.fill;
    float lineGain = 1.0;

    if (d.layer == 0) {
        float h = in.attr.y;
        bool sel = abs(in.attr.x - d.selected) < 0.5;
        if (sel) { col = f.accent.rgb; lineGain = 1.6; fill *= 2.2; }
        fill *= mix(0.25, 1.0, h * h);
        lineGain *= mix(0.55, 1.0, h);
    } else if (d.layer == 1) {
        col = mix(f.color.rgb, f.accent.rgb, 0.6);
        lineGain = in.attr.y * 0.7;
        fill *= in.attr.y * 0.6;
        fres = 0.0;
    } else if (d.layer == 2) {
        bool water = in.attr.y < 0.5;
        col = water ? mix(f.accent.rgb, float3(0.15, 0.45, 1.0), 0.5) : mix(f.color.rgb, float3(0.4, 1.0, 0.6), 0.35);
        float hatch = step(0.55, fract((in.world.x + in.world.z) * 90.0));
        fill *= water ? 0.9 : hatch * 1.2;
        lineGain = 0.6;
        fres = 0.0;
    } else {
        col = f.accent.rgb;
        if (in.attr.x > 1.5) { fill = 0.9; lineGain = 1.0; }
        else if (in.attr.x > 0.5) { fill = (1.0 - in.attr.y) * 0.9 + 0.1; lineGain = 0.0; fres = 0.5; }
        else { fill = 0.35; lineGain = 1.4; }
    }

    float glow = core * 1.1 + halo * 0.22;
    float body = fill * (0.18 + fres * 1.1);
    float a = (glow * lineGain + body) * fade * scan(in.world, f.time) * flicker(in.world, f.time) * f.intensity;
    float3 rgb = col * a + col * pulse(r, f.time) * 0.6 * fade * (d.layer == 3 ? 0.0 : 1.0);
    rgb += float3(1.0) * core * lineGain * 0.25 * fade * f.intensity;
    return float4(rgb, 1.0);
}

fragment float4 path_fragment(VOut in [[stage_in]],
                              constant Frame& f [[buffer(1)]],
                              constant Draw& d [[buffer(2)]]) {
    float r = radialOf(in.world, f);
    if (r > 1.0) discard_fragment();
    float fade = radialFade(r);
    float side = abs(in.attr.y);
    float floorAlong = in.attr.x * d.scale;
    float chev = fract(floorAlong * 28.0 - side * 0.35 - f.time * 1.6);
    float chevMask = smoothstep(0.0, 0.08, chev) * (1.0 - smoothstep(0.32, 0.42, chev));
    float coreLine = 1.0 - smoothstep(0.0, 0.55, side);
    float rim = smoothstep(0.75, 1.0, side) * 0.8;
    float done = smoothstep(0.0, 0.02, in.attr.x / max(d.total, 1.0));
    float a = (coreLine * 0.55 + chevMask * 0.9 + rim) * fade * done * f.intensity;
    float3 rgb = f.accent.rgb * a + float3(1.0) * coreLine * chevMask * 0.25 * fade;
    return float4(rgb, 1.0);
}


// ---------------------------------------------------------------- CITY mode (opaque, sun-lit)

static float hash12(float2 p) {
    float3 p3 = fract(float3(p.x, p.y, p.x) * 0.1031);
    p3 += dot(p3, p3.yzx + 33.33);
    return fract((p3.x + p3.y) * p3.z);
}

static float bayer4(float2 p) {
    const float m[16] = { 0, 8, 2, 10, 12, 4, 14, 6, 3, 11, 1, 9, 15, 7, 13, 5 };
    int2 i = int2(fmod(p, 4.0));
    return (m[i.x + i.y * 4] + 0.5) / 16.0;
}

// d.layer: 0 buildings, 1 roads, 2 areas, 4 trees
fragment float4 city_fragment(VOut in [[stage_in]],
                              constant Frame& f [[buffer(1)]],
                              constant Draw& d [[buffer(2)]]) {
    float r = radialOf(in.world, f);
    if (r > 1.0) discard_fragment();
    float fade = radialFade(r);
    if (fade < bayer4(in.position.xy)) discard_fragment();

    float3 N = normalize(in.nrm);
    float day = f.daylight;
    float3 sunDir = normalize(f.sunDir.xyz);
    float3 sunCol = mix(float3(1.0, 0.55, 0.32), float3(1.0, 0.96, 0.90), smoothstep(0.0, 0.7, day));
    float3 amb = mix(float3(0.05, 0.07, 0.14), float3(0.42, 0.48, 0.58), day);
    float ndl = max(dot(N, sunDir), 0.0) * smoothstep(-0.05, 0.08, sunDir.y);
    float hemi = 0.55 + 0.45 * N.y;
    float3 base = float3(0.6);
    float3 emis = float3(0.0);
    float spec = 0.0;

    if (d.layer == 0) {
        float fid = in.attr.x;
        base = mix(float3(0.70, 0.66, 0.60), float3(0.55, 0.60, 0.66), hash12(float2(fid, 7.0)));
        if (abs(N.y) < 0.5) {
            float2 t2 = normalize(float2(-N.z, N.x));
            float u = dot(in.local.xz, t2);
            float v = in.local.y;
            float2 cell = float2(u / 3.0, v / 3.3);
            float2 fr = fract(cell);
            float2 id = floor(cell);
            float win = step(0.2, fr.x) * step(fr.x, 0.8) * step(0.22, fr.y) * step(fr.y, 0.78) * step(3.0, v);
            float3 glass = mix(float3(0.10, 0.13, 0.18), float3(0.35, 0.45, 0.58), day);
            base = mix(base, glass, win * 0.9);
            float lit = step(0.52, hash12(id + float2(fid * 1.7, fid)));
            emis += float3(1.0, 0.78, 0.46) * win * lit * (1.0 - day) * 1.3;
            spec = win * day * 0.25;
            base *= mix(0.55, 1.0, smoothstep(0.0, 4.0, v));
        } else {
            base = float3(0.40, 0.41, 0.43) + 0.05 * hash12(floor(in.local.xz * 0.5));
        }
        if (abs(fid - d.selected) < 0.5) {
            base = mix(base, f.accent.rgb, 0.45);
            emis += f.accent.rgb * 0.35;
        }
    } else if (d.layer == 1) {
        float mb = min(in.bary.x, min(in.bary.y, in.bary.z));
        float edge = 1.0 - smoothstep(0.0, 1.0, mb / max(fwidth(mb), 1e-5));
        base = mix(float3(0.12, 0.13, 0.15), float3(0.20, 0.21, 0.23), in.attr.y);
        base += float3(0.75, 0.72, 0.6) * edge * 0.5;
        emis += float3(1.0, 0.72, 0.38) * 0.10 * (1.0 - day) * in.attr.y;
        N = float3(0.0, 1.0, 0.0);
    } else if (d.layer == 2) {
        if (in.attr.y < 0.5) {
            float wave = sin(in.world.x * 140.0 + f.time * 1.3) * sin(in.world.z * 120.0 - f.time * 1.1);
            base = float3(0.07, 0.22, 0.38) + 0.04 * wave;
            spec = 0.5 * day;
        } else {
            base = float3(0.20, 0.40, 0.17) * (0.85 + 0.3 * hash12(floor(in.world.xz * 400.0)));
        }
    } else {
        float n = hash12(floor(in.world.xz * 900.0));
        base = in.attr.y < 0.5 ? float3(0.32, 0.22, 0.14) : float3(0.14, 0.36, 0.14) * (0.8 + 0.4 * n);
    }

    float3 V = normalize(f.camPos.xyz - in.world);
    float3 H = normalize(V + sunDir);
    float s = pow(max(dot(N, H), 0.0), 40.0) * spec * ndl;
    float3 col = base * (amb * hemi + sunCol * ndl * 0.95) + emis + sunCol * s;
    col += f.color.rgb * smoothstep(0.88, 1.0, r) * 0.8;
    col += f.color.rgb * pulse(r, f.time) * 0.25;
    return float4(col, 1.0);
}

// ---------------------------------------------------------------- ground disc / reticle

struct DiscDraw {
    float4x4 model;   // anchor * yaw
    float2 center;    // map metres at disc centre
    float discRadius;
    float scale;
    float grid;
    int mode;         // 0 map, 1 reticle, 2 city ground
    float pad0;
    float pad1;
};

struct DiscOut {
    float4 position [[position]];
    float2 local;
    float3 world;
};

vertex DiscOut disc_vertex(uint vid [[vertex_id]],
                           constant Frame& f [[buffer(1)]],
                           constant DiscDraw& d [[buffer(2)]]) {
    float2 xy[4] = { float2(-1, -1), float2(1, -1), float2(-1, 1), float2(1, 1) };
    float2 a = xy[vid];
    float3 p = float3(a.x * d.discRadius, 0.0, -a.y * d.discRadius);
    float4 w = d.model * float4(p, 1.0);
    DiscOut o;
    o.world = w.xyz;
    o.local = a * d.discRadius;
    o.position = f.viewProj * w;
    return o;
}

static float lineAA(float x, float w) {
    float d = max(fwidth(x), 1e-5);
    return 1.0 - smoothstep(0.0, d * w, abs(x));
}

fragment float4 disc_fragment(DiscOut in [[stage_in]],
                              constant Frame& f [[buffer(1)]],
                              constant DiscDraw& d [[buffer(2)]]) {
    float r = length(in.local) / d.discRadius;
    if (r > 1.0) discard_fragment();
    float deg = atan2(in.local.x, in.local.y) * 57.29578;
    float3 col = f.color.rgb;

    if (d.mode == 1) {
        float ring = lineAA(r - 0.92, 2.0) + lineAA(r - 0.55, 1.2) * 0.6;
        float spin = fract((deg + f.time * 90.0) / 45.0);
        float ticks = step(0.86, r) * step(spin, 0.18);
        float centerDot = 1.0 - smoothstep(0.06, 0.1, r);
        return float4(col * (ring + ticks * 0.8 + centerDot) * f.intensity, 1.0);
    }

    if (d.mode == 2) {
        float2 mp = in.local / d.scale + d.center;
        float2 gg = mp / d.grid;
        float2 gf2 = abs(fract(gg - 0.5) - 0.5) / max(fwidth(gg), float2(1e-5));
        float grid2 = 1.0 - min(min(gf2.x, gf2.y), 1.0);
        float bez = lineAA(r - 0.985, 2.5) + lineAA(r - 0.955, 1.0) * 0.5;
        float3 ground = float3(0.23, 0.24, 0.22) * (0.35 + 0.65 * f.daylight) + float3(0.03) * grid2;
        float edge = 1.0 - smoothstep(0.9, 1.0, r);
        return float4(ground + col * bez, max(edge * 0.94, clamp(bez, 0.0, 1.0)));
    }
    float2 mapPos = in.local / d.scale + d.center;
    float2 g = mapPos / d.grid;
    float2 gf = abs(fract(g - 0.5) - 0.5) / max(fwidth(g), float2(1e-5));
    float grid = 1.0 - min(min(gf.x, gf.y), 1.0);
    float rings = 0.0;
    for (int i = 1; i < 4; i++) rings += lineAA(r - float(i) * 0.25, 1.0);
    float bezel = lineAA(r - 0.985, 2.5) + lineAA(r - 0.955, 1.0) * 0.5;
    float t5 = abs(fract(deg / 5.0 + 0.5) - 0.5) * 5.0;
    float t45 = abs(fract(deg / 45.0 + 0.5) - 0.5) * 45.0;
    float tick = (1.0 - smoothstep(0.15, 0.35, t5)) * step(0.955, r) * 0.6
               + (1.0 - smoothstep(0.3, 0.6, t45)) * step(0.92, r);
    float north = step(abs(deg), 4.0 * (1.0 - (r - 0.9) / 0.08)) * step(0.9, r) * step(r, 0.98);
    float sweepAng = fmod(f.time * 45.0, 360.0) - 180.0;
    float diff = fmod(deg - sweepAng + 720.0, 360.0);
    float sweep = (1.0 - smoothstep(0.0, 50.0, diff)) * 0.18 * step(diff, 50.0);
    float fill = 0.035 + 0.05 * r * r;
    float fade = radialFade(r * 0.97);
    float a = (grid * 0.22 * fade + rings * 0.25 + bezel * 0.9 + tick * 0.8 + fill + sweep * fade
               + pulse(r, f.time) * 0.35) * f.intensity;
    return float4(col * a + f.accent.rgb * north * 1.4 * f.intensity, 1.0);
}
