#version 300 es

// AMD FidelityFX Super Resolution 1 (FSR 1), RCAS, Copyright (c) 2021 Advanced Micro Devices, Inc.
// All rights reserved. MIT licence; licenses/NOTICE-FSR1.txt has the notice and the upstream revision,
// GPUOpen-Effects/FidelityFX-FSR@a21ffb8f6c13233ba336352bdff293894c706575 ffx-fsr/ffx_fsr1.h.
// This FP32 GLES port is Nightjar's, RamazanKara/nightjar@0659cd2e627e44c5861f287831456cf3ce2d71b9
// app/src/main/assets/shaders/rcas.frag (GPL-3.0), used for MediaCodec frames in Nova (#352).
//
// It sharpens EASU's output-size texture one pixel for one pixel. Changes from AMD's FsrRcasF, all
// Nightjar's: native highp arithmetic, edge loads clamped to the texture, and finite divisions on black
// and white plateaus. Nova reads the pixel from gl_FragCoord, since the texture is the output's size.
// sharpness is FsrRcasCon's con.x, 2^-stops.
precision highp float;
precision highp int;
uniform highp sampler2D source;
uniform float sharpness;
out vec4 colour;

vec3 FsrRcasLoadF(ivec2 p) {
    return texelFetch(source, clamp(p, ivec2(0), textureSize(source, 0) - 1), 0).rgb;
}

vec3 FsrRcasF(ivec2 p) {
    vec3 b = FsrRcasLoadF(p + ivec2(0, -1));
    vec3 d = FsrRcasLoadF(p + ivec2(-1, 0));
    vec3 e = FsrRcasLoadF(p);
    vec3 f = FsrRcasLoadF(p + ivec2(1, 0));
    vec3 h = FsrRcasLoadF(p + ivec2(0, 1));
    vec3 mn4 = min(min(b, d), min(f, h));
    vec3 mx4 = max(max(b, d), max(f, h));
    // Keep black/white plateaus finite on GLES implementations that propagate 0/0.
    vec3 hitMin = min(mn4, e) / max(4.0 * mx4, vec3(1.0e-8));
    vec3 hitMax = (1.0 - max(mx4, e)) / min(4.0 * mn4 - 4.0, vec3(-1.0e-8));
    vec3 lobes = max(-hitMin, hitMax);
    float lobe = max(-(0.25 - 1.0 / 16.0), min(max(max(lobes.r, lobes.g), lobes.b), 0.0)) * sharpness;
    return (lobe * (b + d + f + h) + e) / (4.0 * lobe + 1.0);
}

void main() {
    colour = vec4(FsrRcasF(ivec2(gl_FragCoord.xy)), 1.0);
}
