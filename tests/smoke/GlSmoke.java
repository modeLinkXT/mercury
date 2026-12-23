import dev.mercury.MercuryBootstrap;
import org.lwjgl.glfw.GLFWErrorCallback;
import org.lwjgl.opengl.GL;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.nio.file.Path;

import static org.lwjgl.glfw.GLFW.*;
import static org.lwjgl.opengl.GL43C.*;

/**
 * Opens a window the way Minecraft 1.20.1 on Forge does and checks that drawing really works.
 *
 * Usage: GlSmoke mercury|apple|any
 */
public final class GlSmoke {
    private static final int SIZE = 64;
    private static final int[][] VERSIONS = {{4, 6}, {4, 5}, {4, 3}, {4, 1}, {3, 3}, {3, 2}};
    private static int failures;

    public static void main(String[] args) {
        String expected = args.length > 0 ? args[0] : "any";
        MercuryBootstrap.initialize("Smoke test", Path.of(".mercury-cache"));

        GLFWErrorCallback.createPrint(System.out).set();
        if (!glfwInit()) {
            throw new IllegalStateException("glfwInit failed");
        }
        long window = createWindow();
        glfwMakeContextCurrent(window);
        var caps = GL.createCapabilities();

        String version = glGetString(GL_VERSION);
        String renderer = glGetString(GL_RENDERER);
        System.out.println("GL_VERSION:  " + version);
        System.out.println("GL_RENDERER: " + renderer);
        System.out.println("GLSL:        " + glGetString(GL_SHADING_LANGUAGE_VERSION));

        boolean mercury = (version + " " + renderer).contains("WineMetalGL");
        if (!expected.equals("any")) {
            check("renderer is " + expected, mercury == expected.equals("mercury"));
        }

        glBindVertexArray(glGenVertexArrays());
        drawTriangle();
        transformFeedback();
        if (caps.OpenGL43) {
            computeShader();
        } else {
            System.out.println("SKIP compute shader (needs OpenGL 4.3)");
            check("OpenGL 4.3 is available", !expected.equals("mercury"));
        }

        glBindFramebuffer(GL_FRAMEBUFFER, 0);
        for (int frame = 0; frame < 120; frame++) {
            glClearColor(frame / 120f, 0.2f, 0.4f, 1f);
            glClear(GL_COLOR_BUFFER_BIT);
            glfwSwapBuffers(window);
            glfwPollEvents();
        }
        check("120 frames presented without a GL error", glGetError() == GL_NO_ERROR);

        glfwDestroyWindow(window);
        glfwTerminate();
        System.out.println(failures == 0 ? "RESULT: OK" : "RESULT: " + failures + " failed");
        System.exit(failures == 0 ? 0 : 1);
    }

    private static long createWindow() {
        for (int[] v : VERSIONS) {
            glfwDefaultWindowHints();
            glfwWindowHint(GLFW_CONTEXT_VERSION_MAJOR, v[0]);
            glfwWindowHint(GLFW_CONTEXT_VERSION_MINOR, v[1]);
            glfwWindowHint(GLFW_OPENGL_PROFILE, GLFW_OPENGL_CORE_PROFILE);
            glfwWindowHint(GLFW_OPENGL_FORWARD_COMPAT, GLFW_TRUE);
            glfwWindowHint(GLFW_VISIBLE, Boolean.getBoolean("smoke.hidden") ? GLFW_FALSE : GLFW_TRUE);
            long window = glfwCreateWindow(640, 360, "Mercury smoke test", MemoryUtil.NULL, MemoryUtil.NULL);
            if (window != MemoryUtil.NULL) {
                System.out.println("Window created with OpenGL " + v[0] + "." + v[1] + " requested");
                return window;
            }
        }
        throw new IllegalStateException("No OpenGL window could be created");
    }

