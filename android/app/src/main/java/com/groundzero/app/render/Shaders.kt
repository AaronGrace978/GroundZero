package com.groundzero.app.render

/**
 * GLSL ES 3.00 sources. The hologram look is built from four ingredients shared by all layers:
 *  1. Barycentric wireframe (fwidth-based, anti-aliased) with a soft halo => glowing edges.
 *  2. Fresnel rim term => faces glow at grazing angles, stay transparent face-on.
 *  3. Radial distance fade around the anchor => the map dissolves at the disc edge.
 *  4. Animated scanlines, flicker and a pulse ring => "live projection" feel.
 * Everything is drawn additively without depth writes, so it is order-independent.
 */
object Shaders {

    const val HOLO_VS = """#version 300 es
layout(location = 0) in vec3 a_pos;
layout(location = 1) in vec3 a_nrm;
layout(location = 2) in vec3 a_bary;
layout(location = 3) in vec2 a_attr;
uniform mat4 u_model;
uniform mat4 u_viewProj;
uniform mat3 u_normalMat;
out vec3 v_world;
out vec3 v_nrm;
out vec3 v_bary;
out vec2 v_attr;
out vec3 v_local;
void main() {
    vec4 w = u_model * vec4(a_pos, 1.0);
    v_world = w.xyz;
    v_local = a_pos;
    v_nrm = normalize(u_normalMat * a_nrm);
    v_bary = a_bary;
    v_attr = a_attr;
    gl_Position = u_viewProj * w;
}
"""

    /** Shared helpers prepended to fragment shaders. */
    private const val COMMON = """
uniform vec3 u_camPos;
uniform vec3 u_anchor;
uniform float u_radius;
uniform float u_time;
uniform vec3 u_color;
uniform vec3 u_accent;
uniform float u_intensity;

float edgeMask(vec3 b, float widthPx) {
    // Guard: hidden edges have constant b => fwidth 0 => undefined smoothstep.
    vec3 d = max(fwidth(b), vec3(1e-5));
    vec3 a = smoothstep(vec3(0.0), d * widthPx, b);
    return 1.0 - min(min(a.x, a.y), a.z);
}

// 0 at centre .. 1 at the disc edge (floor-plane distance).
float radial(vec3 world) {
    return length(world.xz - u_anchor.xz) / u_radius;
}

float radialFade(float r) {
    return 1.0 - smoothstep(0.80, 1.0, r);
}

float pulse(float r) {
    float p = fract(u_time * 0.22) * 1.15;
    float x = (r - p) * 22.0;
    return exp(-x * x) * (1.0 - p * 0.6);
}

float scan(vec3 world) {
    return 0.82 + 0.18 * sin(world.y * 520.0 - u_time * 5.0);
}

float flicker(vec3 world) {
    return 0.95 + 0.05 * sin(u_time * 41.0 + world.x * 30.0 + world.z * 17.0);
}
"""

