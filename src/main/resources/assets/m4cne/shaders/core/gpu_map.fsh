#version 150

uniform sampler2D Sampler0;
uniform float ShadingStrength;

in vec2 texCoord0;

out vec4 fragColor;

void main() {
    vec4 color = texture(Sampler0, texCoord0);
    // The alpha channel carries the relief shade byte (128 = flat); fully
    // transparent texels are columns the recorder has not sampled yet.
    if (color.a == 0.0) {
        discard;
    }
    float shade = color.a * 255.0 - 128.0;
    float factor = max(0.0, 1.0 + shade / 160.0 * ShadingStrength);
    fragColor = vec4(color.rgb * factor, 1.0);
}
