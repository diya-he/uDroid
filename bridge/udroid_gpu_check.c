// SPDX-License-Identifier: GPL-3.0-or-later
// Short-lived guest probe. Run under timeout before handing the display to GNOME.
#include <EGL/egl.h>
#include <EGL/eglext.h>
#include <GLES2/gl2.h>
#include <vulkan/vulkan.h>
#include <stdio.h>
#include <string.h>

#define CHECK(expr) do { if (!(expr)) { \
    fprintf(stderr, "GPU check failed: %s\n", #expr); return 1; \
} } while (0)
#define VK(expr) do { VkResult r_ = (expr); if (r_ != VK_SUCCESS) { \
    fprintf(stderr, "Vulkan error %d: %s\n", r_, #expr); return 1; \
} } while (0)

static int check_vulkan(void) {
    VkApplicationInfo app = { .sType = VK_STRUCTURE_TYPE_APPLICATION_INFO,
        .pApplicationName = "uDroid", .apiVersion = VK_API_VERSION_1_1 };
    VkInstanceCreateInfo ic = { .sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO, .pApplicationInfo = &app };
    VkInstance instance;
    VK(vkCreateInstance(&ic, NULL, &instance));
    uint32_t count = 1;
    VkPhysicalDevice gpu;
    VK(vkEnumeratePhysicalDevices(instance, &count, &gpu));
    CHECK(count == 1);
    VkPhysicalDeviceProperties prop;
    vkGetPhysicalDeviceProperties(gpu, &prop);
    printf("Vulkan %u.%u.%u | %s\n", VK_VERSION_MAJOR(prop.apiVersion),
           VK_VERSION_MINOR(prop.apiVersion), VK_VERSION_PATCH(prop.apiVersion), prop.deviceName);
    CHECK(prop.vendorID == 0x13b5 && strstr(prop.deviceName, "Venus") &&
          strstr(prop.deviceName, "Mali-G720") && prop.deviceType == VK_PHYSICAL_DEVICE_TYPE_INTEGRATED_GPU);

    VkQueueFamilyProperties families[32];
    count = 32;
    vkGetPhysicalDeviceQueueFamilyProperties(gpu, &count, families);
    uint32_t family = 0;
    while (family < count && !(families[family].queueFlags & VK_QUEUE_GRAPHICS_BIT)) family++;
    CHECK(family < count);
    float priority = 1;
    VkDeviceQueueCreateInfo qc = { .sType = VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO,
        .queueFamilyIndex = family, .queueCount = 1, .pQueuePriorities = &priority };
    VkDeviceCreateInfo dc = { .sType = VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO,
        .queueCreateInfoCount = 1, .pQueueCreateInfos = &qc };
    VkDevice device;
    VK(vkCreateDevice(gpu, &dc, NULL, &device));
    VkQueue queue;
    vkGetDeviceQueue(device, family, 0, &queue);

    const uint32_t pattern = 0x73ad0e19;
    const uint32_t bytes = 4096;
    VkBufferCreateInfo bc = { .sType = VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO,
        .size = bytes, .usage = VK_BUFFER_USAGE_TRANSFER_DST_BIT };
    VkBuffer buffer;
    VK(vkCreateBuffer(device, &bc, NULL, &buffer));
    VkMemoryRequirements req;
    VkPhysicalDeviceMemoryProperties mem;
    vkGetBufferMemoryRequirements(device, buffer, &req);
    vkGetPhysicalDeviceMemoryProperties(gpu, &mem);
    const VkMemoryPropertyFlags host = VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT;
    uint32_t type = 0;
    for (; type < mem.memoryTypeCount; ++type)
        if ((req.memoryTypeBits & (1u << type)) && (mem.memoryTypes[type].propertyFlags & host) == host) break;
    CHECK(type < mem.memoryTypeCount);
    VkMemoryAllocateInfo ma = { .sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO,
        .allocationSize = req.size, .memoryTypeIndex = type };
    VkDeviceMemory memory;
    VK(vkAllocateMemory(device, &ma, NULL, &memory));
    VK(vkBindBufferMemory(device, buffer, memory, 0));
    void *data;
    VK(vkMapMemory(device, memory, 0, bytes, 0, &data));
    memset(data, 0, bytes);
    VkCommandPoolCreateInfo pc = { .sType = VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO, .queueFamilyIndex = family };
    VkCommandPool pool;
    VK(vkCreateCommandPool(device, &pc, NULL, &pool));
    VkCommandBufferAllocateInfo ac = { .sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO,
        .commandPool = pool, .level = VK_COMMAND_BUFFER_LEVEL_PRIMARY, .commandBufferCount = 1 };
    VkCommandBuffer cmd;
    VK(vkAllocateCommandBuffers(device, &ac, &cmd));
    VkCommandBufferBeginInfo begin = { .sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO };
    VK(vkBeginCommandBuffer(cmd, &begin));
    vkCmdFillBuffer(cmd, buffer, 0, bytes, pattern);
    VkMemoryBarrier barrier = { .sType = VK_STRUCTURE_TYPE_MEMORY_BARRIER,
        .srcAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT, .dstAccessMask = VK_ACCESS_HOST_READ_BIT };
    vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_HOST_BIT,
                         0, 1, &barrier, 0, NULL, 0, NULL);
    VK(vkEndCommandBuffer(cmd));
    VkSubmitInfo sub = { .sType = VK_STRUCTURE_TYPE_SUBMIT_INFO, .commandBufferCount = 1, .pCommandBuffers = &cmd };
    VK(vkQueueSubmit(queue, 1, &sub, VK_NULL_HANDLE));
    VK(vkQueueWaitIdle(queue));
    for (unsigned j = 0; j < bytes / sizeof(uint32_t); j++) CHECK(((uint32_t *)data)[j] == pattern);
    vkUnmapMemory(device, memory);
    vkDestroyCommandPool(device, pool, NULL);
    vkDestroyBuffer(device, buffer, NULL);
    vkFreeMemory(device, memory, NULL);
    vkDestroyDevice(device, NULL);
    vkDestroyInstance(instance, NULL);
    puts("Vulkan queue + 4096-byte readback OK");
    return 0;
}

