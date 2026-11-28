#pragma once

#include <vulkan/vulkan.h>
#include <vector>

namespace nova_vk {

  // A successful enumeration can still have no format for PQ. A failed or incomplete
  // enumeration says nothing about HDR support on this output.
  enum class surface_format_result { unknown = -1, unsupported = 0, supported = 1 };

  inline surface_format_result select_surface_format(PFN_vkGetPhysicalDeviceSurfaceFormatsKHR enumerate,
      VkPhysicalDevice gpu, VkSurfaceKHR surface, bool hdr, VkSurfaceFormatKHR &chosen) {
    uint32_t count = 0;
    if (!enumerate || enumerate(gpu, surface, &count, nullptr) != VK_SUCCESS || count == 0) {
      return surface_format_result::unknown;
    }
    std::vector<VkSurfaceFormatKHR> formats(count);
    if (enumerate(gpu, surface, &count, formats.data()) != VK_SUCCESS || count == 0) {
      return surface_format_result::unknown;
    }
    formats.resize(count);
    for (const auto &format : formats) {
      if (hdr) {
        if (format.colorSpace != VK_COLOR_SPACE_HDR10_ST2084_EXT ||
            (format.format != VK_FORMAT_A2B10G10R10_UNORM_PACK32 &&
             format.format != VK_FORMAT_A2R10G10B10_UNORM_PACK32 &&
             format.format != VK_FORMAT_R16G16B16A16_SFLOAT)) continue;
      } else if (format.format != VK_FORMAT_R8G8B8A8_UNORM && format.format != VK_FORMAT_B8G8R8A8_UNORM) {
        continue;
      }
      chosen = format;
      return surface_format_result::supported;
    }
    if (hdr) return surface_format_result::unsupported;

    // Preserve the renderer's SDR fallback when the driver has neither preferred 8-bit format.
    chosen = formats.front();
    return surface_format_result::supported;
  }

}  // namespace nova_vk