    /**
     * u_layer: 0 buildings, 1 roads, 2 areas, 3 pin / markers.
     * Buildings: a_attr = (featureId, heightRatio). Roads: (featureId, weight).
     * Areas: (featureId, kind 0=water 1=park). Pin: (part, verticalRatio).
     */
    const val HOLO_FS = """#version 300 es
precision highp float;
in vec3 v_world;
in vec3 v_nrm;
in vec3 v_bary;
in vec2 v_attr;
uniform int u_layer;
uniform float u_selected;
uniform float u_fill;
uniform float u_clip; // 1 = apply radial clip
out vec4 o_color;
""" + COMMON + """
void main() {
    float r = radial(v_world);
    if (u_clip > 0.5 && r > 1.0) discard;
    float fade = u_clip > 0.5 ? radialFade(r) : 1.0;

    vec3 N = normalize(v_nrm);
    vec3 V = normalize(u_camPos - v_world);
    float fres = pow(1.0 - abs(dot(N, V)), 2.4);

    float core = edgeMask(v_bary, 1.1);
    float halo = edgeMask(v_bary, 4.5);
    vec3 col = u_color;
    float fill = u_fill;
    float lineGain = 1.0;

    if (u_layer == 0) {
        float h = v_attr.y;
        bool sel = abs(v_attr.x - u_selected) < 0.5;
        if (sel) { col = u_accent; lineGain = 1.6; fill *= 2.2; }
        fill *= mix(0.25, 1.0, h * h);
        lineGain *= mix(0.55, 1.0, h);
    } else if (u_layer == 1) {
        col = mix(u_color, u_accent, 0.6);
        lineGain = v_attr.y * 0.7;
        fill *= v_attr.y * 0.6;
        fres = 0.0;
    } else if (u_layer == 2) {
        bool water = v_attr.y < 0.5;
        col = water ? mix(u_accent, vec3(0.15, 0.45, 1.0), 0.5) : mix(u_color, vec3(0.4, 1.0, 0.6), 0.35);
        float hatch = step(0.55, fract((v_world.x + v_world.z) * 90.0));
        fill *= water ? 0.9 : hatch * 1.2;
        lineGain = 0.6;
        fres = 0.0;
    } else {
        // Pin: 0 diamond, 1 beam, 2 ground ring
        col = u_accent;
        if (v_attr.x > 1.5) { fill = 0.9; lineGain = 1.0; }
        else if (v_attr.x > 0.5) { fill = (1.0 - v_attr.y) * 0.9 + 0.1; lineGain = 0.0; fres = 0.5; }
        else { fill = 0.35; lineGain = 1.4; }
    }

    float glow = core * 1.1 + halo * 0.22;
    float body = fill * (0.18 + fres * 1.1);
    float a = (glow * lineGain + body) * fade * scan(v_world) * flicker(v_world) * u_intensity;
    vec3 rgb = col * a + col * pulse(r) * 0.6 * fade * (u_layer == 3 ? 0.0 : 1.0);
    // Hot white core on bright edges.
    rgb += vec3(1.0) * core * lineGain * 0.25 * fade * u_intensity;
    o_color = vec4(rgb, 1.0);
}
"""


