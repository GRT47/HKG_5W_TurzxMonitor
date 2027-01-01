package com.hkg.huddisplay;

import android.opengl.GLES30;
import android.opengl.Matrix;
import android.util.Log;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.ShortBuffer;
import java.util.ArrayList;

/**
 * OpenGL ES 3.0 procedural sculpted 3D vehicle & vulnerable-road-user meshes
 * matching Car3dView's PBR hemisphere/Fresnel lighting, MSAA 4x, and coordinate system:
 *   Front = -Z, Rear = +Z, Right = +X, Up = +Y, Ground = y = 0.
 *
 * Vertex layout (stride = 28 bytes): [px, py, pz, nx, ny, nz, matId]
 * Materials: 0=BODY, 1=GLASS, 2=TRIM/TIRE, 3=ALLOY, 4=TAILLAMP, 5=HEADLAMP, 6=ORANGE_CONE, 7=WHITE_REFLECT
 */
public final class TrafficMeshLibrary {

    private static final String TAG = "HudTraffic3d";

    public static final int MESH_SEDAN = 0;
    public static final int MESH_SUV = 1;
    public static final int MESH_BUS = 2;
    public static final int MESH_TRUCK = 3;
    public static final int MESH_MOTO = 4;
    public static final int MESH_PED = 5;
    public static final int MESH_CONE = 6;
    public static final int MESH_COUNT = 7;

    private static final float MAT_BODY = 0f;
    private static final float MAT_GLASS = 1f;
    private static final float MAT_TRIM = 2f;
    private static final float MAT_ALLOY = 3f;
    private static final float MAT_TAIL = 4f;
    private static final float MAT_HEAD = 5f;
    private static final float MAT_ORANGE = 6f;
    private static final float MAT_WHITE = 7f;

    private static final String VERT_SRC =
            "#version 300 es\n"
                    + "layout(location = 0) in vec3 aPos;\n"
                    + "layout(location = 1) in vec3 aNrm;\n"
                    + "layout(location = 2) in float aMat;\n"
                    + "uniform mat4 uModel;\n"
                    + "uniform mat4 uViewProj;\n"
                    + "out vec3 vWorldPos;\n"
                    + "out vec3 vWorldNrm;\n"
                    + "out float vMat;\n"
                    + "void main() {\n"
                    + "    vec4 wp = uModel * vec4(aPos, 1.0);\n"
                    + "    vWorldPos = wp.xyz;\n"
                    + "    vWorldNrm = mat3(uModel) * aNrm;\n"
                    + "    vMat = aMat;\n"
                    + "    gl_Position = uViewProj * wp;\n"
                    + "}\n";

    private static final String FRAG_SRC =
            "#version 300 es\n"
                    + "precision mediump float;\n"
                    + "in vec3 vWorldPos;\n"
                    + "in vec3 vWorldNrm;\n"
                    + "in float vMat;\n"
                    + "uniform vec3 uCamPos;\n"
                    + "uniform vec3 uBodyRgb;\n"
                    + "uniform vec3 uFogRgb;\n"
                    + "uniform float uBrake;\n"
                    + "uniform float uOncoming;\n"
                    + "uniform float uLightTheme;\n"
                    + "uniform float uAlpha;\n"
                    + "out vec4 fragColor;\n"
                    + "void main() {\n"
                    + "    vec3 N = normalize(vWorldNrm);\n"
                    + "    if (!gl_FrontFacing) N = -N;\n"
                    + "    vec3 V = normalize(uCamPos - vWorldPos);\n"
                    + "    float NdotV = clamp(abs(dot(N, V)), 0.0, 1.0);\n"
                    + "    float fres = pow(1.0 - NdotV, 3.8);\n"
                    + "\n"
                    + "    vec3 baseCol = uBodyRgb;\n"
                    + "    float metal = 0.25;\n"
                    + "    float shininess = 42.0;\n"
                    + "    float specStr = 0.55;\n"
                    + "    vec3 emissive = vec3(0.0);\n"
                    + "\n"
                    + "    if (vMat < 0.5) {\n" // BODY clearcoat metallic paint
                    + "        baseCol = uBodyRgb;\n"
                    + "        metal = 0.35;\n"
                    + "        shininess = 68.0;\n"
                    + "        specStr = 0.72;\n"
                    + "    } else if (vMat < 1.5) {\n" // GLASS tinted automotive glazing
                    + "        baseCol = mix(vec3(0.04, 0.06, 0.10), vec3(0.11, 0.15, 0.21), uLightTheme);\n"
                    + "        metal = 0.15;\n"
                    + "        shininess = 128.0;\n"
                    + "        specStr = 1.15;\n"
                    + "    } else if (vMat < 2.5) {\n" // TRIM / TIRE matte rubber & plastics
                    + "        baseCol = mix(vec3(0.055, 0.062, 0.075), vec3(0.11, 0.125, 0.15), uLightTheme);\n"
                    + "        metal = 0.02;\n"
                    + "        shininess = 16.0;\n"
                    + "        specStr = 0.18;\n"
                    + "    } else if (vMat < 3.5) {\n" // ALLOY rims & bright metallic accents
                    + "        baseCol = mix(vec3(0.62, 0.67, 0.74), vec3(0.55, 0.60, 0.68), uLightTheme);\n"
                    + "        metal = 0.75;\n"
                    + "        shininess = 96.0;\n"
                    + "        specStr = 0.95;\n"
                    + "    } else if (vMat < 4.5) {\n" // TAILLAMP
                    + "        baseCol = vec3(0.24, 0.015, 0.015);\n"
                    + "        emissive = mix(vec3(0.55, 0.03, 0.025), vec3(3.10, 0.08, 0.06), uBrake);\n"
                    + "        shininess = 90.0;\n"
                    + "        specStr = 0.55;\n"
                    + "    } else if (vMat < 5.5) {\n" // HEADLAMP / DRL
                    + "        baseCol = vec3(0.75, 0.80, 0.86);\n"
                    + "        emissive = mix(vec3(0.32, 0.38, 0.48), vec3(1.65, 1.75, 1.95), uOncoming);\n"
                    + "        shininess = 110.0;\n"
                    + "        specStr = 0.85;\n"
                    + "    } else if (vMat < 6.5) {\n" // ORANGE CONE
                    + "        baseCol = vec3(0.92, 0.36, 0.08);\n"
                    + "        metal = 0.02;\n"
                    + "        shininess = 24.0;\n"
                    + "        specStr = 0.3;\n"
                    + "    } else {\n" // WHITE REFLECTOR
                    + "        baseCol = vec3(0.92, 0.94, 0.96);\n"
                    + "        emissive = vec3(0.18, 0.20, 0.22);\n"
                    + "        shininess = 64.0;\n"
                    + "        specStr = 0.5;\n"
                    + "    }\n"
                    + "\n"
                    + "    // Matching studio hemisphere + key/fill/rim lights from Car3dView\n"
                    + "    vec3 skyCol = mix(vec3(0.48, 0.56, 0.72), vec3(0.86, 0.90, 0.96), uLightTheme);\n"
                    + "    vec3 gndCol = mix(vec3(0.06, 0.075, 0.11), vec3(0.46, 0.50, 0.58), uLightTheme);\n"
                    + "    vec3 hemi = mix(gndCol, skyCol, clamp(N.y * 0.5 + 0.5, 0.0, 1.0));\n"
                    + "    vec3 L1 = normalize(vec3(0.42, 0.82, -0.38));\n"
                    + "    vec3 L2 = normalize(vec3(-0.65, 0.38, 0.65));\n"
                    + "    vec3 H1 = normalize(L1 + V);\n"
                    + "    vec3 H2 = normalize(L2 + V);\n"
                    + "    float diff1 = max(dot(N, L1), 0.0);\n"
                    + "    float diff2 = max(dot(N, L2), 0.0) * 0.42;\n"
                    + "    float spec1 = pow(max(dot(N, H1), 0.0), shininess) * specStr;\n"
                    + "    float spec2 = pow(max(dot(N, H2), 0.0), shininess * 0.6) * specStr * 0.38;\n"
                    + "\n"
                    + "    vec3 col = baseCol * (hemi * (0.72 - 0.18 * metal) + diff1 * 0.78 + diff2 * 0.48)\n"
                    + "             + vec3(0.95, 0.97, 1.0) * (spec1 + spec2)\n"
                    + "             + skyCol * fres * (vMat < 1.5 ? 0.52 : 0.14)\n"
                    + "             + emissive;\n"
                    + "    // Soft filmic tone compression matching e-Niro\n"
                    + "    col = col / (col + vec3(1.15)) * 1.48;\n"
                    + "    // Keep brake/headlamp emissive hue vivid without pink/washed desaturation\n"
                    + "    col += emissive * 0.22;\n"
                    + "    col = clamp(col, 0.0, 1.0);\n"
                    + "\n"
                    + "    // Atmospheric distance fog so distant vehicles melt into horizon\n"
                    + "    float dist = length(vWorldPos - uCamPos);\n"
                    + "    float fogT = smoothstep(20.0, 74.0, dist) * 0.66;\n"
                    + "    col = mix(col, uFogRgb, fogT);\n"
                    + "    fragColor = vec4(col, uAlpha);\n"
                    + "}\n";

