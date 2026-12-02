#version 150

uniform sampler2D DiffuseSampler;
uniform float w;
uniform float h;

out vec4 fragColor;

void main() {
    vec2 uv = vec2(gl_FragCoord.x / w, gl_FragCoord.y / h);
    fragColor = vec4(texture(DiffuseSampler, uv).rgb, 1.0);
}
