#pragma once

#include <GLES3/gl3.h>
#include <GLES2/gl2ext.h>

namespace WorickGL {

inline const char* VERTEX_SHADER_SRC = R"(#version 300 es
layout(location = 0) in vec2 aPos;
layout(location = 1) in vec2 aTexCoord;
out vec2 vTexCoord;
void main() {
    vTexCoord = aTexCoord;
    gl_Position = vec4(aPos, 0.0, 1.0);
}
)";

// Shader de composicao: Tela do Jogo + Facecam com perspectiva/angulo e bordas arredondadas
inline const char* COMPOSITE_FRAG_SRC = R"(#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision highp float;

in vec2 vTexCoord;
out vec4 fragColor;

uniform samplerExternalOES uScreenTex;
uniform samplerExternalOES uCamTex;
uniform mat4 uScreenSTMatrix;
uniform mat4 uCamSTMatrix;

uniform int uCamEnabled;
uniform int uCamMirror;
uniform vec4 uCamRect;        // x, y, width, height normalizados (0..1)
uniform vec2 uCamTilt;        // inclinacao perspectiva X, Y (-0.45 .. +0.45)
uniform float uCamRotateRad;  // rotacao em radianos
uniform float uCamZoom;       // zoom (1.0 .. 3.0)
uniform float uCornerRadius;  // raio da borda arredondada (0.0 .. 0.5)
uniform float uBorderWidth;   // espessura da borda dourada

float roundedBoxSDF(vec2 p, vec2 b, float r) {
    vec2 q = abs(p) - b + r;
    return length(max(q, 0.0)) + min(max(q.x, q.y), 0.0) - r;
}

void main() {
    vec2 sUV = (uScreenSTMatrix * vec4(vTexCoord.x, 1.0 - vTexCoord.y, 0.0, 1.0)).xy;
    vec4 baseCol = texture(uScreenTex, sUV);

    if (uCamEnabled == 1) {
        vec2 boxCenter = uCamRect.xy + uCamRect.zw * 0.5;
        vec2 boxHalf = uCamRect.zw * 0.5;
        vec2 rel = vTexCoord - boxCenter;

        float dist = roundedBoxSDF(rel, boxHalf, uCornerRadius * min(boxHalf.x, boxHalf.y));
        if (dist <= uBorderWidth) {
            if (dist > 0.0) {
                // Borda dourada sutil da facecam
                fragColor = vec4(0.85, 0.68, 0.22, 1.0);
                return;
            }

            // Coordenada local (-1 .. +1) dentro do quadro da camera
            vec2 local = rel / max(boxHalf, vec2(0.0001));

            // 1. Correcao de angulo / perspectiva (keystone 3D)
            float denom = max(0.35, 1.0 + local.x * uCamTilt.x + local.y * uCamTilt.y);
            local /= denom;

            // 2. Rotacao livre
            float c = cos(uCamRotateRad);
            float s = sin(uCamRotateRad);
            local = vec2(local.x * c - local.y * s, local.x * s + local.y * c);

            // 3. Zoom + Espelhamento
            local /= max(0.5, uCamZoom);
            if (uCamMirror == 1) local.x = -local.x;

            vec2 camUV = local * 0.5 + 0.5;
            if (camUV.x >= 0.0 && camUV.x <= 1.0 && camUV.y >= 0.0 && camUV.y <= 1.0) {
                vec2 transformedCamUV = (uCamSTMatrix * vec4(camUV.x, 1.0 - camUV.y, 0.0, 1.0)).xy;
                fragColor = texture(uCamTex, transformedCamUV);
                return;
            }
        }
    }

    fragColor = baseCol;
}
)";

} // namespace WorickGL
