#version 300 es
// One triangle that covers the viewport, uv 0 to 1 across it (#352). From Nightjar's upscale.vert,
// RamazanKara/nightjar@0659cd2e627e44c5861f287831456cf3ce2d71b9 app/src/main/assets/shaders/upscale.vert
// (GPL-3.0).
precision highp float;
out vec2 uv;
void main() {
    vec2 position = vec2(float((gl_VertexID << 1) & 2), float(gl_VertexID & 2));
    uv = position;
    gl_Position = vec4(position * 2.0 - 1.0, 0.0, 1.0);
}
