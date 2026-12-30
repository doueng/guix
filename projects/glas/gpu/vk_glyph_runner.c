/*
 * GLAS Prototype C — Headless Vulkan 1.2 Compute Runner for `vello_glyph.spv`
 * Executes the compiled SPIR-V 1.5 glyph shader directly on Apple M1 AGX (G13G)
 * via Mesa Honeykrisp (/dev/dri/renderD128, zero Wayland/segel surface interaction),
 * prints real Honeykrisp Vulkan device limits, dispatches `vello_glyph.spv`, and reads
 * back the rendered RGBA8 framebuffer for bit-accurate comparison against CPU reference.
 */
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <vulkan/vulkan.h>
#include <unistd.h>
#include "glas_wl.h"

#define VK_CHECK(expr) do { \
    VkResult _r = (expr); \
    if (_r != VK_SUCCESS) { \
        fprintf(stderr, "Vulkan error %d at %s:%d (%s)\n", (int)_r, __FILE__, __LINE__, #expr); \
        return 1; \
    } \
} while (0)

typedef struct {
    uint32_t fb_w;
    uint32_t fb_h;
    uint32_t n_segs;
    uint32_t n_runs;
    uint32_t n_tiles;
} SceneHeader;

typedef struct {
    int32_t fb_w;
    int32_t fb_h;
    uint32_t tile_count;
    uint32_t pad;
} PushParams;

static uint64_t mono_ns(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (uint64_t)ts.tv_sec * 1000000000ULL + (uint64_t)ts.tv_nsec;
}

static uint8_t *read_file(const char *path, size_t *out_len) {
    FILE *f = fopen(path, "rb");
    if (!f) { perror(path); return NULL; }
    fseek(f, 0, SEEK_END);
    long sz = ftell(f);
    fseek(f, 0, SEEK_SET);
    if (sz <= 0) { fclose(f); return NULL; }
    uint8_t *buf = malloc((size_t)sz);
    if (!buf) { fclose(f); return NULL; }
    if (fread(buf, 1, (size_t)sz, f) != (size_t)sz) {
        free(buf); fclose(f); return NULL;
    }
    fclose(f);
    *out_len = (size_t)sz;
    return buf;
}

static uint32_t find_mem_type(const VkPhysicalDeviceMemoryProperties *mp, uint32_t bits, VkMemoryPropertyFlags req) {
    for (uint32_t i = 0; i < mp->memoryTypeCount; i++) {
        if ((bits & (1u << i)) && ((mp->memoryTypes[i].propertyFlags & req) == req)) {
            return i;
        }
    }
    return UINT32_MAX;
}

static VkResult create_host_buffer(
    VkDevice dev, const VkPhysicalDeviceMemoryProperties *mp,
    VkDeviceSize size, VkBufferUsageFlags usage,
    VkBuffer *out_buf, VkDeviceMemory *out_mem, const void *init_data, int export_dmabuf
) {
    if (size == 0) size = 64;
    VkExternalMemoryBufferCreateInfo ebci = {
        .sType = VK_STRUCTURE_TYPE_EXTERNAL_MEMORY_BUFFER_CREATE_INFO,
        .handleTypes = VK_EXTERNAL_MEMORY_HANDLE_TYPE_DMA_BUF_BIT_EXT,
    };
    VkBufferCreateInfo bci = {
        .sType = VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO,
        .pNext = export_dmabuf ? &ebci : NULL,
        .size = size,
        .usage = usage,
        .sharingMode = VK_SHARING_MODE_EXCLUSIVE,
    };
    VkResult r = vkCreateBuffer(dev, &bci, NULL, out_buf);
    if (r != VK_SUCCESS) return r;
    VkMemoryRequirements mr;
    vkGetBufferMemoryRequirements(dev, *out_buf, &mr);
    uint32_t mt = find_mem_type(mp, mr.memoryTypeBits,
        VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT);
    if (mt == UINT32_MAX) return VK_ERROR_OUT_OF_DEVICE_MEMORY;
    VkExportMemoryAllocateInfo emai = {
        .sType = VK_STRUCTURE_TYPE_EXPORT_MEMORY_ALLOCATE_INFO,
        .handleTypes = VK_EXTERNAL_MEMORY_HANDLE_TYPE_DMA_BUF_BIT_EXT,
    };
    VkMemoryAllocateInfo mai = {
        .sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO,
        .pNext = export_dmabuf ? &emai : NULL,
        .allocationSize = mr.size,
        .memoryTypeIndex = mt,
    };
    r = vkAllocateMemory(dev, &mai, NULL, out_mem);
    if (r != VK_SUCCESS) return r;
    r = vkBindBufferMemory(dev, *out_buf, *out_mem, 0);
    if (r != VK_SUCCESS) return r;
    if (init_data) {
        void *p = NULL;
        r = vkMapMemory(dev, *out_mem, 0, size, 0, &p);
        if (r != VK_SUCCESS) return r;
        memcpy(p, init_data, (size_t)size);
        vkUnmapMemory(dev, *out_mem);
    }
    return VK_SUCCESS;
}