    private static final String SHAD_VERT_SRC =
            "#version 300 es\n"
                    + "layout(location = 0) in vec2 aXZ;\n"
                    + "uniform mat4 uModel;\n"
                    + "uniform mat4 uViewProj;\n"
                    + "out vec2 vUV;\n"
                    + "void main() {\n"
                    + "    vUV = aXZ;\n"
                    + "    vec4 wp = uModel * vec4(aXZ.x, 0.008, aXZ.y, 1.0);\n"
                    + "    gl_Position = uViewProj * wp;\n"
                    + "}\n";

    private static final String SHAD_FRAG_SRC =
            "#version 300 es\n"
                    + "precision mediump float;\n"
                    + "in vec2 vUV;\n"
                    + "uniform float uLightTheme;\n"
                    + "uniform float uAlpha;\n"
                    + "out vec4 fragColor;\n"
                    + "void main() {\n"
                    + "    vec2 q = abs(vUV) - vec2(0.42, 0.42);\n"
                    + "    float d = length(max(q, 0.0)) + min(max(q.x, q.y), 0.0);\n"
                    + "    float sh = 1.0 - smoothstep(-0.08, 0.46, d);\n"
                    + "    float a = sh * mix(0.68, 0.34, uLightTheme) * uAlpha;\n"
                    + "    fragColor = vec4(0.0, 0.0, 0.0, a);\n"
                    + "}\n";

    private static final class MeshGpu {
        int vbo;
        int ibo;
        int indexCount;
        float refW;
        float refL;
        float refH;
    }

    private int program = 0;
    private int uModelLoc, uVpLoc, uCamPosLoc, uBodyRgbLoc, uFogRgbLoc;
    private int uBrakeLoc, uOncomingLoc, uLightLoc, uAlphaLoc;

    private int shadProgram = 0;
    private int sModelLoc, sVpLoc, sLightLoc, sAlphaLoc;
    private int shadVbo = 0;

    private final MeshGpu[] meshes = new MeshGpu[MESH_COUNT];
    private final float[] modelMat = new float[16];
    private final float[] shadMat = new float[16];
    private boolean initialized = false;