    /**
     * CITY mode: an opaque, sun-lit miniature of the real city. Facades get a procedural window grid
     * (lit warm at night), roofs are concrete, parks grass, water animated; the disc edge is dithered
     * out so the diorama still dissolves into the floor. u_layer: 0 buildings, 1 roads, 2 areas, 4 trees.
     */
    const val CITY_FS = """#version 300 es
precision highp float;
in vec3 v_world;
in vec3 v_nrm;
in vec3 v_bary;
in vec2 v_attr;
in vec3 v_local;
uniform int u_layer;
uniform float u_selected;
uniform vec3 u_sunDir;    // world space, unit
uniform float u_daylight; // 0 night .. 1 day
out vec4 o_color;
""" + COMMON + """
float hash12(vec2 p) {
    vec3 p3 = fract(vec3(p.xyx) * 0.1031);
    p3 += dot(p3, p3.yzx + 33.33);
    return fract((p3.x + p3.y) * p3.z);
}
float bayer4(vec2 p) {
    ivec2 i = ivec2(mod(p, 4.0));
    int idx = i.x + i.y * 4;
    float m[16] = float[16](0.0, 8.0, 2.0, 10.0, 12.0, 4.0, 14.0, 6.0, 3.0, 11.0, 1.0, 9.0, 15.0, 7.0, 13.0, 5.0);
    return (m[idx] + 0.5) / 16.0;
}
void main() {
    float r = radial(v_world);
    if (r > 1.0) discard;
    float fade = radialFade(r);
    if (fade < bayer4(gl_FragCoord.xy)) discard;

    vec3 N = normalize(v_nrm);
    float day = u_daylight;
    vec3 sunCol = mix(vec3(1.0, 0.55, 0.32), vec3(1.0, 0.96, 0.90), smoothstep(0.0, 0.7, day));
    vec3 amb = mix(vec3(0.05, 0.07, 0.14), vec3(0.42, 0.48, 0.58), day);
    float ndl = max(dot(N, u_sunDir), 0.0) * smoothstep(-0.05, 0.08, u_sunDir.y);
    float hemi = 0.55 + 0.45 * N.y;
    vec3 base = vec3(0.6);
    vec3 emis = vec3(0.0);
    float spec = 0.0;

    if (u_layer == 0) {
        float fid = v_attr.x;
        float h = v_attr.y;
        vec3 tint = mix(vec3(0.70, 0.66, 0.60), vec3(0.55, 0.60, 0.66), hash12(vec2(fid, 7.0)));
        base = tint;
        if (abs(N.y) < 0.5) {
            vec2 t2 = normalize(vec2(-N.z, N.x));
            float u = dot(v_local.xz, t2);
            float v = v_local.y;
            vec2 cell = vec2(u / 3.0, v / 3.3);
            vec2 f = fract(cell);
            vec2 id = floor(cell);
            float win = step(0.2, f.x) * step(f.x, 0.8) * step(0.22, f.y) * step(f.y, 0.78) * step(3.0, v);
            vec3 glass = mix(vec3(0.10, 0.13, 0.18), vec3(0.35, 0.45, 0.58), day * (0.6 + 0.4 * N.y + 0.4));
            base = mix(base, glass, win * 0.9);
            float lit = step(0.52, hash12(id + vec2(fid * 1.7, fid)));
            emis += vec3(1.0, 0.78, 0.46) * win * lit * (1.0 - day) * 1.3;
            spec = win * day * 0.25;
            // Ground-level contact shadow.
            base *= mix(0.55, 1.0, smoothstep(0.0, 4.0, v));
        } else {
            base = vec3(0.40, 0.41, 0.43) + 0.05 * hash12(floor(v_local.xz * 0.5));
        }
        if (abs(fid - u_selected) < 0.5) {
            base = mix(base, u_accent, 0.45);
            emis += u_accent * 0.35;
        }
    } else if (u_layer == 1) {
        float edge = 1.0 - smoothstep(0.0, 1.0, min(v_bary.x, min(v_bary.y, v_bary.z)) / max(fwidth(min(v_bary.x, min(v_bary.y, v_bary.z))), 1e-5));
        base = mix(vec3(0.12, 0.13, 0.15), vec3(0.20, 0.21, 0.23), v_attr.y);
        base += vec3(0.75, 0.72, 0.6) * edge * 0.5;
        emis += vec3(1.0, 0.72, 0.38) * 0.10 * (1.0 - day) * v_attr.y;
        N = vec3(0.0, 1.0, 0.0);
    } else if (u_layer == 2) {
        if (v_attr.y < 0.5) {
            float wave = sin(v_world.x * 140.0 + u_time * 1.3) * sin(v_world.z * 120.0 - u_time * 1.1);
            base = vec3(0.07, 0.22, 0.38) + 0.04 * wave;
            spec = 0.5 * day;
        } else {
            float n = hash12(floor(v_world.xz * 400.0));
            base = vec3(0.20, 0.40, 0.17) * (0.85 + 0.3 * n);
        }
    } else {
        // Trees: trunk / foliage
        float n = hash12(floor(v_world.xz * 900.0));
        base = v_attr.y < 0.5 ? vec3(0.32, 0.22, 0.14) : vec3(0.14, 0.36, 0.14) * (0.8 + 0.4 * n);
    }

    vec3 V = normalize(u_camPos - v_world);
    vec3 H = normalize(V + u_sunDir);
    float s = pow(max(dot(N, H), 0.0), 40.0) * spec * ndl;
    vec3 col = base * (amb * hemi + sunCol * ndl * 0.95) + emis + sunCol * s;
    // Holographic rim where the diorama dissolves.
    col += u_color * smoothstep(0.88, 1.0, r) * 0.8;
    col += u_color * pulse(r) * 0.25;
    o_color = vec4(col, 1.0);
}
"""

