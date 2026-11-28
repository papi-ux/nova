#include "pyrowave_surface_format.h"

#include <algorithm>
#include <cassert>
#include <cstdio>

using nova_vk::surface_format_result;
static std::vector<VkSurfaceFormatKHR> formats;
static VkResult count_status = VK_SUCCESS, list_status = VK_SUCCESS;
static uint32_t returned_count;

static VkResult VKAPI_CALL enumerate(VkPhysicalDevice, VkSurfaceKHR, uint32_t *count, VkSurfaceFormatKHR *out) {
  if (!out) {
    *count = static_cast<uint32_t>(formats.size());
    return count_status;
  }
  assert(*count == formats.size());
  std::copy(formats.begin(), formats.end(), out);
  *count = returned_count;
  return list_status;
}

int main() {
  VkSurfaceFormatKHR chosen = {};
  auto query = [&](bool hdr) {
    return nova_vk::select_surface_format(enumerate, VK_NULL_HANDLE, VK_NULL_HANDLE, hdr, chosen);
  };
  assert(query(true) == surface_format_result::unknown);
  formats = {{VK_FORMAT_A2B10G10R10_UNORM_PACK32, VK_COLOR_SPACE_SRGB_NONLINEAR_KHR},
             {VK_FORMAT_R8G8B8A8_UNORM, VK_COLOR_SPACE_HDR10_ST2084_EXT}};
  returned_count = formats.size();
  assert(query(true) == surface_format_result::unsupported);  // Both halves must be on the same pair.
  assert(query(false) == surface_format_result::supported && chosen.format == VK_FORMAT_R8G8B8A8_UNORM);

  for (auto format : {VK_FORMAT_A2B10G10R10_UNORM_PACK32, VK_FORMAT_A2R10G10B10_UNORM_PACK32, VK_FORMAT_R16G16B16A16_SFLOAT}) {
    formats.push_back({format, VK_COLOR_SPACE_HDR10_ST2084_EXT});
    returned_count = formats.size();
    assert(query(true) == surface_format_result::supported && chosen.format == format &&
           chosen.colorSpace == VK_COLOR_SPACE_HDR10_ST2084_EXT);
    --returned_count;
    assert(query(true) == surface_format_result::unsupported);  // The output changed between calls.
    formats.pop_back();
  }
  count_status = VK_ERROR_SURFACE_LOST_KHR;
  assert(query(true) == surface_format_result::unknown);
  count_status = VK_SUCCESS;
  list_status = VK_INCOMPLETE;
  assert(query(true) == surface_format_result::unknown);
  list_status = VK_SUCCESS;
  returned_count = 0;
  assert(query(true) == surface_format_result::unknown);
  std::puts("all surface format cases passed");
}