    public boolean init() {
        program = buildProgram(VERT_SRC, FRAG_SRC);
        shadProgram = buildProgram(SHAD_VERT_SRC, SHAD_FRAG_SRC);
        if (program == 0 || shadProgram == 0) return false;

        uModelLoc = GLES30.glGetUniformLocation(program, "uModel");
        uVpLoc = GLES30.glGetUniformLocation(program, "uViewProj");
        uCamPosLoc = GLES30.glGetUniformLocation(program, "uCamPos");
        uBodyRgbLoc = GLES30.glGetUniformLocation(program, "uBodyRgb");
        uFogRgbLoc = GLES30.glGetUniformLocation(program, "uFogRgb");
        uBrakeLoc = GLES30.glGetUniformLocation(program, "uBrake");
        uOncomingLoc = GLES30.glGetUniformLocation(program, "uOncoming");
        uLightLoc = GLES30.glGetUniformLocation(program, "uLightTheme");
        uAlphaLoc = GLES30.glGetUniformLocation(program, "uAlpha");

        sModelLoc = GLES30.glGetUniformLocation(shadProgram, "uModel");
        sVpLoc = GLES30.glGetUniformLocation(shadProgram, "uViewProj");
        sLightLoc = GLES30.glGetUniformLocation(shadProgram, "uLightTheme");
        sAlphaLoc = GLES30.glGetUniformLocation(shadProgram, "uAlpha");

        float[] qv = {-0.9f, -0.9f, 0.9f, -0.9f, -0.9f, 0.9f, 0.9f, 0.9f};
        int[] sb = new int[1];
        GLES30.glGenBuffers(1, sb, 0);
        shadVbo = sb[0];
        FloatBuffer fb = ByteBuffer.allocateDirect(qv.length * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
        fb.put(qv).position(0);
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, shadVbo);
        GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, qv.length * 4, fb, GLES30.GL_STATIC_DRAW);
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0);

        meshes[MESH_SEDAN] = upload(buildSedan(), 1.86f, 4.48f, 1.43f);
        meshes[MESH_SUV]   = upload(buildSuv(),   1.96f, 4.58f, 1.66f);
        meshes[MESH_BUS]   = upload(buildBus(),   2.48f, 9.40f, 3.00f);
        meshes[MESH_TRUCK] = upload(buildTruck(), 2.34f, 6.80f, 2.74f);
        meshes[MESH_MOTO]  = upload(buildMoto(),  0.78f, 2.05f, 1.56f);
        meshes[MESH_PED]   = upload(buildPed(),   0.54f, 0.54f, 1.72f);
        meshes[MESH_CONE]  = upload(buildCone(),  0.46f, 0.46f, 0.72f);

        int totalTris = 0;
        for (MeshGpu mg : meshes) if (mg != null) totalTris += mg.indexCount / 3;
        Log.i(TAG, "Built 7 sculpted traffic meshes: totalTris=" + totalTris);
        initialized = true;
        return true;
    }

    public boolean isReady() {
        return initialized;
    }

    public void release() {
        if (program != 0) { GLES30.glDeleteProgram(program); program = 0; }
        if (shadProgram != 0) { GLES30.glDeleteProgram(shadProgram); shadProgram = 0; }
        if (shadVbo != 0) { GLES30.glDeleteBuffers(1, new int[]{shadVbo}, 0); shadVbo = 0; }
        for (int i = 0; i < MESH_COUNT; i++) {
            if (meshes[i] != null) {
                GLES30.glDeleteBuffers(2, new int[]{meshes[i].vbo, meshes[i].ibo}, 0);
                meshes[i] = null;
            }
        }
        initialized = false;
    }

    public void drawShadows(Car3dState st, float[] vpMat) {
        if (!initialized || st.rvObjCount <= 0) return;
        float lt = st.lightTheme ? 1f : 0f;
        GLES30.glDisable(GLES30.GL_CULL_FACE);
        GLES30.glDepthMask(false);
        GLES30.glEnable(GLES30.GL_BLEND);
        GLES30.glBlendFuncSeparate(GLES30.GL_ONE, GLES30.GL_ONE_MINUS_SRC_ALPHA,
                GLES30.GL_ONE, GLES30.GL_ONE_MINUS_SRC_ALPHA);
        GLES30.glUseProgram(shadProgram);
        GLES30.glUniformMatrix4fv(sVpLoc, 1, false, vpMat, 0);
        GLES30.glUniform1f(sLightLoc, lt);
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, shadVbo);
        GLES30.glEnableVertexAttribArray(0);
        GLES30.glDisableVertexAttribArray(1);
        GLES30.glDisableVertexAttribArray(2);
        GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 8, 0);

        for (int i = 0; i < st.rvObjCount; i++) {
            float x = st.rvX[i];
            if (x < -1.5f || x > 74f) continue;
            float alpha = st.rvAlpha[i];
            if (alpha <= 0.02f) continue;
            int mi = classToMesh(st.rvCls[i]);
            MeshGpu mg = meshes[mi];
            if (mg == null) continue;
            float[] dims = clampDims(st.rvCls[i], st.rvW[i], st.rvL[i], mg);
            float wx = st.rvY[i], wz = -(2.2f + x);
            Matrix.setIdentityM(shadMat, 0);
            Matrix.translateM(shadMat, 0, wx, 0f, wz);
            Matrix.rotateM(shadMat, 0, -(float) Math.toDegrees(st.rvYaw[i]), 0f, 1f, 0f);
            Matrix.scaleM(shadMat, 0, dims[0] * 0.72f, 1f, dims[1] * 0.66f);
            GLES30.glUniformMatrix4fv(sModelLoc, 1, false, shadMat, 0);
            GLES30.glUniform1f(sAlphaLoc, alpha);
            GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4);
        }
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0);
    }

    public void drawObjects(Car3dState st, float[] vpMat, float eyeX, float eyeY, float eyeZ) {
        if (!initialized || st.rvObjCount <= 0) return;
        float lt = st.lightTheme ? 1f : 0f;
        float fogR = st.lightTheme ? 0.93f : 0.02f;
        float fogG = st.lightTheme ? 0.95f : 0.03f;
        float fogB = st.lightTheme ? 0.97f : 0.06f;

        GLES30.glEnable(GLES30.GL_CULL_FACE);
        GLES30.glCullFace(GLES30.GL_BACK);
        GLES30.glDepthMask(true);
        GLES30.glDisable(GLES30.GL_BLEND);
        GLES30.glUseProgram(program);
        GLES30.glUniformMatrix4fv(uVpLoc, 1, false, vpMat, 0);
        GLES30.glUniform3f(uCamPosLoc, eyeX, eyeY, eyeZ);
        GLES30.glUniform3f(uFogRgbLoc, fogR, fogG, fogB);
        GLES30.glUniform1f(uLightLoc, lt);
        GLES30.glEnableVertexAttribArray(0);
        GLES30.glEnableVertexAttribArray(1);
        GLES30.glEnableVertexAttribArray(2);

        int lastMesh = -1;
        for (int i = 0; i < st.rvObjCount; i++) {
            float x = st.rvX[i];
            if (x < -1.5f || x > 74f) continue;
            float alpha = st.rvAlpha[i];
            if (alpha <= 0.02f) continue;
            int cls = st.rvCls[i];
            int mi = classToMesh(cls);
            MeshGpu mg = meshes[mi];
            if (mg == null) continue;
            if (mi != lastMesh) {
                lastMesh = mi;
                GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, mg.vbo);
                GLES30.glBindBuffer(GLES30.GL_ELEMENT_ARRAY_BUFFER, mg.ibo);
                GLES30.glVertexAttribPointer(0, 3, GLES30.GL_FLOAT, false, 28, 0);
                GLES30.glVertexAttribPointer(1, 3, GLES30.GL_FLOAT, false, 28, 12);
                GLES30.glVertexAttribPointer(2, 1, GLES30.GL_FLOAT, false, 28, 24);
            }

            float[] dims = clampDims(cls, st.rvW[i], st.rvL[i], mg);
            float sx = dims[0] / mg.refW;
            float sz = dims[1] / mg.refL;
            float wx = st.rvY[i], wz = -(2.2f + x);
            Matrix.setIdentityM(modelMat, 0);
            Matrix.translateM(modelMat, 0, wx, 0f, wz);
            Matrix.rotateM(modelMat, 0, -(float) Math.toDegrees(st.rvYaw[i]), 0f, 1f, 0f);
            Matrix.scaleM(modelMat, 0, sx, 1f, sz);

            // Refined monochrome slate-silver palette so the real 3D Kia e-Niro stays the hero
            boolean lead = st.rvLead[i];
            boolean oncoming = Math.abs(st.rvYaw[i]) > 2.0f;
            float br, bg, bb;
            if (st.lightTheme) {
                if (lead) { br = 0.80f; bg = 0.84f; bb = 0.90f; }
                else if (cls == RealityViewState.CLS_BUS) { br = 0.62f; bg = 0.67f; bb = 0.74f; }
                else if (cls == RealityViewState.CLS_TRUCK) { br = 0.72f; bg = 0.76f; bb = 0.82f; }
                else if (cls == RealityViewState.CLS_PED) { br = 0.36f; bg = 0.42f; bb = 0.50f; }
                else { br = 0.58f; bg = 0.63f; bb = 0.71f; }
            } else {
                if (lead) { br = 0.72f; bg = 0.77f; bb = 0.84f; }
                else if (cls == RealityViewState.CLS_BUS) { br = 0.46f; bg = 0.52f; bb = 0.60f; }
                else if (cls == RealityViewState.CLS_TRUCK) { br = 0.56f; bg = 0.61f; bb = 0.69f; }
                else if (cls == RealityViewState.CLS_PED) { br = 0.78f; bg = 0.82f; bb = 0.88f; }
                else if (oncoming) { br = 0.50f; bg = 0.56f; bb = 0.65f; }
                else { br = 0.48f; bg = 0.54f; bb = 0.63f; }
            }

            GLES30.glUniformMatrix4fv(uModelLoc, 1, false, modelMat, 0);
            GLES30.glUniform3f(uBodyRgbLoc, br, bg, bb);
            GLES30.glUniform1f(uBrakeLoc, st.rvBrk[i] ? 1f : 0f);
            GLES30.glUniform1f(uOncomingLoc, oncoming ? 1f : 0f);
            GLES30.glUniform1f(uAlphaLoc, alpha);
            GLES30.glDrawElements(GLES30.GL_TRIANGLES, mg.indexCount, GLES30.GL_UNSIGNED_SHORT, 0);
        }

        GLES30.glDisableVertexAttribArray(2);
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0);
        GLES30.glBindBuffer(GLES30.GL_ELEMENT_ARRAY_BUFFER, 0);
    }

    private static int classToMesh(int cls) {
        switch (cls) {
            case RealityViewState.CLS_SUV: return MESH_SUV;
            case RealityViewState.CLS_BUS: return MESH_BUS;
            case RealityViewState.CLS_TRUCK: return MESH_TRUCK;
            case RealityViewState.CLS_MOTO:
            case RealityViewState.CLS_BIKE: return MESH_MOTO;
            case RealityViewState.CLS_PED: return MESH_PED;
            case RealityViewState.CLS_CONE: return MESH_CONE;
            default: return MESH_SEDAN;
        }
    }

    /** Prevents radar/camera narrow width jitter from squishing cars into thin slabs. */
    private static float[] clampDims(int cls, float rawW, float rawL, MeshGpu mg) {
        float w = rawW, l = rawL;
        switch (cls) {
            case RealityViewState.CLS_BUS:
                w = Math.max(2.35f, Math.min(2.65f, w > 0.5f ? w : mg.refW));
                l = Math.max(8.0f, Math.min(11.5f, l > 1f ? l : mg.refL));
                break;
            case RealityViewState.CLS_TRUCK:
                w = Math.max(2.15f, Math.min(2.55f, w > 0.5f ? w : mg.refW));
                l = Math.max(5.5f, Math.min(9.5f, l > 1f ? l : mg.refL));
                break;
            case RealityViewState.CLS_SUV:
                w = Math.max(1.86f, Math.min(2.20f, w > 0.5f ? w : mg.refW));
                l = Math.max(4.20f, Math.min(5.25f, l > 1f ? l : mg.refL));
                break;
            case RealityViewState.CLS_MOTO:
            case RealityViewState.CLS_BIKE:
                w = mg.refW; l = mg.refL;
                break;
            case RealityViewState.CLS_PED:
            case RealityViewState.CLS_CONE:
                w = mg.refW; l = mg.refL;
                break;
            default:
                w = Math.max(1.76f, Math.min(2.12f, w > 0.5f ? w : mg.refW));
                l = Math.max(4.10f, Math.min(5.05f, l > 1f ? l : mg.refL));
                break;
        }
        return new float[]{w, l};
    }

    private MeshGpu upload(Builder b, float refW, float refL, float refH) {
        float[] vArr = b.toVertexArray();
        short[] iArr = b.toIndexArray();
        int[] ids = new int[2];
        GLES30.glGenBuffers(2, ids, 0);
        FloatBuffer vb = ByteBuffer.allocateDirect(vArr.length * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
        vb.put(vArr).position(0);
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, ids[0]);
        GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, vArr.length * 4, vb, GLES30.GL_STATIC_DRAW);

        ShortBuffer ib = ByteBuffer.allocateDirect(iArr.length * 2).order(ByteOrder.nativeOrder()).asShortBuffer();
        ib.put(iArr).position(0);
        GLES30.glBindBuffer(GLES30.GL_ELEMENT_ARRAY_BUFFER, ids[1]);
        GLES30.glBufferData(GLES30.GL_ELEMENT_ARRAY_BUFFER, iArr.length * 2, ib, GLES30.GL_STATIC_DRAW);

        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0);
        GLES30.glBindBuffer(GLES30.GL_ELEMENT_ARRAY_BUFFER, 0);

        MeshGpu mg = new MeshGpu();
        mg.vbo = ids[0];
        mg.ibo = ids[1];
        mg.indexCount = iArr.length;
        mg.refW = refW;
        mg.refL = refL;
        mg.refH = refH;
        return mg;
    }

    // ---- Sculpted automotive geometry builders ----

    /** Smooth curved cross-section station for lofted car/SUV/bus bodies. */
    private static final class RingSpec {
        final float z, yBot, yBelt, yTop, hwBot, hwMid, hwBelt, hwTop, crown;
        final float roofMat; // MAT_BODY or MAT_GLASS for top transitions
        final float sideGlassMat; // MAT_GLASS or MAT_BODY for upper greenhouse band

        RingSpec(float z, float yBot, float yBelt, float yTop,
                 float hwBot, float hwMid, float hwBelt, float hwTop, float crown,
                 float sideGlassMat, float roofMat) {
            this.z = z; this.yBot = yBot; this.yBelt = yBelt; this.yTop = yTop;
            this.hwBot = hwBot; this.hwMid = hwMid; this.hwBelt = hwBelt; this.hwTop = hwTop;
            this.crown = crown; this.sideGlassMat = sideGlassMat; this.roofMat = roofMat;
        }
    }

    private static Builder buildSedan() {
        Builder b = new Builder();
        // Smooth modern fastback sedan (Tesla Model 3 / Genesis G70 inspired proportions)
        RingSpec[] rs = {
                new RingSpec(-2.24f, 0.24f, 0.48f, 0.62f, 0.56f, 0.72f, 0.70f, 0.58f, 0.02f, MAT_BODY, MAT_BODY),
                new RingSpec(-2.06f, 0.19f, 0.56f, 0.76f, 0.78f, 0.89f, 0.87f, 0.74f, 0.04f, MAT_BODY, MAT_BODY),
                new RingSpec(-1.55f, 0.18f, 0.64f, 0.86f, 0.86f, 0.94f, 0.91f, 0.78f, 0.04f, MAT_BODY, MAT_BODY),
                new RingSpec(-0.96f, 0.18f, 0.69f, 0.92f, 0.87f, 0.95f, 0.92f, 0.80f, 0.03f, MAT_BODY, MAT_BODY),
                new RingSpec(-0.32f, 0.18f, 0.74f, 1.36f, 0.87f, 0.94f, 0.90f, 0.68f, 0.05f, MAT_GLASS, MAT_GLASS),
                new RingSpec( 0.18f, 0.18f, 0.76f, 1.41f, 0.87f, 0.94f, 0.90f, 0.67f, 0.06f, MAT_GLASS, MAT_BODY),
                new RingSpec( 0.78f, 0.19f, 0.79f, 1.37f, 0.87f, 0.95f, 0.91f, 0.66f, 0.05f, MAT_GLASS, MAT_BODY),
                new RingSpec( 1.38f, 0.21f, 0.82f, 1.07f, 0.86f, 0.94f, 0.90f, 0.73f, 0.03f, MAT_GLASS, MAT_GLASS),
                new RingSpec( 1.76f, 0.22f, 0.84f, 1.01f, 0.84f, 0.92f, 0.88f, 0.76f, 0.02f, MAT_BODY, MAT_BODY),
                new RingSpec( 2.12f, 0.24f, 0.76f, 0.94f, 0.76f, 0.85f, 0.82f, 0.70f, 0.015f, MAT_BODY, MAT_BODY),
                new RingSpec( 2.24f, 0.30f, 0.56f, 0.80f, 0.60f, 0.74f, 0.71f, 0.58f, 0.01f, MAT_BODY, MAT_BODY),
        };
        addCarLoft(b, rs, 2);

        // Dark front grille + rear lower diffuser + plate recess
        b.addBox(0f, 0.34f, -2.23f, 0.98f, 0.20f, 0.06f, MAT_TRIM);
        b.addBox(0f, 0.31f,  2.21f, 1.24f, 0.18f, 0.10f, MAT_TRIM);
        b.addBox(0f, 0.56f,  2.225f, 0.48f, 0.11f, 0.04f, MAT_TRIM);

        // Sleek horizontal wraparound LED taillamps + center HMSL
        b.addBox(-0.56f, 0.82f, 2.19f, 0.46f, 0.075f, 0.14f, MAT_TAIL);
        b.addBox( 0.56f, 0.82f, 2.19f, 0.46f, 0.075f, 0.14f, MAT_TAIL);
        b.addBox( 0.00f, 1.24f, 1.07f, 0.44f, 0.032f, 0.06f, MAT_TAIL);

        // Front sleek DRL/headlamps
        b.addBox(-0.58f, 0.65f, -2.14f, 0.42f, 0.075f, 0.18f, MAT_HEAD);
        b.addBox( 0.58f, 0.65f, -2.14f, 0.42f, 0.075f, 0.18f, MAT_HEAD);

        // Side mirrors & shark-fin antenna
        addMirrors(b, 0.94f, 0.96f, -0.78f);
        b.addConeZ(0f, 1.44f, 0.62f, 0.04f, 0.14f, 0.09f, MAT_BODY);

        // 4 real cylindrical tires + alloy rims
        addWheel(b, -0.84f, 0.33f, -1.36f, 0.33f, 0.23f);
        addWheel(b,  0.84f, 0.33f, -1.36f, 0.33f, 0.23f);
        addWheel(b, -0.84f, 0.33f,  1.36f, 0.33f, 0.23f);
        addWheel(b,  0.84f, 0.33f,  1.36f, 0.33f, 0.23f);
        return b;
    }

    private static Builder buildSuv() {
        Builder b = new Builder();
        RingSpec[] rs = {
                new RingSpec(-2.29f, 0.27f, 0.56f, 0.78f, 0.62f, 0.78f, 0.76f, 0.64f, 0.02f, MAT_BODY, MAT_BODY),
                new RingSpec(-2.10f, 0.22f, 0.66f, 0.92f, 0.84f, 0.94f, 0.92f, 0.80f, 0.03f, MAT_BODY, MAT_BODY),
                new RingSpec(-1.52f, 0.21f, 0.74f, 0.98f, 0.90f, 0.99f, 0.96f, 0.84f, 0.03f, MAT_BODY, MAT_BODY),
                new RingSpec(-0.98f, 0.21f, 0.80f, 1.04f, 0.91f, 1.00f, 0.97f, 0.85f, 0.03f, MAT_BODY, MAT_BODY),
                new RingSpec(-0.36f, 0.21f, 0.86f, 1.59f, 0.91f, 0.99f, 0.95f, 0.74f, 0.05f, MAT_GLASS, MAT_GLASS),
                new RingSpec( 0.42f, 0.21f, 0.90f, 1.64f, 0.91f, 0.99f, 0.95f, 0.74f, 0.06f, MAT_GLASS, MAT_BODY),
                new RingSpec( 1.24f, 0.22f, 0.94f, 1.60f, 0.91f, 0.99f, 0.95f, 0.73f, 0.05f, MAT_GLASS, MAT_BODY),
                new RingSpec( 1.76f, 0.23f, 0.96f, 1.52f, 0.89f, 0.97f, 0.93f, 0.72f, 0.04f, MAT_GLASS, MAT_BODY),
                new RingSpec( 2.08f, 0.24f, 0.92f, 1.08f, 0.84f, 0.92f, 0.89f, 0.79f, 0.02f, MAT_GLASS, MAT_GLASS),
                new RingSpec( 2.26f, 0.28f, 0.68f, 0.94f, 0.72f, 0.82f, 0.80f, 0.68f, 0.015f, MAT_BODY, MAT_BODY),
        };
        addCarLoft(b, rs, 2);

        // Roof spoiler & dual roof rails
        b.addBox(0f, 1.56f, 1.84f, 1.38f, 0.08f, 0.26f, MAT_BODY);
        b.addBox(-0.62f, 1.66f, 0.56f, 0.055f, 0.05f, 2.22f, MAT_TRIM);
        b.addBox( 0.62f, 1.66f, 0.56f, 0.055f, 0.05f, 2.22f, MAT_TRIM);

        // Skid plates, grille & rear diffuser
        b.addBox(0f, 0.38f, -2.26f, 1.12f, 0.24f, 0.08f, MAT_TRIM);
        b.addBox(0f, 0.27f, -2.27f, 0.86f, 0.08f, 0.06f, MAT_ALLOY);
        b.addBox(0f, 0.32f,  2.23f, 1.32f, 0.20f, 0.10f, MAT_TRIM);
        b.addBox(0f, 0.25f,  2.25f, 0.88f, 0.07f, 0.06f, MAT_ALLOY);
        b.addBox(0f, 0.68f,  2.24f, 0.50f, 0.12f, 0.04f, MAT_TRIM);

        // Full-width / dual LED taillamp signature + HMSL
        b.addBox(-0.62f, 0.96f, 2.21f, 0.48f, 0.09f, 0.14f, MAT_TAIL);
        b.addBox( 0.62f, 0.96f, 2.21f, 0.48f, 0.09f, 0.14f, MAT_TAIL);
        b.addBox( 0.00f, 0.96f, 2.22f, 0.78f, 0.036f, 0.05f, MAT_TAIL);
        b.addBox( 0.00f, 1.56f, 1.98f, 0.48f, 0.035f, 0.05f, MAT_TAIL);

        // Front DRL / headlamps
        b.addBox(-0.64f, 0.78f, -2.18f, 0.44f, 0.09f, 0.18f, MAT_HEAD);
        b.addBox( 0.64f, 0.78f, -2.18f, 0.44f, 0.09f, 0.18f, MAT_HEAD);

        addMirrors(b, 0.99f, 1.09f, -0.78f);
        b.addConeZ(0f, 1.68f, 1.18f, 0.04f, 0.14f, 0.09f, MAT_BODY);

        // Larger SUV wheels
        addWheel(b, -0.89f, 0.36f, -1.39f, 0.36f, 0.25f);
        addWheel(b,  0.89f, 0.36f, -1.39f, 0.36f, 0.25f);
        addWheel(b, -0.89f, 0.36f,  1.39f, 0.36f, 0.25f);
        addWheel(b,  0.89f, 0.36f,  1.39f, 0.36f, 0.25f);
        return b;
    }

    private static Builder buildBus() {
        Builder b = new Builder();
        float hw = 1.24f, hl = 4.70f;
        // Rounded lower skirt
        b.addRoundedBox(0f, 0.86f, 0f, hw * 2f, 1.08f, hl * 2f, 0.16f, MAT_BODY);
        // Dark panoramic wraparound glass band
        b.addRoundedBox(0f, 1.92f, 0f, hw * 1.97f, 1.08f, hl * 1.985f, 0.14f, MAT_GLASS);
        // Window vertical mullions on left & right sides
        for (float mz = -3.4f; mz <= 3.6f; mz += 1.75f) {
            b.addBox(-hw * 0.99f, 1.92f, mz, 0.04f, 1.10f, 0.12f, MAT_BODY);
            b.addBox( hw * 0.99f, 1.92f, mz, 0.04f, 1.10f, 0.12f, MAT_BODY);
        }
        // Upper fascia & rounded roof cap
        b.addRoundedBox(0f, 2.66f, 0f, hw * 1.96f, 0.44f, hl * 1.97f, 0.18f, MAT_BODY);
        // Dual roof EV battery / HVAC pods
        b.addRoundedBox(0f, 2.94f, -1.10f, 1.48f, 0.24f, 2.80f, 0.09f, MAT_ALLOY);
        b.addRoundedBox(0f, 2.94f,  2.15f, 1.44f, 0.22f, 1.90f, 0.09f, MAT_ALLOY);
        // Matte lower chassis & side rub strips
        b.addBox(0f, 0.34f, 0f, hw * 1.88f, 0.26f, hl * 1.92f, MAT_TRIM);
        b.addBox(0f, 0.50f,  hl - 0.02f, hw * 1.92f, 0.22f, 0.12f, MAT_TRIM);
        b.addBox(0f, 0.50f, -hl + 0.02f, hw * 1.92f, 0.22f, 0.12f, MAT_TRIM);
        // Rear engine vent & license plate
        b.addBox(0f, 0.98f, hl + 0.005f, 1.45f, 0.44f, 0.03f, MAT_TRIM);
        // Tall LED rear taillamps + front headlights
        b.addBox(-1.02f, 0.92f, hl + 0.01f, 0.22f, 0.46f, 0.05f, MAT_TAIL);
        b.addBox( 1.02f, 0.92f, hl + 0.01f, 0.22f, 0.46f, 0.05f, MAT_TAIL);
        b.addBox( 0.00f, 2.66f, hl + 0.01f, 0.56f, 0.07f, 0.04f, MAT_TAIL);
        b.addBox(-0.96f, 0.72f, -hl - 0.01f, 0.34f, 0.14f, 0.05f, MAT_HEAD);
        b.addBox( 0.96f, 0.72f, -hl - 0.01f, 0.34f, 0.14f, 0.05f, MAT_HEAD);
        // 6 bus wheels (front + dual rear axle)
        addWheel(b, -1.16f, 0.47f, -2.90f, 0.47f, 0.30f);
        addWheel(b,  1.16f, 0.47f, -2.90f, 0.47f, 0.30f);
        addWheel(b, -1.12f, 0.47f,  2.15f, 0.47f, 0.36f);
        addWheel(b,  1.12f, 0.47f,  2.15f, 0.47f, 0.36f);
        addWheel(b, -1.12f, 0.47f,  3.25f, 0.47f, 0.30f);
        addWheel(b,  1.12f, 0.47f,  3.25f, 0.47f, 0.30f);
        return b;
    }

    private static Builder buildTruck() {
        Builder b = new Builder();
        // Rounded cab-over front cabin (z = -3.40 .. -1.45)
        b.addRoundedBox(0f, 1.02f, -2.42f, 2.16f, 1.18f, 1.88f, 0.14f, MAT_BODY);
        b.addRoundedBox(0f, 1.86f, -2.35f, 2.12f, 0.86f, 1.72f, 0.12f, MAT_GLASS);
        b.addRoundedBox(0f, 2.34f, -2.26f, 2.04f, 0.22f, 1.56f, 0.10f, MAT_BODY);
        b.addBox(0f, 0.56f, -3.35f, 2.14f, 0.32f, 0.16f, MAT_TRIM);
        b.addBox(0f, 1.04f, -3.36f, 1.38f, 0.38f, 0.06f, MAT_TRIM);
        b.addBox(-0.82f, 0.78f, -3.36f, 0.32f, 0.14f, 0.06f, MAT_HEAD);
        b.addBox( 0.82f, 0.78f, -3.36f, 0.32f, 0.14f, 0.06f, MAT_HEAD);
        addMirrors(b, 1.18f, 1.65f, -2.92f);

        // Undercarriage frame + side battery/fuel tanks
        b.addBox(0f, 0.54f, 0.40f, 1.76f, 0.44f, 5.40f, MAT_TRIM);

        // Large chamfered cargo box (z = -1.25 .. +3.40)
        b.addRoundedBox(0f, 1.76f, 1.08f, 2.34f, 1.98f, 4.66f, 0.08f, MAT_BODY);
        // Rear vertical roll-door frame seam & step bumper
        b.addBox(0f, 1.76f, 3.41f, 0.045f, 1.84f, 0.03f, MAT_TRIM);
        b.addBox(0f, 0.72f, 3.40f, 2.28f, 0.20f, 0.12f, MAT_TRIM);
        b.addBox(-0.84f, 0.56f, 3.41f, 0.42f, 0.12f, 0.05f, MAT_TAIL);
        b.addBox( 0.84f, 0.56f, 3.41f, 0.42f, 0.12f, 0.05f, MAT_TAIL);
        b.addBox(0f, 2.70f, 3.41f, 0.52f, 0.06f, 0.04f, MAT_TAIL);

        // 4/6 truck wheels
        addWheel(b, -1.04f, 0.42f, -2.35f, 0.42f, 0.27f);
        addWheel(b,  1.04f, 0.42f, -2.35f, 0.42f, 0.27f);
        addWheel(b, -1.02f, 0.42f,  1.78f, 0.42f, 0.34f);
        addWheel(b,  1.02f, 0.42f,  1.78f, 0.42f, 0.34f);
        return b;
    }

    private static Builder buildMoto() {
        Builder b = new Builder();
        // Front & rear tires
        addWheel(b, 0f, 0.30f, -0.72f, 0.30f, 0.13f);
        addWheel(b, 0f, 0.30f,  0.72f, 0.30f, 0.15f);
        // Sculpted bike chassis, tank & tail cowl
        b.addRoundedBox(0f, 0.56f, 0.0f, 0.32f, 0.36f, 1.18f, 0.09f, MAT_TRIM);
        b.addRoundedBox(0f, 0.80f, -0.26f, 0.36f, 0.26f, 0.62f, 0.10f, MAT_BODY);
        b.addBox(0f, 0.96f, -0.44f, 0.66f, 0.045f, 0.05f, MAT_TRIM); // handlebars
        b.addBox(0f, 0.72f,  0.80f, 0.16f, 0.065f, 0.05f, MAT_TAIL);
        b.addBox(0f, 0.74f, -0.80f, 0.18f, 0.10f, 0.05f, MAT_HEAD);
        // Seated rider (legs, torso, arms, helmet)
        b.addBox(-0.18f, 0.66f, 0.08f, 0.14f, 0.44f, 0.28f, MAT_TRIM);
        b.addBox( 0.18f, 0.66f, 0.08f, 0.14f, 0.44f, 0.28f, MAT_TRIM);
        b.addRoundedBox(0f, 1.06f, 0.08f, 0.40f, 0.52f, 0.28f, 0.11f, MAT_BODY);
        b.addSphere(0f, 1.44f, -0.02f, 0.145f, 10, 8, MAT_WHITE);
        b.addBox(0f, 1.44f, -0.14f, 0.19f, 0.08f, 0.06f, MAT_GLASS);
        return b;
    }

    private static Builder buildPed() {
        Builder b = new Builder();
        // Walking stride dual legs + shoes
        b.addCylinderY(-0.10f, 0.0f,  0.07f, 0.075f, 0.062f, 0.84f, 10, MAT_TRIM);
        b.addCylinderY( 0.10f, 0.0f, -0.07f, 0.075f, 0.062f, 0.84f, 10, MAT_TRIM);
        // Pelvis & sculpted torso
        b.addRoundedBox(0f, 0.90f, 0f, 0.34f, 0.20f, 0.20f, 0.07f, MAT_TRIM);
        b.addRoundedBox(0f, 1.22f, 0f, 0.42f, 0.52f, 0.24f, 0.10f, MAT_BODY);
        // Swung arms
        b.addCylinderY(-0.26f, 0.90f, -0.04f, 0.055f, 0.048f, 0.52f, 8, MAT_BODY);
        b.addCylinderY( 0.26f, 0.90f,  0.04f, 0.055f, 0.048f, 0.52f, 8, MAT_BODY);
        // Smooth spherical head
        b.addSphere(0f, 1.60f, 0f, 0.125f, 12, 9, MAT_BODY);
        return b;
    }

    private static Builder buildCone() {
        Builder b = new Builder();
        b.addBox(0f, 0.03f, 0f, 0.44f, 0.06f, 0.44f, MAT_TRIM);
        b.addCylinderY(0f, 0.06f, 0f, 0.16f, 0.105f, 0.24f, 14, MAT_ORANGE);
        b.addCylinderY(0f, 0.30f, 0f, 0.105f, 0.072f, 0.15f, 14, MAT_WHITE);
        b.addCylinderY(0f, 0.45f, 0f, 0.072f, 0.025f, 0.26f, 14, MAT_ORANGE);
        return b;
    }

    private static void addMirrors(Builder b, float xAbs, float y, float z) {
        for (int s = -1; s <= 1; s += 2) {
            b.addBox(s * (xAbs + 0.04f), y, z, 0.14f, 0.04f, 0.05f, MAT_TRIM);
            b.addRoundedBox(s * (xAbs + 0.12f), y + 0.02f, z + 0.02f, 0.16f, 0.11f, 0.13f, 0.035f, MAT_BODY);
        }
    }

    /** Adds a cylindrical tire oriented along X-axis with metallic alloy wheel hub/rim on both faces. */
    private static void addWheel(Builder b, float cx, float cy, float cz, float r, float w) {
        int segs = 14;
        float hw = w * 0.5f;
        // Tire tread cylinder (X-axis)
        for (int i = 0; i < segs; i++) {
            double a0 = 2.0 * Math.PI * i / segs;
            double a1 = 2.0 * Math.PI * (i + 1) / segs;
            float c0 = (float) Math.cos(a0), s0 = (float) Math.sin(a0);
            float c1 = (float) Math.cos(a1), s1 = (float) Math.sin(a1);
            float[] p00 = {cx - hw, cy + r * s0, cz + r * c0};
            float[] p01 = {cx + hw, cy + r * s0, cz + r * c0};
            float[] p11 = {cx + hw, cy + r * s1, cz + r * c1};
            float[] p10 = {cx - hw, cy + r * s1, cz + r * c1};
            float[] n0 = {0f, s0, c0}, n1 = {0f, s1, c1};
            b.addQuadSmooth(p00, n0, p01, n0, p11, n1, p10, n1, MAT_TRIM);
        }
        // Tire sidewalls + shiny alloy rims
        float rimR = r * 0.62f;
        for (int side = -1; side <= 1; side += 2) {
            float sx = cx + side * hw;
            float[] nx = {side, 0f, 0f};
            for (int i = 0; i < segs; i++) {
                double a0 = 2.0 * Math.PI * i / segs;
                double a1 = 2.0 * Math.PI * (i + 1) / segs;
                float c0 = (float) Math.cos(a0), s0 = (float) Math.sin(a0);
                float c1 = (float) Math.cos(a1), s1 = (float) Math.sin(a1);
                // Rubber sidewall ring
                b.addQuadFlat(
                        new float[]{sx, cy + rimR * s0, cz + rimR * c0},
                        new float[]{sx, cy + r * s0, cz + r * c0},
                        new float[]{sx, cy + r * s1, cz + r * c1},
                        new float[]{sx, cy + rimR * s1, cz + rimR * c1},
                        nx, MAT_TRIM);
                // Alloy rim disk slightly recessed
                float rx = sx + side * 0.004f;
                b.addTriFlat(
                        new float[]{rx, cy, cz},
                        new float[]{rx, cy + rimR * s0, cz + rimR * c0},
                        new float[]{rx, cy + rimR * s1, cz + rimR * c1},
                        nx, MAT_ALLOY);
            }
        }
    }

    /**
     * Smoothly lofts consecutive automotive cross-section rings into a sleek organic car shell
     * with curved roof, rounded shoulder tumblehome, smooth vertex normals, and clean front/rear caps.
     */
    private static void addCarLoft(Builder b, RingSpec[] rs, int subdivs) {
        int rings = rs.length;
        // Build 12 perimeter points around a symmetric automotive cross-section (CCW from top-center -> right -> bottom -> left)
        int P = 12;
        float[][][] pts = new float[rings][P][3];
        for (int i = 0; i < rings; i++) {
            RingSpec r = rs[i];
            float yMid = r.yBot + (r.yBelt - r.yBot) * 0.56f;
            float ySh = r.yBelt;
            float yR = r.yTop;
            pts[i][0]  = new float[]{ 0f,           yR + r.crown, r.z};
            pts[i][1]  = new float[]{ r.hwTop*0.62f, yR + r.crown*0.5f, r.z};
            pts[i][2]  = new float[]{ r.hwTop,       yR,          r.z};
            pts[i][3]  = new float[]{ r.hwBelt,      ySh,         r.z};
            pts[i][4]  = new float[]{ r.hwMid,       yMid,        r.z};
            pts[i][5]  = new float[]{ r.hwBot,       r.yBot,      r.z};
            pts[i][6]  = new float[]{ 0f,            r.yBot,      r.z};
            pts[i][7]  = new float[]{-r.hwBot,       r.yBot,      r.z};
            pts[i][8]  = new float[]{-r.hwMid,       yMid,        r.z};
            pts[i][9]  = new float[]{-r.hwBelt,      ySh,         r.z};
            pts[i][10] = new float[]{-r.hwTop,       yR,          r.z};
            pts[i][11] = new float[]{-r.hwTop*0.62f, yR + r.crown*0.5f, r.z};
        }

        // Compute outward vertex normals by averaging adjacent strip normals (keeps highlights silky smooth!)
        float[][][] nrms = new float[rings][P][3];
        for (int i = 0; i < rings - 1; i++) {
            for (int j = 0; j < P; j++) {
                int jn = (j + 1) % P;
                float[] p00 = pts[i][j], p01 = pts[i][jn];
                float[] p11 = pts[i + 1][jn], p10 = pts[i + 1][j];
                float[] n = quadNormal(p00, p01, p11, p10);
                // Ensure outward from ring centerline (0, ~0.7, z)
                float cy = 0.5f * (rs[i].yBot + rs[i].yTop);
                float mx = 0.25f * (p00[0] + p01[0] + p11[0] + p10[0]);
                float my = 0.25f * (p00[1] + p01[1] + p11[1] + p10[1]) - cy;
                if (n[0] * mx + n[1] * my < -0.0001f) { n[0] = -n[0]; n[1] = -n[1]; n[2] = -n[2]; }
                addVec(nrms[i][j], n); addVec(nrms[i][jn], n);
                addVec(nrms[i + 1][jn], n); addVec(nrms[i + 1][j], n);
            }
        }
        for (int i = 0; i < rings; i++) {
            for (int j = 0; j < P; j++) normalizeInPlace(nrms[i][j]);
        }

        // Emit loft quads with proper material assignments (roof, windshield/rear glass, side DLO, body panels)
        for (int i = 0; i < rings - 1; i++) {
            float roofMat = (rs[i].roofMat == MAT_GLASS && rs[i + 1].roofMat == MAT_GLASS)
                    ? MAT_GLASS : ((rs[i].roofMat == MAT_GLASS || rs[i + 1].roofMat == MAT_GLASS) && Math.abs(rs[i + 1].yTop - rs[i].yTop) > 0.14f
                    ? MAT_GLASS : MAT_BODY);
            boolean ghSide = (rs[i].sideGlassMat == MAT_GLASS && rs[i + 1].sideGlassMat == MAT_GLASS);
            for (int j = 0; j < P; j++) {
                int jn = (j + 1) % P;
                float mat;
                if (j == 0 || j == 1 || j == 10 || j == 11) {
                    mat = roofMat;
                } else if ((j == 2 || j == 9) && ghSide) {
                    mat = MAT_GLASS;
                } else if (j == 5 || j == 6) {
                    mat = MAT_TRIM; // flat underbody
                } else {
                    mat = MAT_BODY;
                }
                b.addQuadSmooth(pts[i][j], nrms[i][j], pts[i][jn], nrms[i][jn],
                        pts[i + 1][jn], nrms[i + 1][jn], pts[i + 1][j], nrms[i + 1][j], mat);
            }
        }

        // Cap front (z min -> normal -Z) & rear (z max -> normal +Z)
        float[] fc = {0f, 0.5f * (rs[0].yBot + rs[0].yTop), rs[0].z};
        float[] fn = {0f, 0f, -1f};
        for (int j = 0; j < P; j++) {
            int jn = (j + 1) % P;
            b.addTriFlat(fc, pts[0][j], pts[0][jn], fn, MAT_BODY);
        }
        int last = rings - 1;
        float[] rc = {0f, 0.5f * (rs[last].yBot + rs[last].yTop), rs[last].z};
        float[] rn = {0f, 0f, 1f};
        for (int j = 0; j < P; j++) {
            int jn = (j + 1) % P;
            b.addTriFlat(rc, pts[last][j], pts[last][jn], rn, MAT_BODY);
        }
    }

    private static float[] quadNormal(float[] a, float[] b, float[] c, float[] d) {
        float ux = c[0] - a[0], uy = c[1] - a[1], uz = c[2] - a[2];
        float vx = d[0] - b[0], vy = d[1] - b[1], vz = d[2] - b[2];
        float nx = uy * vz - uz * vy;
        float ny = uz * vx - ux * vz;
        float nz = ux * vy - uy * vx;
        float len = (float) Math.sqrt(nx * nx + ny * ny + nz * nz);
        if (len > 1e-6f) { nx /= len; ny /= len; nz /= len; }
        return new float[]{nx, ny, nz};
    }

    private static void addVec(float[] dst, float[] v) { dst[0] += v[0]; dst[1] += v[1]; dst[2] += v[2]; }

    private static void normalizeInPlace(float[] v) {
        float len = (float) Math.sqrt(v[0] * v[0] + v[1] * v[1] + v[2] * v[2]);
        if (len > 1e-6f) { v[0] /= len; v[1] /= len; v[2] /= len; }
    }

    private static final class Builder {
        final ArrayList<Float> verts = new ArrayList<>(4096);
        final ArrayList<Short> idx = new ArrayList<>(4096);

        private int addVert(float px, float py, float pz, float nx, float ny, float nz, float mat) {
            int id = verts.size() / 7;
            verts.add(px); verts.add(py); verts.add(pz);
            verts.add(nx); verts.add(ny); verts.add(nz);
            verts.add(mat);
            return id;
        }

        void addTriFlat(float[] p0, float[] p1, float[] p2, float[] wantN, float mat) {
            // Auto-orient CCW so dot(cross(p1-p0, p2-p0), wantN) >= 0
            float ux = p1[0] - p0[0], uy = p1[1] - p0[1], uz = p1[2] - p0[2];
            float vx = p2[0] - p0[0], vy = p2[1] - p0[1], vz = p2[2] - p0[2];
            float cx = uy * vz - uz * vy, cy = uz * vx - ux * vz, cz = ux * vy - uy * vx;
            int i0 = addVert(p0[0], p0[1], p0[2], wantN[0], wantN[1], wantN[2], mat);
            int i1 = addVert(p1[0], p1[1], p1[2], wantN[0], wantN[1], wantN[2], mat);
            int i2 = addVert(p2[0], p2[1], p2[2], wantN[0], wantN[1], wantN[2], mat);
            if (cx * wantN[0] + cy * wantN[1] + cz * wantN[2] >= 0f) {
                idx.add((short) i0); idx.add((short) i1); idx.add((short) i2);
            } else {
                idx.add((short) i0); idx.add((short) i2); idx.add((short) i1);
            }
        }

        void addQuadFlat(float[] p0, float[] p1, float[] p2, float[] p3, float[] wantN, float mat) {
            addTriFlat(p0, p1, p2, wantN, mat);
            addTriFlat(p0, p2, p3, wantN, mat);
        }

        void addQuadSmooth(float[] p0, float[] n0, float[] p1, float[] n1,
                           float[] p2, float[] n2, float[] p3, float[] n3, float mat) {
            float avgX = n0[0] + n1[0] + n2[0] + n3[0];
            float avgY = n0[1] + n1[1] + n2[1] + n3[1];
            float avgZ = n0[2] + n1[2] + n2[2] + n3[2];
            float ux = p1[0] - p0[0], uy = p1[1] - p0[1], uz = p1[2] - p0[2];
            float vx = p2[0] - p0[0], vy = p2[1] - p0[1], vz = p2[2] - p0[2];
            float cx = uy * vz - uz * vy, cy = uz * vx - ux * vz, cz = ux * vy - uy * vx;
            int i0 = addVert(p0[0], p0[1], p0[2], n0[0], n0[1], n0[2], mat);
            int i1 = addVert(p1[0], p1[1], p1[2], n1[0], n1[1], n1[2], mat);
            int i2 = addVert(p2[0], p2[1], p2[2], n2[0], n2[1], n2[2], mat);
            int i3 = addVert(p3[0], p3[1], p3[2], n3[0], n3[1], n3[2], mat);
            if (cx * avgX + cy * avgY + cz * avgZ >= 0f) {
                idx.add((short) i0); idx.add((short) i1); idx.add((short) i2);
                idx.add((short) i0); idx.add((short) i2); idx.add((short) i3);
            } else {
                idx.add((short) i0); idx.add((short) i2); idx.add((short) i1);
                idx.add((short) i0); idx.add((short) i3); idx.add((short) i2);
            }
        }

        void addBox(float cx, float cy, float cz, float sx, float sy, float sz, float mat) {
            float hx = sx * 0.5f, hy = sy * 0.5f, hz = sz * 0.5f;
            float[] p000 = {cx - hx, cy - hy, cz - hz};
            float[] p100 = {cx + hx, cy - hy, cz - hz};
            float[] p110 = {cx + hx, cy + hy, cz - hz};
            float[] p010 = {cx - hx, cy + hy, cz - hz};
            float[] p001 = {cx - hx, cy - hy, cz + hz};
            float[] p101 = {cx + hx, cy - hy, cz + hz};
            float[] p111 = {cx + hx, cy + hy, cz + hz};
            float[] p011 = {cx - hx, cy + hy, cz + hz};
            addQuadFlat(p010, p110, p111, p011, new float[]{0, 1, 0}, mat);
            addQuadFlat(p000, p001, p101, p100, new float[]{0, -1, 0}, mat);
            addQuadFlat(p001, p011, p111, p101, new float[]{0, 0, 1}, mat);
            addQuadFlat(p000, p100, p110, p010, new float[]{0, 0, -1}, mat);
            addQuadFlat(p100, p101, p111, p110, new float[]{1, 0, 0}, mat);
            addQuadFlat(p000, p010, p011, p001, new float[]{-1, 0, 0}, mat);
        }

        /** Beveled / rounded-edge box extruded with smooth chamfered vertical & top corners. */
        void addRoundedBox(float cx, float cy, float cz, float sx, float sy, float sz, float r, float mat) {
            float hx = Math.max(0.02f, sx * 0.5f - r);
            float hy = Math.max(0.02f, sy * 0.5f - r);
            float hz = Math.max(0.02f, sz * 0.5f - r);
            // 4-ring beveled shell along Y (bottom flat -> bottom bevel -> top bevel -> top flat)
            int S = 12; // rounded rectangle perimeter
            float[][] ringXZ = new float[S][2];
            float[][] ringN = new float[S][2];
            for (int k = 0; k < 4; k++) {
                float ox = (k == 0 || k == 3) ? hx : -hx;
                float oz = (k == 0 || k == 1) ? hz : -hz;
                double aStart = k * (Math.PI * 0.5) + (k == 0 ? 0 : 0);
                // Corner angles: (+,+)->0..pi/2, (-,+)->pi/2..pi, (-,-)->pi..3pi/2, (+,-)->3pi/2..2pi
                for (int c = 0; c < 3; c++) {
                    double ang = (k * 0.5 + c * 0.25) * Math.PI;
                    int idxP = k * 3 + c;
                    float dx = (float) Math.cos(ang), dz = (float) Math.sin(ang);
                    ringXZ[idxP][0] = ox + dx * r;
                    ringXZ[idxP][1] = oz + dz * r;
                    ringN[idxP][0] = dx;
                    ringN[idxP][1] = dz;
                }
            }
            float[] yVals = {cy - hy - r, cy - hy, cy + hy, cy + hy + r};
            float[] scs = {0.90f, 1.0f, 1.0f, 0.90f};
            float[] nyVals = {-0.75f, 0f, 0f, 0.75f};
            float[][][] pts = new float[4][S][3];
            float[][][] nrms = new float[4][S][3];
            for (int ri = 0; ri < 4; ri++) {
                for (int j = 0; j < S; j++) {
                    pts[ri][j][0] = cx + ringXZ[j][0] * scs[ri];
                    pts[ri][j][1] = yVals[ri];
                    pts[ri][j][2] = cz + ringXZ[j][1] * scs[ri];
                    nrms[ri][j][0] = ringN[j][0];
                    nrms[ri][j][1] = nyVals[ri];
                    nrms[ri][j][2] = ringN[j][1];
                    normalizeInPlace(nrms[ri][j]);
                }
            }
            for (int ri = 0; ri < 3; ri++) {
                for (int j = 0; j < S; j++) {
                    int jn = (j + 1) % S;
                    bQuad(pts[ri][j], nrms[ri][j], pts[ri][jn], nrms[ri][jn],
                            pts[ri + 1][jn], nrms[ri + 1][jn], pts[ri + 1][j], nrms[ri + 1][j], mat);
                }
            }
            float[] topC = {cx, yVals[3], cz}, topN = {0, 1, 0};
            float[] botC = {cx, yVals[0], cz}, botN = {0, -1, 0};
            for (int j = 0; j < S; j++) {
                int jn = (j + 1) % S;
                addTriFlat(topC, pts[3][j], pts[3][jn], topN, mat);
                addTriFlat(botC, pts[0][j], pts[0][jn], botN, mat);
            }
        }

        private void bQuad(float[] p0, float[] n0, float[] p1, float[] n1,
                           float[] p2, float[] n2, float[] p3, float[] n3, float mat) {
            addQuadSmooth(p0, n0, p1, n1, p2, n2, p3, n3, mat);
        }

        void addCylinderY(float cx, float y0, float cz, float rBot, float rTop, float h, int segs, float mat) {
            float y1 = y0 + h;
            for (int i = 0; i < segs; i++) {
                double a0 = 2.0 * Math.PI * i / segs;
                double a1 = 2.0 * Math.PI * (i + 1) / segs;
                float c0 = (float) Math.cos(a0), s0 = (float) Math.sin(a0);
                float c1 = (float) Math.cos(a1), s1 = (float) Math.sin(a1);
                float[] p00 = {cx + rBot * c0, y0, cz + rBot * s0};
                float[] p01 = {cx + rBot * c1, y0, cz + rBot * s1};
                float[] p11 = {cx + rTop * c1, y1, cz + rTop * s1};
                float[] p10 = {cx + rTop * c0, y1, cz + rTop * s0};
                float[] n0 = {c0, 0.08f, s0}, n1 = {c1, 0.08f, s1};
                normalizeInPlace(n0); normalizeInPlace(n1);
                addQuadSmooth(p00, n0, p01, n1, p11, n1, p10, n0, mat);
            }
        }

        void addSphere(float cx, float cy, float cz, float r, int lonSegs, int latSegs, float mat) {
            for (int la = 0; la < latSegs; la++) {
                double t0 = Math.PI * la / latSegs;
                double t1 = Math.PI * (la + 1) / latSegs;
                float y0 = (float) Math.cos(t0), sr0 = (float) Math.sin(t0);
                float y1 = (float) Math.cos(t1), sr1 = (float) Math.sin(t1);
                for (int lo = 0; lo < lonSegs; lo++) {
                    double p0 = 2.0 * Math.PI * lo / lonSegs;
                    double p1 = 2.0 * Math.PI * (lo + 1) / lonSegs;
                    float[] n00 = {sr0 * (float) Math.cos(p0), y0, sr0 * (float) Math.sin(p0)};
                    float[] n01 = {sr0 * (float) Math.cos(p1), y0, sr0 * (float) Math.sin(p1)};
                    float[] n11 = {sr1 * (float) Math.cos(p1), y1, sr1 * (float) Math.sin(p1)};
                    float[] n10 = {sr1 * (float) Math.cos(p0), y1, sr1 * (float) Math.sin(p0)};
                    float[] v00 = {cx + r * n00[0], cy + r * n00[1], cz + r * n00[2]};
                    float[] v01 = {cx + r * n01[0], cy + r * n01[1], cz + r * n01[2]};
                    float[] v11 = {cx + r * n11[0], cy + r * n11[1], cz + r * n11[2]};
                    float[] v10 = {cx + r * n10[0], cy + r * n10[1], cz + r * n10[2]};
                    addQuadSmooth(v00, n00, v01, n01, v11, n11, v10, n10, mat);
                }
            }
        }

        void addConeZ(float cx, float yBase, float zCenter, float hw, float h, float hl, float mat) {
            float[] apex = {cx, yBase + h, zCenter + hl * 0.4f};
            float[] b0 = {cx - hw, yBase, zCenter - hl};
            float[] b1 = {cx + hw, yBase, zCenter - hl};
            float[] b2 = {cx + hw, yBase, zCenter + hl};
            float[] b3 = {cx - hw, yBase, zCenter + hl};
            addTriFlat(apex, b0, b1, new float[]{0, 0.5f, -0.8f}, mat);
            addTriFlat(apex, b1, b2, new float[]{0.8f, 0.5f, 0}, mat);
            addTriFlat(apex, b2, b3, new float[]{0, 0.5f, 0.8f}, mat);
            addTriFlat(apex, b3, b0, new float[]{-0.8f, 0.5f, 0}, mat);
        }

        float[] toVertexArray() {
            float[] a = new float[verts.size()];
            for (int i = 0; i < a.length; i++) a[i] = verts.get(i);
            return a;
        }

        short[] toIndexArray() {
            short[] a = new short[idx.size()];
            for (int i = 0; i < a.length; i++) a[i] = idx.get(i);
            return a;
        }
    }

    private static int buildProgram(String vs, String fs) {
        int v = compile(GLES30.GL_VERTEX_SHADER, vs);
        int f = compile(GLES30.GL_FRAGMENT_SHADER, fs);
        if (v == 0 || f == 0) return 0;
        int p = GLES30.glCreateProgram();
        GLES30.glAttachShader(p, v);
        GLES30.glAttachShader(p, f);
        GLES30.glLinkProgram(p);
        int[] ok = new int[1];
        GLES30.glGetProgramiv(p, GLES30.GL_LINK_STATUS, ok, 0);
        GLES30.glDeleteShader(v);
        GLES30.glDeleteShader(f);
        if (ok[0] == 0) {
            Log.e(TAG, "Program link failed: " + GLES30.glGetProgramInfoLog(p));
            GLES30.glDeleteProgram(p);
            return 0;
        }
        return p;
    }

    private static int compile(int type, String src) {
        int s = GLES30.glCreateShader(type);
        GLES30.glShaderSource(s, src);
        GLES30.glCompileShader(s);
        int[] ok = new int[1];
        GLES30.glGetShaderiv(s, GLES30.GL_COMPILE_STATUS, ok, 0);
        if (ok[0] == 0) {
            Log.e(TAG, "Shader compile failed: " + GLES30.glGetShaderInfoLog(s));
            GLES30.glDeleteShader(s);
            return 0;
        }
        return s;
    }
}