    /** Route ribbon: a_attr = (distance along route in map metres, side -1..1). */
    const val PATH_FS = """#version 300 es
precision highp float;
in vec3 v_world;
in vec3 v_nrm;
in vec3 v_bary;
in vec2 v_attr;
uniform float u_scale;  // floor metres per map metre
uniform float u_total;  // total route length, map metres
out vec4 o_color;
""" + COMMON + """
void main() {
    float r = radial(v_world);
    if (r > 1.0) discard;
    float fade = radialFade(r);
    float side = abs(v_attr.y);
    float floorAlong = v_attr.x * u_scale;
    // Chevrons flowing towards the destination.
    float chev = fract(floorAlong * 28.0 - side * 0.35 - u_time * 1.6);
    float chevMask = smoothstep(0.0, 0.08, chev) * (1.0 - smoothstep(0.32, 0.42, chev));
    float coreLine = 1.0 - smoothstep(0.0, 0.55, side);
    float rim = smoothstep(0.75, 1.0, side) * 0.8;
    float done = smoothstep(0.0, 0.02, v_attr.x / max(u_total, 1.0));
    float a = (coreLine * 0.55 + chevMask * 0.9 + rim) * fade * done * u_intensity;
    vec3 rgb = u_accent * a + vec3(1.0) * coreLine * chevMask * 0.25 * fade;
    o_color = vec4(rgb, 1.0);
}
"""

    /**
     * Ground disc: a quad in the map-rotated anchor frame, procedurally shaded with grid,
     * range rings, compass bezel and radar sweep. Also used for the placement reticle.
     */
    const val DISC_VS = """#version 300 es
layout(location = 0) in vec2 a_xy; // -1..1
uniform mat4 u_model;     // anchor * yaw (no map scale)
uniform mat4 u_viewProj;
uniform float u_discRadius;
out vec2 v_local;          // floor metres in map-north frame (x east, y north)
out vec3 v_world;
void main() {
    vec3 p = vec3(a_xy.x * u_discRadius, 0.0, -a_xy.y * u_discRadius);
    vec4 w = u_model * vec4(p, 1.0);
    v_world = w.xyz;
    v_local = a_xy * u_discRadius;
    gl_Position = u_viewProj * w;
}
"""