static int check_egl(void) {
    EGLDisplay display = eglGetPlatformDisplay(EGL_PLATFORM_SURFACELESS_MESA, EGL_DEFAULT_DISPLAY, NULL);
    CHECK(display != EGL_NO_DISPLAY && eglInitialize(display, NULL, NULL));
    const EGLint cfg[] = { EGL_SURFACE_TYPE, EGL_PBUFFER_BIT, EGL_RENDERABLE_TYPE, EGL_OPENGL_ES2_BIT,
        EGL_RED_SIZE, 8, EGL_GREEN_SIZE, 8, EGL_BLUE_SIZE, 8, EGL_ALPHA_SIZE, 8, EGL_NONE };
    EGLConfig config;
    EGLint n;
    CHECK(eglChooseConfig(display, cfg, &config, 1, &n) && n);
    const EGLint size[] = { EGL_WIDTH, 8, EGL_HEIGHT, 8, EGL_NONE };
    const EGLint version[] = { EGL_CONTEXT_CLIENT_VERSION, 2, EGL_NONE };
    EGLSurface surf = eglCreatePbufferSurface(display, config, size);
    EGLContext ctx = eglCreateContext(display, config, EGL_NO_CONTEXT, version);
    CHECK(surf != EGL_NO_SURFACE && ctx != EGL_NO_CONTEXT && eglMakeCurrent(display, surf, surf, ctx));
    const char *renderer = (const char *)glGetString(GL_RENDERER);
    CHECK(renderer && strstr(renderer, "zink") && strstr(renderer, "Mali-G720"));
    printf("EGL | %s | %s\n", renderer, glGetString(GL_VERSION));

    GLuint program = glCreateProgram();
    const char *src[] = {
        "attribute vec2 a; void main(){gl_Position=vec4(a,0.,1.);}",
        "precision mediump float; void main(){gl_FragColor=vec4(0.,1.,0.,1.);}"
    };
    for (int i = 0; i < 2; ++i) {
        GLuint shader = glCreateShader(i ? GL_FRAGMENT_SHADER : GL_VERTEX_SHADER);
        glShaderSource(shader, 1, &src[i], NULL);
        glCompileShader(shader);
        glAttachShader(program, shader);
        glDeleteShader(shader);
    }
    glBindAttribLocation(program, 0, "a");
    glLinkProgram(program);
    GLint linked;
    glGetProgramiv(program, GL_LINK_STATUS, &linked);
    CHECK(linked);
    glUseProgram(program);
    const GLfloat triangle[] = { -1, -1, 1, -1, -1, 1 };
    glVertexAttribPointer(0, 2, GL_FLOAT, GL_FALSE, 0, triangle);
    glEnableVertexAttribArray(0);
    glClearColor(1, 0, 0, 1);
    glClear(GL_COLOR_BUFFER_BIT);
    glDrawArrays(GL_TRIANGLES, 0, 3);
    GLubyte pixels[8][8][4];
    glReadPixels(0, 0, 8, 8, GL_RGBA, GL_UNSIGNED_BYTE, pixels);
    CHECK(glGetError() == GL_NO_ERROR);
    for (int y = 0; y < 8; ++y) {
        for (int x = 0; x < 8; ++x) {
            if (x + y == 7) continue; // Edge ownership need not be tested.
            int green = x + y < 7;
            CHECK(pixels[y][x][0] == (green ? 0 : 255) && pixels[y][x][1] == (green ? 255 : 0)
                  && pixels[y][x][2] == 0 && pixels[y][x][3] == 255);
        }
    }
    glDeleteProgram(program);
    eglMakeCurrent(display, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
    eglDestroySurface(display, surf);
    eglDestroyContext(display, ctx);
    eglTerminate(display);
    puts("Zink triangle + 56 pixel checks OK");
    return 0;
}

int main(int argc, char **argv) {
    setbuf(stdout, NULL);
    if (argc == 2 && !strcmp(argv[1], "--vulkan")) return check_vulkan();
    if (argc == 2 && !strcmp(argv[1], "--egl")) return check_egl();
    return check_vulkan() || check_egl();
}