    private static void drawTriangle() {
        int texture = glGenTextures();
        glBindTexture(GL_TEXTURE_2D, texture);
        glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA8, SIZE, SIZE, 0, GL_RGBA, GL_UNSIGNED_BYTE, MemoryUtil.NULL);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
        glBindFramebuffer(GL_FRAMEBUFFER, glGenFramebuffers());
        glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, texture, 0);
        check("framebuffer is complete", glCheckFramebufferStatus(GL_FRAMEBUFFER) == GL_FRAMEBUFFER_COMPLETE);

        glViewport(0, 0, SIZE, SIZE);
        glClearColor(1f, 0f, 0f, 1f);
        glClear(GL_COLOR_BUFFER_BIT);
        glUseProgram(link(program(
            GL_VERTEX_SHADER, """
                #version 150 core
                void main() {
                    vec2 p[3] = vec2[3](vec2(-0.5, -0.5), vec2(0.5, -0.5), vec2(0.0, 0.5));
                    gl_Position = vec4(p[gl_VertexID], 0.0, 1.0);
                }
                """,
            GL_FRAGMENT_SHADER, """
                #version 150 core
                out vec4 color;
                void main() { color = vec4(0.0, 1.0, 0.0, 1.0); }
                """)));
        glDrawArrays(GL_TRIANGLES, 0, 3);

        ByteBuffer pixels = MemoryUtil.memAlloc(SIZE * SIZE * 4);
        glReadPixels(0, 0, SIZE, SIZE, GL_RGBA, GL_UNSIGNED_BYTE, pixels);
        int center = pixels.getInt((SIZE / 2 * SIZE + SIZE / 2) * 4);
        int corner = pixels.getInt(0);
        MemoryUtil.memFree(pixels);
        // Native order is little-endian on every platform this runs on: 0xAABBGGRR.
        check(String.format("triangle is green on red (center %08x, corner %08x)", center, corner),
            center == 0xff00ff00 && corner == 0xff0000ff);
        check("no GL error after drawing", glGetError() == GL_NO_ERROR);
    }

    /** Some animated mobs are skinned with transform feedback, so capture vertices and read them back. */
    private static void transformFeedback() {
        int program = program(GL_VERTEX_SHADER, """
            #version 150 core
            out float value;
            void main() { value = float(gl_VertexID) * 2.0 + 1.0; gl_Position = vec4(0.0); }
            """);
        glTransformFeedbackVaryings(program, "value", GL_INTERLEAVED_ATTRIBS);
        glUseProgram(link(program));

        glBindBufferBase(GL_TRANSFORM_FEEDBACK_BUFFER, 0, glGenBuffers());
        glBufferData(GL_TRANSFORM_FEEDBACK_BUFFER, 4 * Float.BYTES, GL_DYNAMIC_READ);
        glEnable(GL_RASTERIZER_DISCARD);
        glBeginTransformFeedback(GL_POINTS);
        glDrawArrays(GL_POINTS, 0, 4);
        glEndTransformFeedback();
        glDisable(GL_RASTERIZER_DISCARD);

        float[] out = new float[4];
        glGetBufferSubData(GL_TRANSFORM_FEEDBACK_BUFFER, 0, out);
        check("transform feedback " + java.util.Arrays.toString(out),
            java.util.Arrays.equals(out, new float[] {1f, 3f, 5f, 7f}));
        check("no GL error after transform feedback", glGetError() == GL_NO_ERROR);
    }

    /** Compute shaders and storage buffers are what Apple's OpenGL 4.1 does not have. */
    private static void computeShader() {
        glUseProgram(link(program(GL_COMPUTE_SHADER, """
            #version 430 core
            layout(local_size_x = 4) in;
            layout(std430, binding = 0) buffer Data { int values[]; };
            void main() { values[gl_GlobalInvocationID.x] = values[gl_GlobalInvocationID.x] * 3 + 1; }
            """)));
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 0, glGenBuffers());
        glBufferData(GL_SHADER_STORAGE_BUFFER, new int[] {0, 1, 2, 3}, GL_DYNAMIC_DRAW);
        glDispatchCompute(1, 1, 1);
        glMemoryBarrier(GL_SHADER_STORAGE_BARRIER_BIT | GL_BUFFER_UPDATE_BARRIER_BIT);

        int[] out = new int[4];
        glGetBufferSubData(GL_SHADER_STORAGE_BUFFER, 0, out);
        check("compute shader " + java.util.Arrays.toString(out),
            java.util.Arrays.equals(out, new int[] {1, 4, 7, 10}));
        check("no GL error after compute", glGetError() == GL_NO_ERROR);
    }

    private static int program(Object... stages) {
        int program = glCreateProgram();
        for (int i = 0; i < stages.length; i += 2) {
            int shader = glCreateShader((Integer) stages[i]);
            glShaderSource(shader, (String) stages[i + 1]);
            glCompileShader(shader);
            if (glGetShaderi(shader, GL_COMPILE_STATUS) == GL_FALSE) {
                check("shader compiles: " + glGetShaderInfoLog(shader), false);
            }
            glAttachShader(program, shader);
        }
        return program;
    }

    private static int link(int program) {
        glLinkProgram(program);
        if (glGetProgrami(program, GL_LINK_STATUS) == GL_FALSE) {
            check("program links: " + glGetProgramInfoLog(program), false);
        }
        return program;
    }

    private static void check(String what, boolean ok) {
        System.out.println((ok ? "PASS " : "FAIL ") + what);
        if (!ok) {
            failures++;
        }
    }
}
