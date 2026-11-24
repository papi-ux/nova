#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require

// Copyright (c) 2025, Qualcomm Innovation Center, Inc. All rights reserved.
// SPDX-License-Identifier: BSD-3-Clause
//
// SGSR 1 (Snapdragon Game Super Resolution 1), a spatial single pass upscaler, for MediaCodec frames
// (#352), from SnapdragonGameStudios/snapdragon-gsr@d926f074bcb9d714e179f1ce0fcb9ee2eeb5074e
// sgsr/v1/include/glsl/sgsr1_shader_mobile.frag, BSD-3-Clause (see licenses/NOTICE-SGSR1-GLES.txt).
// The filter's arithmetic is Nova's own PyroWave port, app/src/main/jni/pyrowave-core/shaders/sgsr1.frag,
// statement for statement. Sampling the decoder's external texture follows Nightjar's GLES port,
// RamazanKara/nightjar@0659cd2e627e44c5861f287831456cf3ce2d71b9 app/src/main/assets/shaders/sgsr.frag
// (GPL-3.0).
//
// What differs from Nova's PyroWave shader, and why:
// - MediaCodec hands each frame over as an external texture that samples as RGB, already converted by
//   the GPU, so the base colour is that sample. Edges are still found on luma, computed from the RGB
//   with the stream's own Kr, Kg and Kb: one delta added to R, G and B moves that luma by the delta.
// - An external texture has no textureGather. Each gathered texel is loaded at its centre instead, in
//   the gather's component order, so the quad and the twelve tap ring are the same texels.
// - A coordinate is clamped half a texel inside the frame, CLAMP_TO_EDGE on the frame itself, before the
//   SurfaceTexture transform maps it into the decoder's buffer, so no tap reads the buffer's padding.
// - uv is GL's, row 0 at the bottom. The filter is the same either way up: its footprint is the ring
//   around the bilinear quad and its weights are squared distances.

precision highp float;

uniform highp samplerExternalOES source;
uniform mat4 textureTransform;
uniform vec4 viewportInfo;  // 1 / width, 1 / height, width, height of the frame
uniform float edgeSharpness;
uniform vec3 lumaWeights;   // Kr, Kg, Kb of the stream's matrix

in vec2 uv;
out vec4 colour;

vec3 load_colour(vec2 p) {
    p = clamp(p, 0.5 * viewportInfo.xy, vec2(1.0) - 0.5 * viewportInfo.xy);
    return texture(source, (textureTransform * vec4(p, 0.0, 1.0)).xy).rgb;
}

// The luma of texel (i, j), sampled at its centre.
float load_luma(vec2 texel) {
    return dot(load_colour((texel + 0.5) * viewportInfo.xy), lumaWeights);
}

float fast_lanczos2(float x) {
    float wA = x - 4.0;
    float wB = x * wA - wA;
    wA *= wA;
    return wB * wA;
}

vec2 weight_y(float dx, float dy, float c, float std_inv) {
    float x = ((dx * dx) + (dy * dy)) * 0.55 + clamp(abs(c) * std_inv, 0.0, 1.0);
    float w = fast_lanczos2(x);
    return vec2(w, w * c);
}

void main() {
    vec3 rgb = texture(source, (textureTransform * vec4(uv, 0.0, 1.0)).xy).rgb;
    float y = dot(rgb, lumaWeights);

    vec2 img_coord = uv * viewportInfo.zw + vec2(-0.5, 0.5);
    vec2 img_coord_pixel = floor(img_coord);
    vec2 pl = img_coord - img_coord_pixel;
    // textureGather(luma, img_coord_pixel / size): (i0, j1), (i1, j1), (i1, j0), (i0, j0).
    vec4 left = vec4(
        load_luma(img_coord_pixel + vec2(-1.0, 0.0)),
        load_luma(img_coord_pixel),
        load_luma(img_coord_pixel + vec2(0.0, -1.0)),
        load_luma(img_coord_pixel + vec2(-1.0, -1.0)));

    float edge_vote = abs(left.z - left.y) + abs(y - left.y) + abs(y - left.z);
    if (edge_vote > 8.0 / 255.0) {
        // The gather one texel right of the quad.
        vec4 right = vec4(
            load_luma(img_coord_pixel + vec2(1.0, 0.0)),
            load_luma(img_coord_pixel + vec2(2.0, 0.0)),
            load_luma(img_coord_pixel + vec2(2.0, -1.0)),
            load_luma(img_coord_pixel + vec2(1.0, -1.0)));
        // The .wz of the gather a row before the quad and the .yx of the gather a row after it.
        vec4 up_down = vec4(
            load_luma(img_coord_pixel + vec2(0.0, -2.0)),
            load_luma(img_coord_pixel + vec2(1.0, -2.0)),
            load_luma(img_coord_pixel + vec2(1.0, 1.0)),
            load_luma(img_coord_pixel + vec2(0.0, 1.0)));

        float mean = (left.y + left.z + right.x + right.w) * 0.25;
        left = left - vec4(mean);
        right = right - vec4(mean);
        up_down = up_down - vec4(mean);
        float centre = y - mean;

        float sum = (((((abs(left.x) + abs(left.y)) + abs(left.z)) + abs(left.w)) +
                      (((abs(right.x) + abs(right.y)) + abs(right.z)) + abs(right.w))) +
                     (((abs(up_down.x) + abs(up_down.y)) + abs(up_down.z)) + abs(up_down.w)));
        float std_inv = 2.181818 / sum;

        vec2 aWY = weight_y(pl.x, pl.y + 1.0, up_down.x, std_inv);
        aWY += weight_y(pl.x - 1.0, pl.y + 1.0, up_down.y, std_inv);
        aWY += weight_y(pl.x - 1.0, pl.y - 2.0, up_down.z, std_inv);
        aWY += weight_y(pl.x, pl.y - 2.0, up_down.w, std_inv);
        aWY += weight_y(pl.x + 1.0, pl.y - 1.0, left.x, std_inv);
        aWY += weight_y(pl.x, pl.y - 1.0, left.y, std_inv);
        aWY += weight_y(pl.x, pl.y, left.z, std_inv);
        aWY += weight_y(pl.x + 1.0, pl.y, left.w, std_inv);
        aWY += weight_y(pl.x - 1.0, pl.y - 1.0, right.x, std_inv);
        aWY += weight_y(pl.x - 2.0, pl.y - 1.0, right.y, std_inv);
        aWY += weight_y(pl.x - 2.0, pl.y, right.z, std_inv);
        aWY += weight_y(pl.x - 1.0, pl.y, right.w, std_inv);

        if (aWY.x > 0.0) {
            float final_y = aWY.y / aWY.x;

            float max_y = max(max(left.y, left.z), max(right.x, right.w));
            float min_y = min(min(left.y, left.z), min(right.x, right.w));
            final_y = clamp(edgeSharpness * final_y, min_y, max_y);

            float delta_y = final_y - centre;

            // Smooth high contrast input.
            delta_y = clamp(delta_y, -23.0 / 255.0, 23.0 / 255.0);

            rgb = clamp(clamp(rgb, 0.0, 1.0) + delta_y, 0.0, 1.0);
        }
    }

    colour = vec4(rgb, 1.0);
}