int main(int argc, char **argv) {
    if (argc < 4) {
        fprintf(stderr, "usage: %s <vello_glyph.spv> <scene.bin> <out_rgba.bin> [--wayland [scroll_frames [win_h]]]\n", argv[0]);
        return 2;
    }
    int wayland = argc > 4 && !strcmp(argv[4], "--wayland");
    int wl_steps = (wayland && argc > 5) ? atoi(argv[5]) : 0;
    uint32_t wl_win_h = (wayland && argc > 6) ? (uint32_t)atoi(argv[6]) : 1000;
    size_t spv_len = 0, scene_len = 0;
    uint8_t *spv = read_file(argv[1], &spv_len);
    uint8_t *scene = read_file(argv[2], &scene_len);
    if (!spv || !scene || scene_len < sizeof(SceneHeader)) {
        fprintf(stderr, "Failed to read inputs\n");
        return 1;
    }

    SceneHeader hdr;
    memcpy(&hdr, scene, sizeof(hdr));
    size_t seg_bytes = (size_t)hdr.n_segs * 32u;
    size_t run_bytes = (size_t)hdr.n_runs * 80u;
    size_t tile_bytes = (size_t)hdr.n_tiles * 32u;
    if (sizeof(hdr) + seg_bytes + run_bytes + tile_bytes > scene_len) {
        fprintf(stderr, "Truncated scene binary\n");
        return 1;
    }
    const uint8_t *seg_ptr = scene + sizeof(hdr);
    const uint8_t *run_ptr = seg_ptr + seg_bytes;
    const uint8_t *tile_ptr = run_ptr + run_bytes;

    VkApplicationInfo app = {
        .sType = VK_STRUCTURE_TYPE_APPLICATION_INFO,
        .pApplicationName = "glas-vk-glyph",
        .apiVersion = VK_API_VERSION_1_2,
    };
    VkInstanceCreateInfo ici = {
        .sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO,
        .pApplicationInfo = &app,
    };
    VkInstance inst = VK_NULL_HANDLE;
    VK_CHECK(vkCreateInstance(&ici, NULL, &inst));

    uint32_t dev_count = 0;
    VK_CHECK(vkEnumeratePhysicalDevices(inst, &dev_count, NULL));
    if (dev_count == 0) {
        fprintf(stderr, "No Vulkan physical devices found\n");
        return 1;
    }
    VkPhysicalDevice phys = VK_NULL_HANDLE;
    dev_count = 1;
    VK_CHECK(vkEnumeratePhysicalDevices(inst, &dev_count, &phys));

    VkPhysicalDeviceProperties2 p2 = { .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_PROPERTIES_2 };
    VkPhysicalDeviceSubgroupProperties sg = { .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_SUBGROUP_PROPERTIES };
    VkPhysicalDeviceDriverProperties dp = { .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_DRIVER_PROPERTIES };
    p2.pNext = &sg;
    sg.pNext = &dp;
    vkGetPhysicalDeviceProperties2(phys, &p2);

    printf("[AGX GPU] device=%s | api=%u.%u.%u | driver=%s (%s)\n",
           p2.properties.deviceName,
           VK_VERSION_MAJOR(p2.properties.apiVersion),
           VK_VERSION_MINOR(p2.properties.apiVersion),
           VK_VERSION_PATCH(p2.properties.apiVersion),
           dp.driverName, dp.driverInfo);
    printf("[AGX GPU] subgroupSize=%u | maxComputeSharedMemorySize=%u B | maxWorkGroupInvocations=%u\n",
           sg.subgroupSize,
           p2.properties.limits.maxComputeSharedMemorySize,
           p2.properties.limits.maxComputeWorkGroupInvocations);

    uint32_t qf_count = 0;
    vkGetPhysicalDeviceQueueFamilyProperties(phys, &qf_count, NULL);
    VkQueueFamilyProperties *qfs = calloc(qf_count, sizeof(*qfs));
    vkGetPhysicalDeviceQueueFamilyProperties(phys, &qf_count, qfs);
    uint32_t compute_qf = UINT32_MAX;
    for (uint32_t i = 0; i < qf_count; i++) {
        if (qfs[i].queueFlags & VK_QUEUE_COMPUTE_BIT) { compute_qf = i; break; }
    }
    free(qfs);
    if (compute_qf == UINT32_MAX) { fprintf(stderr, "No compute queue\n"); return 1; }

    float prio = 1.0f;
    VkDeviceQueueCreateInfo qci = {
        .sType = VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO,
        .queueFamilyIndex = compute_qf,
        .queueCount = 1,
        .pQueuePriorities = &prio,
    };
    const char *dev_exts[2] = { "VK_KHR_external_memory_fd", "VK_EXT_external_memory_dma_buf" };
    VkDeviceCreateInfo dci = {
        .sType = VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO,
        .queueCreateInfoCount = 1,
        .pQueueCreateInfos = &qci,
        .enabledExtensionCount = wayland ? 2u : 0u,
        .ppEnabledExtensionNames = dev_exts,
    };
    VkDevice dev = VK_NULL_HANDLE;
    VK_CHECK(vkCreateDevice(phys, &dci, NULL, &dev));
    VkQueue queue = VK_NULL_HANDLE;
    vkGetDeviceQueue(dev, compute_qf, 0, &queue);

    VkPhysicalDeviceMemoryProperties mp;
    vkGetPhysicalDeviceMemoryProperties(phys, &mp);

    VkBuffer seg_buf, run_buf, tile_buf, read_buf;
    VkDeviceMemory seg_mem, run_mem, tile_mem, read_mem;
    VK_CHECK(create_host_buffer(dev, &mp, seg_bytes, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, &seg_buf, &seg_mem, seg_ptr, 0));
    VK_CHECK(create_host_buffer(dev, &mp, run_bytes, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, &run_buf, &run_mem, run_ptr, 0));
    VK_CHECK(create_host_buffer(dev, &mp, tile_bytes, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, &tile_buf, &tile_mem, tile_ptr, 0));
    VkDeviceSize fb_bytes = (VkDeviceSize)hdr.fb_w * (VkDeviceSize)hdr.fb_h * 4u;
    VK_CHECK(create_host_buffer(dev, &mp, fb_bytes, VK_BUFFER_USAGE_TRANSFER_DST_BIT, &read_buf, &read_mem, NULL, wayland));

    VkImageCreateInfo img_ci = {
        .sType = VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO,
        .imageType = VK_IMAGE_TYPE_2D,
        .format = VK_FORMAT_R8G8B8A8_UNORM,
        .extent = { hdr.fb_w, hdr.fb_h, 1 },
        .mipLevels = 1,
        .arrayLayers = 1,
        .samples = VK_SAMPLE_COUNT_1_BIT,
        .tiling = VK_IMAGE_TILING_OPTIMAL,
        .usage = VK_IMAGE_USAGE_STORAGE_BIT | VK_IMAGE_USAGE_TRANSFER_SRC_BIT,
        .sharingMode = VK_SHARING_MODE_EXCLUSIVE,
        .initialLayout = VK_IMAGE_LAYOUT_UNDEFINED,
    };
    VkImage target_img = VK_NULL_HANDLE;
    VK_CHECK(vkCreateImage(dev, &img_ci, NULL, &target_img));
    VkMemoryRequirements imr;
    vkGetImageMemoryRequirements(dev, target_img, &imr);
    uint32_t img_mt = find_mem_type(&mp, imr.memoryTypeBits, VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT);
    if (img_mt == UINT32_MAX) img_mt = find_mem_type(&mp, imr.memoryTypeBits, 0);
    VkMemoryAllocateInfo imai = {
        .sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO,
        .allocationSize = imr.size,
        .memoryTypeIndex = img_mt,
    };
    VkDeviceMemory target_mem = VK_NULL_HANDLE;
    VK_CHECK(vkAllocateMemory(dev, &imai, NULL, &target_mem));
    VK_CHECK(vkBindImageMemory(dev, target_img, target_mem, 0));

    VkImageViewCreateInfo ivci = {
        .sType = VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO,
        .image = target_img,
        .viewType = VK_IMAGE_VIEW_TYPE_2D,
        .format = VK_FORMAT_R8G8B8A8_UNORM,
        .subresourceRange = { VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1 },
    };
    VkImageView target_view = VK_NULL_HANDLE;
    VK_CHECK(vkCreateImageView(dev, &ivci, NULL, &target_view));

    VkDescriptorSetLayoutBinding bindings[4] = {
        { 0, VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, 1, VK_SHADER_STAGE_COMPUTE_BIT, NULL },
        { 1, VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, 1, VK_SHADER_STAGE_COMPUTE_BIT, NULL },
        { 2, VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, 1, VK_SHADER_STAGE_COMPUTE_BIT, NULL },
        { 3, VK_DESCRIPTOR_TYPE_STORAGE_IMAGE,  1, VK_SHADER_STAGE_COMPUTE_BIT, NULL },
    };
    VkDescriptorSetLayoutCreateInfo dslci = {
        .sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO,
        .bindingCount = 4,
        .pBindings = bindings,
    };
    VkDescriptorSetLayout dsl = VK_NULL_HANDLE;
    VK_CHECK(vkCreateDescriptorSetLayout(dev, &dslci, NULL, &dsl));

    VkPushConstantRange pcr = {
        .stageFlags = VK_SHADER_STAGE_COMPUTE_BIT,
        .offset = 0,
        .size = sizeof(PushParams),
    };
    VkPipelineLayoutCreateInfo plci = {
        .sType = VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO,
        .setLayoutCount = 1,
        .pSetLayouts = &dsl,
        .pushConstantRangeCount = 1,
        .pPushConstantRanges = &pcr,
    };
    VkPipelineLayout playout = VK_NULL_HANDLE;
    VK_CHECK(vkCreatePipelineLayout(dev, &plci, NULL, &playout));

    VkShaderModuleCreateInfo smci = {
        .sType = VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO,
        .codeSize = spv_len,
        .pCode = (const uint32_t *)spv,
    };
    VkShaderModule smod = VK_NULL_HANDLE;
    VK_CHECK(vkCreateShaderModule(dev, &smci, NULL, &smod));

    VkComputePipelineCreateInfo cpci = {
        .sType = VK_STRUCTURE_TYPE_COMPUTE_PIPELINE_CREATE_INFO,
        .stage = {
            .sType = VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO,
            .stage = VK_SHADER_STAGE_COMPUTE_BIT,
            .module = smod,
            .pName = "main",
        },
        .layout = playout,
    };
    VkPipeline pipe = VK_NULL_HANDLE;
    VK_CHECK(vkCreateComputePipelines(dev, VK_NULL_HANDLE, 1, &cpci, NULL, &pipe));

    VkDescriptorPoolSize psizes[2] = {
        { VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, 3 },
        { VK_DESCRIPTOR_TYPE_STORAGE_IMAGE,  1 },
    };
    VkDescriptorPoolCreateInfo dpci = {
        .sType = VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO,
        .maxSets = 1,
        .poolSizeCount = 2,
        .pPoolSizes = psizes,
    };
    VkDescriptorPool dpool = VK_NULL_HANDLE;
    VK_CHECK(vkCreateDescriptorPool(dev, &dpci, NULL, &dpool));

    VkDescriptorSetAllocateInfo dsai = {
        .sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO,
        .descriptorPool = dpool,
        .descriptorSetCount = 1,
        .pSetLayouts = &dsl,
    };
    VkDescriptorSet dset = VK_NULL_HANDLE;
    VK_CHECK(vkAllocateDescriptorSets(dev, &dsai, &dset));

    VkDescriptorBufferInfo dbi[3] = {
        { seg_buf,  0, seg_bytes  ? seg_bytes  : 64 },
        { run_buf,  0, run_bytes  ? run_bytes  : 64 },
        { tile_buf, 0, tile_bytes ? tile_bytes : 64 },
    };
    VkDescriptorImageInfo dii = {
        .imageView = target_view,
        .imageLayout = VK_IMAGE_LAYOUT_GENERAL,
    };
    VkWriteDescriptorSet writes[4] = {
        { VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, NULL, dset, 0, 0, 1, VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, NULL, &dbi[0], NULL },
        { VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, NULL, dset, 1, 0, 1, VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, NULL, &dbi[1], NULL },
        { VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, NULL, dset, 2, 0, 1, VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, NULL, &dbi[2], NULL },
        { VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, NULL, dset, 3, 0, 1, VK_DESCRIPTOR_TYPE_STORAGE_IMAGE,  &dii, NULL, NULL },
    };
    vkUpdateDescriptorSets(dev, 4, writes, 0, NULL);

    VkCommandPoolCreateInfo cmdpci = {
        .sType = VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO,
        .queueFamilyIndex = compute_qf,
    };
    VkCommandPool cpool = VK_NULL_HANDLE;
    VK_CHECK(vkCreateCommandPool(dev, &cmdpci, NULL, &cpool));

    VkCommandBufferAllocateInfo cbai = {
        .sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO,
        .commandPool = cpool,
        .level = VK_COMMAND_BUFFER_LEVEL_PRIMARY,
        .commandBufferCount = 1,
    };
    VkCommandBuffer cmd = VK_NULL_HANDLE;
    VK_CHECK(vkAllocateCommandBuffers(dev, &cbai, &cmd));

    VkCommandBufferBeginInfo cbbi = { .sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO };
    VK_CHECK(vkBeginCommandBuffer(cmd, &cbbi));

    VkImageMemoryBarrier to_gen = {
        .sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER,
        .srcAccessMask = 0,
        .dstAccessMask = VK_ACCESS_SHADER_WRITE_BIT,
        .oldLayout = VK_IMAGE_LAYOUT_UNDEFINED,
        .newLayout = VK_IMAGE_LAYOUT_GENERAL,
        .srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
        .dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
        .image = target_img,
        .subresourceRange = { VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1 },
    };
    vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                         0, 0, NULL, 0, NULL, 1, &to_gen);

    vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, pipe);
    vkCmdBindDescriptorSets(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, playout, 0, 1, &dset, 0, NULL);
    PushParams pp = { (int32_t)hdr.fb_w, (int32_t)hdr.fb_h, hdr.n_tiles, 0 };
    vkCmdPushConstants(cmd, playout, VK_SHADER_STAGE_COMPUTE_BIT, 0, sizeof(pp), &pp);
    vkCmdDispatch(cmd, hdr.n_tiles, 1, 1);

    VkImageMemoryBarrier to_src = {
        .sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER,
        .srcAccessMask = VK_ACCESS_SHADER_WRITE_BIT,
        .dstAccessMask = VK_ACCESS_TRANSFER_READ_BIT,
        .oldLayout = VK_IMAGE_LAYOUT_GENERAL,
        .newLayout = VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
        .srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
        .dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
        .image = target_img,
        .subresourceRange = { VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1 },
    };
    vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT,
                         0, 0, NULL, 0, NULL, 1, &to_src);

    VkBufferImageCopy bic = {
        .imageSubresource = { VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1 },
        .imageExtent = { hdr.fb_w, hdr.fb_h, 1 },
    };
    vkCmdCopyImageToBuffer(cmd, target_img, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, read_buf, 1, &bic);
    VK_CHECK(vkEndCommandBuffer(cmd));

    VkFenceCreateInfo fci = { .sType = VK_STRUCTURE_TYPE_FENCE_CREATE_INFO };
    VkFence fence = VK_NULL_HANDLE;
    VK_CHECK(vkCreateFence(dev, &fci, NULL, &fence));

    VkSubmitInfo si = {
        .sType = VK_STRUCTURE_TYPE_SUBMIT_INFO,
        .commandBufferCount = 1,
        .pCommandBuffers = &cmd,
    };

    uint64_t t0 = mono_ns();
    VK_CHECK(vkQueueSubmit(queue, 1, &si, fence));
    VK_CHECK(vkWaitForFences(dev, 1, &fence, VK_TRUE, 5000000000ULL));
    uint64_t dt_ns = mono_ns() - t0;

    printf("[AGX GPU] dispatched %u tiles (%ux%u RGBA8, %u runs, %u segs) + readback in %.1f us\n",
           hdr.n_tiles, hdr.fb_w, hdr.fb_h, hdr.n_runs, hdr.n_segs, (double)dt_ns / 1000.0);

    void *mapped = NULL;
    VK_CHECK(vkMapMemory(dev, read_mem, 0, fb_bytes, 0, &mapped));
    FILE *out = fopen(argv[3], "wb");
    if (!out) { perror(argv[3]); return 1; }
    fwrite(mapped, 1, (size_t)fb_bytes, out);
    fclose(out);
    vkUnmapMemory(dev, read_mem);

    int wl_rc = 0;
    if (wayland) {
        PFN_vkGetMemoryFdKHR get_fd = (PFN_vkGetMemoryFdKHR)vkGetDeviceProcAddr(dev, "vkGetMemoryFdKHR");
        VkMemoryGetFdInfoKHR gfi = {
            .sType = VK_STRUCTURE_TYPE_MEMORY_GET_FD_INFO_KHR,
            .memory = read_mem,
            .handleType = VK_EXTERNAL_MEMORY_HANDLE_TYPE_DMA_BUF_BIT_EXT,
        };
        int dfd = -1;
        VK_CHECK(get_fd(dev, &gfi, &dfd));
        printf("[AGX GPU] exported frame as dma-buf fd (%ux%u, stride %u)\n", hdr.fb_w, hdr.fb_h, hdr.fb_w * 4u);
        wl_rc = glas_wl_show(dfd, hdr.fb_w, hdr.fb_h, hdr.fb_w * 4u, wl_win_h, wl_steps);
        close(dfd);
    }

    vkDestroyFence(dev, fence, NULL);
    vkDestroyCommandPool(dev, cpool, NULL);
    vkDestroyDescriptorPool(dev, dpool, NULL);
    vkDestroyPipeline(dev, pipe, NULL);
    vkDestroyShaderModule(dev, smod, NULL);
    vkDestroyPipelineLayout(dev, playout, NULL);
    vkDestroyDescriptorSetLayout(dev, dsl, NULL);
    vkDestroyImageView(dev, target_view, NULL);
    vkDestroyImage(dev, target_img, NULL);
    vkFreeMemory(dev, target_mem, NULL);
    vkDestroyBuffer(dev, seg_buf, NULL); vkFreeMemory(dev, seg_mem, NULL);
    vkDestroyBuffer(dev, run_buf, NULL); vkFreeMemory(dev, run_mem, NULL);
    vkDestroyBuffer(dev, tile_buf, NULL); vkFreeMemory(dev, tile_mem, NULL);
    vkDestroyBuffer(dev, read_buf, NULL); vkFreeMemory(dev, read_mem, NULL);
    vkDestroyDevice(dev, NULL);
    vkDestroyInstance(inst, NULL);
    free(spv);
    free(scene);
    return wl_rc;
}