    const val DISC_FS = """#version 300 es
precision highp float;
in vec2 v_local;
in vec3 v_world;
uniform float u_discRadius;
uniform float u_scale;    // floor metres per map metre
uniform vec2 u_center;    // map metres at disc centre (east, north)
uniform float u_grid;     // grid spacing, map metres
uniform int u_mode;       // 0 map disc, 1 placement reticle
out vec4 o_color;
""" + COMMON + """
float lineAA(float x, float w) {
    float d = max(fwidth(x), 1e-5);
    return 1.0 - smoothstep(0.0, d * w, abs(x));
}
void main() {
    float r = length(v_local) / u_discRadius;
    if (r > 1.0) discard;
    float ang = atan(v_local.x, v_local.y); // 0 = north, clockwise positive
    float deg = degrees(ang);
    vec3 col = u_color;

    if (u_mode == 1) {
        float ring = lineAA(r - 0.92, 2.0) + lineAA(r - 0.55, 1.2) * 0.6;
        float spin = fract((deg + u_time * 90.0) / 45.0);
        float ticks = step(0.86, r) * step(spin, 0.18);
        float centerDot = 1.0 - smoothstep(0.06, 0.1, r);
        float a = (ring + ticks * 0.8 + centerDot) * u_intensity;
        o_color = vec4(col * a, 1.0);
        return;
    }

    if (u_mode == 2) {
        // City mode ground: dusty concrete, faint grid, holographic bezel.
        vec2 mp = v_local / u_scale + u_center;
        vec2 gg = mp / u_grid;
        vec2 gf2 = abs(fract(gg - 0.5) - 0.5) / max(fwidth(gg), vec2(1e-5));
        float grid2 = 1.0 - min(min(gf2.x, gf2.y), 1.0);
        float bez = lineAA(r - 0.985, 2.5) + lineAA(r - 0.955, 1.0) * 0.5;
        vec3 ground = vec3(0.23, 0.24, 0.22) * (0.35 + 0.65 * u_intensity) + vec3(0.03) * grid2;
        float edge = 1.0 - smoothstep(0.9, 1.0, r);
        o_color = vec4(ground + col * bez, max(edge * 0.94, clamp(bez, 0.0, 1.0)));
        return;
    }
    vec2 mapPos = v_local / u_scale + u_center;
    vec2 g = mapPos / u_grid;
    vec2 gf = abs(fract(g - 0.5) - 0.5) / max(fwidth(g), vec2(1e-5));
    float grid = 1.0 - min(min(gf.x, gf.y), 1.0);
    float rings = 0.0;
    for (int i = 1; i < 4; i++) rings += lineAA(r - float(i) * 0.25, 1.0);
    float bezel = lineAA(r - 0.985, 2.5) + lineAA(r - 0.955, 1.0) * 0.5;
    // Compass ticks around the bezel.
    float t5 = abs(fract(deg / 5.0 + 0.5) - 0.5) * 5.0;
    float t45 = abs(fract(deg / 45.0 + 0.5) - 0.5) * 45.0;
    float tick = (1.0 - smoothstep(0.15, 0.35, t5)) * step(0.955, r) * 0.6
               + (1.0 - smoothstep(0.3, 0.6, t45)) * step(0.92, r);
    // North marker triangle.
    float north = step(abs(deg), 4.0 * (1.0 - (r - 0.9) / 0.08)) * step(0.9, r) * step(r, 0.98);
    // Radar sweep.
    float sweepAng = mod(u_time * 45.0, 360.0) - 180.0;
    float diff = mod(deg - sweepAng + 360.0, 360.0);
    float sweep = (1.0 - smoothstep(0.0, 50.0, diff)) * 0.18 * step(diff, 50.0);
    float fill = 0.035 + 0.05 * r * r;
    float fade = radialFade(r * 0.97);
    float a = (grid * 0.22 * fade + rings * 0.25 + bezel * 0.9 + tick * 0.8 + fill + sweep * fade
               + pulse(r) * 0.35) * u_intensity;
    vec3 rgb = col * a + u_accent * north * 1.4 * u_intensity;
    o_color = vec4(rgb, 1.0);
}
"""

    const val BG_VS = """#version 300 es
layout(location = 0) in vec2 a_pos;
layout(location = 1) in vec2 a_uv;
out vec2 v_uv;
void main() { v_uv = a_uv; gl_Position = vec4(a_pos, 0.0, 1.0); }
"""

    const val BG_FS = """#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision mediump float;
in vec2 v_uv;
uniform samplerExternalOES u_tex;
uniform float u_dim;
out vec4 o_color;
void main() {
    vec3 c = texture(u_tex, v_uv).rgb;
    // Slight cool grade + dim so the hologram pops.
    c = mix(c, vec3(dot(c, vec3(0.299, 0.587, 0.114))), 0.25) * u_dim;
    o_color = vec4(c, 1.0);
}
"""

    /** Preview-mode backdrop: dark vignette gradient. */
    const val VOID_FS = """#version 300 es
precision mediump float;
in vec2 v_uv;
out vec4 o_color;
void main() {
    float d = length(v_uv - vec2(0.5, 0.42));
    vec3 c = mix(vec3(0.05, 0.07, 0.10), vec3(0.0, 0.0, 0.01), smoothstep(0.0, 0.8, d));
    o_color = vec4(c, 1.0);
}
"""
}
