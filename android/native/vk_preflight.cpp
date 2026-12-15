// dual-dxvk-v2 preflight for Shadow of the Tomb Raider Android.
//
// libvkpreflight.so is deliberately tiny: no SDL, no DXVK, no game code,
// Vulkan headers only, and every Vulkan entry point comes from the
// imported driver's own vkGetInstanceProcAddr. It is loaded before any
// game library so Java can still choose the backend:
//
//   imported custom driver passes  -> libmain.so   (DXVK 3.2.1)
//   anything else / any failure    -> libmain19.so (DXVK-Native 1.9.2b)
//
// Why: CI #119 crashed on an imported Turnip without
// VK_KHR_load_store_op_none -- DXVK 3.2.1 rejected the only adapter,
// CreateDXGIFactory got no adapters, and the game died on a null
// dereference instead of falling back. A driver that does support
// everything renders modern DXVK fine, so this probe must pass it
// unchanged and only divert drivers DXVK itself would reject.
// System/Auto/bundled drivers are never probed (Java only calls this
// for an imported custom driver).
//
// The required list below is transcribed from the pinned DXVK 3.2.1
// (83247ae03db742faee609d31619a86dcdbfe0a3e)
// src/dxvk/dxvk_device_info.cpp getFeatureList() +
// checkDeviceCompatibility(): 53 required feature/extension entries
// (22 core + 2 Vulkan 1.1 + 14 Vulkan 1.2 + 8 Vulkan 1.3 bits, plus
// depthClipEnable, robustBufferAccess2, nullDescriptor,
// khrLoadStoreOpNone, maintenance5, maintenance6, khrSwapchain),
// Vulkan >= 1.3 (DxvkVulkanApiVersion), a GRAPHICS|COMPUTE queue
// family, and maxPushConstantsSize >= 256 (MaxTotalPushDataSize;
// DXVK waives that only when descriptor heap is enabled, which it
// never enables on Turnip/Qualcomm, so 256 is required here).
// VK_KHR_surface + VK_KHR_android_surface are added on top because
// presentation needs them even though DXVK's device check does not.
// Load/store-op-none is accepted in KHR or EXT form (reported as
// load-store=khr|ext); pinned upstream names only the KHR extension,
// so the EXT form relies on the alias in our DXVK build.
// RE-AUDIT THIS FILE against dxvk_device_info.cpp whenever the DXVK
// pin in tools/fetch_deps.sh changes.
//
// The custom-driver open mirrors android/native/vk_driver.cpp exactly
// (adrenotools with the same arguments, direct dlopen fallback), and a
// successfully opened handle is NEVER dlclose'd: vk_driver.cpp in
// whichever game library loads next borrows the same
// vkGetInstanceProcAddr through sottr_vk_preflight_gipa(), pass or
// fallback, instead of re-opening the driver.
#include <android/log.h>
#include <dlfcn.h>
#include <jni.h>

#include <chrono>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <mutex>
#include <string>
#include <vector>

#include <vulkan/vulkan.h>
#ifdef SOTTR_ADRENOTOOLS
#include <adrenotools/driver.h>
#endif

namespace {

struct OpenedDriver {
    std::string dir;   // normalized: no trailing slash
    std::string lib;
    void* handle = nullptr;
    void* gipa = nullptr;
};

std::mutex g_mutex;
std::vector<OpenedDriver> g_drivers;
// Handles that opened but had no vkGetInstanceProcAddr: kept, not
// cached as usable, and not dlclose'd (unloading a Vulkan driver
// mid-process is exactly what this file exists to avoid).
std::vector<void*> g_keptHandles;

std::string normalizeDir(const std::string& dir) {
    std::string out = dir;
    while (out.size() > 1 && out.back() == '/') out.pop_back();
    return out;
}

std::string jstringToString(JNIEnv* env, jstring value) {
    if (!value) return {};
    const char* chars = env->GetStringUTFChars(value, nullptr);
    if (!chars) return {};
    std::string out(chars);
    env->ReleaseStringUTFChars(value, chars);
    return out;
}

// Device names go into a single log line inside '...': no quotes, no
// control characters, bounded length.
std::string sanitizeDeviceName(const char* name) {
    std::string out;
    for (const char* p = name; p && *p && out.size() < 80; ++p) {
        unsigned char c = static_cast<unsigned char>(*p);
        out.push_back(c < 0x20 || c == 0x7f || c == '\'' ? ' ' : *p);
    }
    while (!out.empty() && out.back() == ' ') out.pop_back();
    return out;
}

using Clock = std::chrono::steady_clock;

// Single line, < 1500 chars:
// dual-dxvk-v2 preflight=pass|fallback backend=... load-store=khr|ext|none
//   api=X.Y.Z device='<name>' missing=none|a,b,c reason=<token> elapsed-ms=N
// A pathological missing list (e.g. a Vulkan 1.0 device missing almost
// everything) is truncated with a trailing +N-more entry, never wrapped.
std::string makeLine(bool pass, const std::string& loadStore, uint32_t apiVersion,
                     const std::string& device, const std::vector<std::string>& missing,
                     const char* reason, Clock::time_point start) {
    long long elapsed = std::chrono::duration_cast<std::chrono::milliseconds>(
        Clock::now() - start).count();
    char head[320];
    std::snprintf(head, sizeof(head),
        "dual-dxvk-v2 preflight=%s backend=%s load-store=%s api=%u.%u.%u device='%s' missing=",
        pass ? "pass" : "fallback",
        pass ? "dxvk-3.2.1" : "dxvk-native-1.9",
        loadStore.c_str(),
        VK_API_VERSION_MAJOR(apiVersion), VK_API_VERSION_MINOR(apiVersion),
        VK_API_VERSION_PATCH(apiVersion), device.c_str());
    char tail[160];
    std::snprintf(tail, sizeof(tail), " reason=%s elapsed-ms=%lld", reason, elapsed);

    std::string list;
    if (missing.empty()) {
        list = "none";
    } else {
        // Budget for the list, reserving room for a possible ",+NN-more".
        size_t budget = 1499 - std::strlen(head) - std::strlen(tail);
        size_t used = 0;
        for (size_t i = 0; i < missing.size(); ++i) {
            size_t need = missing[i].size() + (i ? 1 : 0);
            bool last = i + 1 == missing.size();
            if (used + need + (last ? 0 : 10) > budget) {
                char more[32];
                std::snprintf(more, sizeof(more), "%s+%zu-more", list.empty() ? "" : ",",
                              missing.size() - i);
                list += more;
                break;
            }
            if (i) list += ',';
            list += missing[i];
            used += need;
        }
    }
    return std::string(head) + list + tail;
}

bool hasExtension(const std::vector<VkExtensionProperties>& extensions, const char* name) {
    for (const auto& e : extensions)
        if (std::strcmp(e.extensionName, name) == 0) return true;
    return false;
}

// Enumerate with the usual count-then-fill dance, retrying if the
// driver reports more entries on the second call.
template <typename T, typename Fn>
bool enumerateAll(Fn&& fn, std::vector<T>& out) {
    for (int attempt = 0; attempt < 3; ++attempt) {
        uint32_t count = 0;
        if (fn(&count, nullptr) != VK_SUCCESS) return false;
        out.assign(count, T{});
        if (!count) return true;
        VkResult result = fn(&count, out.data());
        if (result == VK_SUCCESS) {
            out.resize(count);
            return true;
        }
        if (result != VK_INCOMPLETE) return false;
    }
    return false;
}

// Open the imported driver exactly like vk_driver.cpp's custom path.
// Caller holds g_mutex. Returns the borrowed vkGetInstanceProcAddr, or
// nullptr on failure (failures are not cached, so a later call retries).
void* openCustomDriver(const std::string& tempDir, const std::string& mesaCacheDir,
                       const std::string& driverDir, const std::string& driverLib) {
    const std::string dir = normalizeDir(driverDir);
    for (const auto& d : g_drivers)
        if (d.dir == dir && d.lib == driverLib) return d.gipa;

    // Same cache environment the game sets, before the driver loads,
    // and never overriding a value that is already there.
    if (!mesaCacheDir.empty()) {
        setenv("MESA_SHADER_CACHE_DIR", mesaCacheDir.c_str(), 0);
        setenv("XDG_CACHE_HOME", mesaCacheDir.c_str(), 0);
    }

    std::string drvDir = driverDir;
    if (!drvDir.empty() && drvDir.back() != '/') drvDir += '/';

    void* handle = nullptr;
#ifdef SOTTR_ADRENOTOOLS
    Dl_info dli{};
    if (dladdr(reinterpret_cast<const void*>(&openCustomDriver), &dli) && dli.dli_fname) {
        std::string hooks(dli.dli_fname);
        auto slash = hooks.rfind('/');
        if (slash != std::string::npos) {
            hooks.resize(slash + 1);
            handle = adrenotools_open_libvulkan(RTLD_NOW, ADRENOTOOLS_DRIVER_CUSTOM,
                tempDir.empty() ? nullptr : tempDir.c_str(), hooks.c_str(),
                drvDir.c_str(), driverLib.c_str(), nullptr, nullptr);
        }
    }
#else
    (void)tempDir;  // direct dlopen only without libadrenotools
#endif
    if (!handle) {
        std::string fullPath = drvDir + driverLib;
        handle = dlopen(fullPath.c_str(), RTLD_NOW | RTLD_LOCAL);
    }
    if (!handle) return nullptr;

    void* gipa = dlsym(handle, "vkGetInstanceProcAddr");
    if (!gipa) {
        g_keptHandles.push_back(handle);
        return nullptr;
    }
    g_drivers.push_back(OpenedDriver{dir, driverLib, handle, gipa});
    return gipa;
}

struct Candidate {
    uint32_t apiVersion = 0;
    std::string device;
    std::string loadStore = "none";
    std::vector<std::string> missing;
};

struct InstanceFunctions {
    PFN_vkEnumeratePhysicalDevices enumeratePhysicalDevices = nullptr;
    PFN_vkGetPhysicalDeviceProperties getProperties = nullptr;
    PFN_vkGetPhysicalDeviceFeatures2 getFeatures2 = nullptr;
    PFN_vkEnumerateDeviceExtensionProperties enumerateDeviceExtensions = nullptr;
    PFN_vkGetPhysicalDeviceQueueFamilyProperties getQueueFamilies = nullptr;
    PFN_vkDestroyInstance destroyInstance = nullptr;
};

Candidate evaluateDevice(const InstanceFunctions& fn, VkPhysicalDevice device,
                         const VkPhysicalDeviceProperties& props) {
    Candidate out;
    out.apiVersion = props.apiVersion;
    out.device = sanitizeDeviceName(props.deviceName);
    std::vector<std::string>& missing = out.missing;

    if (props.apiVersion < VK_API_VERSION_1_3) missing.emplace_back("vulkan-1.3");

    uint32_t queueCount = 0;
    fn.getQueueFamilies(device, &queueCount, nullptr);
    std::vector<VkQueueFamilyProperties> queues(queueCount);
    if (queueCount) fn.getQueueFamilies(device, &queueCount, queues.data());
    queues.resize(queueCount);
    bool graphicsCompute = false;
    for (const auto& q : queues) {
        if (q.queueCount > 0 &&
            (q.queueFlags & (VK_QUEUE_GRAPHICS_BIT | VK_QUEUE_COMPUTE_BIT)) ==
                (VK_QUEUE_GRAPHICS_BIT | VK_QUEUE_COMPUTE_BIT))
            graphicsCompute = true;
    }
    if (!graphicsCompute) missing.emplace_back("graphics-compute-queue");

    if (props.limits.maxPushConstantsSize < 256)
        missing.emplace_back("maxPushConstantsSize>=256");

    std::vector<VkExtensionProperties> extensions;
    if (!enumerateAll([&](uint32_t* count, VkExtensionProperties* data) {
            return fn.enumerateDeviceExtensions(device, nullptr, count, data);
        }, extensions))
        extensions.clear();

    // String literals on purpose: the names must not depend on how new
    // the Vulkan headers at build time are.
    const bool hasDepthClip = hasExtension(extensions, "VK_EXT_depth_clip_enable");
    const bool hasRobustness2 = hasExtension(extensions, "VK_EXT_robustness2");
    const bool hasLoadStoreKhr = hasExtension(extensions, "VK_KHR_load_store_op_none");
    const bool hasLoadStoreExt = hasExtension(extensions, "VK_EXT_load_store_op_none");
    const bool hasMaintenance5 = hasExtension(extensions, "VK_KHR_maintenance5");
    const bool hasMaintenance6 = hasExtension(extensions, "VK_KHR_maintenance6");
    const bool hasSwapchain = hasExtension(extensions, "VK_KHR_swapchain");
    out.loadStore = hasLoadStoreKhr ? "khr" : hasLoadStoreExt ? "ext" : "none";

    VkPhysicalDeviceFeatures2 features{};
    features.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FEATURES_2;
    VkPhysicalDeviceVulkan11Features vk11{};
    vk11.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_1_FEATURES;
    VkPhysicalDeviceVulkan12Features vk12{};
    vk12.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_2_FEATURES;
    VkPhysicalDeviceVulkan13Features vk13{};
    vk13.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_3_FEATURES;
    VkPhysicalDeviceDepthClipEnableFeaturesEXT depthClip{};
    depthClip.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_DEPTH_CLIP_ENABLE_FEATURES_EXT;
    VkPhysicalDeviceRobustness2FeaturesEXT robustness2{};
    robustness2.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_ROBUSTNESS_2_FEATURES_EXT;
    VkPhysicalDeviceMaintenance5FeaturesKHR maintenance5{};
    maintenance5.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_MAINTENANCE_5_FEATURES_KHR;
    VkPhysicalDeviceMaintenance6FeaturesKHR maintenance6{};
    maintenance6.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_MAINTENANCE_6_FEATURES_KHR;

    // Chain a version struct only when the device reports that version
    // and an extension struct only when the extension is present;
    // anything unchained stays zero and is reported missing below.
    void** tail = &features.pNext;
    auto chain = [&tail](void* structure) {
        *tail = structure;
        // VkBaseOutStructure::pNext is typed, the feature structs'
        // pNext members are void*: go through void** for both.
        tail = reinterpret_cast<void**>(
            &static_cast<VkBaseOutStructure*>(structure)->pNext);
    };
    if (props.apiVersion >= VK_API_VERSION_1_1) chain(&vk11);
    if (props.apiVersion >= VK_API_VERSION_1_2) chain(&vk12);
    if (props.apiVersion >= VK_API_VERSION_1_3) chain(&vk13);
    if (hasDepthClip) chain(&depthClip);
    if (hasRobustness2) chain(&robustness2);
    if (hasMaintenance5) chain(&maintenance5);
    if (hasMaintenance6) chain(&maintenance6);
    fn.getFeatures2(device, &features);

    // The 53 required entries, in DXVK's getFeatureList() order, with
    // DXVK's readable names. An absent extension is reported by its
    // extension name instead of by each bit it would have carried.
#define SOTTR_REQ(structure, field) \
    do { if (!(structure).field) missing.emplace_back(#field); } while (0)
    const VkPhysicalDeviceFeatures& core = features.features;
    SOTTR_REQ(core, depthBiasClamp);
    SOTTR_REQ(core, depthClamp);
    SOTTR_REQ(core, dualSrcBlend);
    SOTTR_REQ(core, fillModeNonSolid);
    SOTTR_REQ(core, fragmentStoresAndAtomics);
    SOTTR_REQ(core, fullDrawIndexUint32);
    SOTTR_REQ(core, geometryShader);
    SOTTR_REQ(core, imageCubeArray);
    SOTTR_REQ(core, independentBlend);
    SOTTR_REQ(core, multiDrawIndirect);
    SOTTR_REQ(core, multiViewport);
    SOTTR_REQ(core, occlusionQueryPrecise);
    SOTTR_REQ(core, robustBufferAccess);
    SOTTR_REQ(core, sampleRateShading);
    SOTTR_REQ(core, samplerAnisotropy);
    SOTTR_REQ(core, shaderClipDistance);
    SOTTR_REQ(core, shaderCullDistance);
    SOTTR_REQ(core, shaderImageGatherExtended);
    SOTTR_REQ(core, shaderInt16);
    SOTTR_REQ(core, shaderInt64);
    SOTTR_REQ(core, shaderSampledImageArrayDynamicIndexing);
    SOTTR_REQ(core, textureCompressionBC);

    SOTTR_REQ(vk11, shaderDrawParameters);
    SOTTR_REQ(vk11, storageBuffer16BitAccess);

    SOTTR_REQ(vk12, bufferDeviceAddress);
    SOTTR_REQ(vk12, descriptorIndexing);
    SOTTR_REQ(vk12, storageBuffer8BitAccess);
    SOTTR_REQ(vk12, descriptorBindingSampledImageUpdateAfterBind);
    SOTTR_REQ(vk12, descriptorBindingUpdateUnusedWhilePending);
    SOTTR_REQ(vk12, descriptorBindingPartiallyBound);
    SOTTR_REQ(vk12, hostQueryReset);
    SOTTR_REQ(vk12, runtimeDescriptorArray);
    SOTTR_REQ(vk12, samplerMirrorClampToEdge);
    SOTTR_REQ(vk12, scalarBlockLayout);
    SOTTR_REQ(vk12, shaderInt8);
    SOTTR_REQ(vk12, timelineSemaphore);
    SOTTR_REQ(vk12, uniformBufferStandardLayout);
    SOTTR_REQ(vk12, vulkanMemoryModel);

    SOTTR_REQ(vk13, inlineUniformBlock);
    SOTTR_REQ(vk13, computeFullSubgroups);
    SOTTR_REQ(vk13, dynamicRendering);
    SOTTR_REQ(vk13, maintenance4);
    SOTTR_REQ(vk13, shaderDemoteToHelperInvocation);
    SOTTR_REQ(vk13, shaderZeroInitializeWorkgroupMemory);
    SOTTR_REQ(vk13, subgroupSizeControl);
    SOTTR_REQ(vk13, synchronization2);
#undef SOTTR_REQ

    if (!hasDepthClip) missing.emplace_back("VK_EXT_depth_clip_enable");
    else if (!depthClip.depthClipEnable) missing.emplace_back("depthClipEnable");

    if (!hasRobustness2) {
        missing.emplace_back("VK_EXT_robustness2");
    } else {
        if (!robustness2.robustBufferAccess2) missing.emplace_back("robustBufferAccess2");
        if (!robustness2.nullDescriptor) missing.emplace_back("nullDescriptor");
    }

    if (!hasLoadStoreKhr && !hasLoadStoreExt)
        missing.emplace_back("VK_KHR_load_store_op_none");

    if (!hasMaintenance5) missing.emplace_back("VK_KHR_maintenance5");
    else if (!maintenance5.maintenance5) missing.emplace_back("maintenance5");

    if (!hasMaintenance6) missing.emplace_back("VK_KHR_maintenance6");
    else if (!maintenance6.maintenance6) missing.emplace_back("maintenance6");

    if (!hasSwapchain) missing.emplace_back("VK_KHR_swapchain");

    return out;
}

std::string runPreflight(const std::string& tempDir, const std::string& mesaCacheDir,
                         const std::string& driverDir, const std::string& driverLib,
                         bool& pass, Clock::time_point start) {
    pass = false;
    auto early = [&](const std::vector<std::string>& missing, const char* reason) {
        return makeLine(false, "none", 0, "", missing, reason, start);
    };
    if (driverDir.empty() || driverLib.empty())
        return early({"unknown"}, "bad-args");

    void* gipaRaw = openCustomDriver(tempDir, mesaCacheDir, driverDir, driverLib);
    if (!gipaRaw) return early({"unknown"}, "driver-open-failed");
    auto gipa = reinterpret_cast<PFN_vkGetInstanceProcAddr>(gipaRaw);

    auto enumerateInstanceExtensions =
        reinterpret_cast<PFN_vkEnumerateInstanceExtensionProperties>(
            gipa(VK_NULL_HANDLE, "vkEnumerateInstanceExtensionProperties"));
    auto createInstance = reinterpret_cast<PFN_vkCreateInstance>(
        gipa(VK_NULL_HANDLE, "vkCreateInstance"));
    if (!enumerateInstanceExtensions || !createInstance)
        return early({"unknown"}, "missing-functions");

    std::vector<VkExtensionProperties> instanceExtensions;
    if (!enumerateAll([&](uint32_t* count, VkExtensionProperties* data) {
            return enumerateInstanceExtensions(nullptr, count, data);
        }, instanceExtensions))
        return early({"unknown"}, "enumerate-failed");
    std::vector<std::string> missingInstance;
    for (const char* name : {"VK_KHR_surface", "VK_KHR_android_surface"})
        if (!hasExtension(instanceExtensions, name)) missingInstance.emplace_back(name);
    if (!missingInstance.empty())
        return early(missingInstance, "missing-instance-extension");

    VkApplicationInfo app{};
    app.sType = VK_STRUCTURE_TYPE_APPLICATION_INFO;
    app.pApplicationName = "SOTTR DXVK preflight";
    app.apiVersion = VK_API_VERSION_1_3;
    VkInstanceCreateInfo ici{};
    ici.sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO;
    ici.pApplicationInfo = &app;
    VkInstance instance = VK_NULL_HANDLE;
    if (createInstance(&ici, nullptr, &instance) != VK_SUCCESS || !instance)
        return early({"unknown"}, "instance-create-failed");

    InstanceFunctions fn;
    fn.enumeratePhysicalDevices = reinterpret_cast<PFN_vkEnumeratePhysicalDevices>(
        gipa(instance, "vkEnumeratePhysicalDevices"));
    fn.getProperties = reinterpret_cast<PFN_vkGetPhysicalDeviceProperties>(
        gipa(instance, "vkGetPhysicalDeviceProperties"));
    fn.getFeatures2 = reinterpret_cast<PFN_vkGetPhysicalDeviceFeatures2>(
        gipa(instance, "vkGetPhysicalDeviceFeatures2"));
    if (!fn.getFeatures2)
        fn.getFeatures2 = reinterpret_cast<PFN_vkGetPhysicalDeviceFeatures2>(
            gipa(instance, "vkGetPhysicalDeviceFeatures2KHR"));
    fn.enumerateDeviceExtensions = reinterpret_cast<PFN_vkEnumerateDeviceExtensionProperties>(
        gipa(instance, "vkEnumerateDeviceExtensionProperties"));
    fn.getQueueFamilies = reinterpret_cast<PFN_vkGetPhysicalDeviceQueueFamilyProperties>(
        gipa(instance, "vkGetPhysicalDeviceQueueFamilyProperties"));
    fn.destroyInstance = reinterpret_cast<PFN_vkDestroyInstance>(
        gipa(instance, "vkDestroyInstance"));

    std::string line;
    if (!fn.enumeratePhysicalDevices || !fn.getProperties || !fn.getFeatures2 ||
        !fn.enumerateDeviceExtensions || !fn.getQueueFamilies) {
        line = early({"unknown"}, "missing-functions");
    } else {
        std::vector<VkPhysicalDevice> devices;
        if (!enumerateAll([&](uint32_t* count, VkPhysicalDevice* data) {
                return fn.enumeratePhysicalDevices(instance, count, data);
            }, devices)) {
            line = early({"unknown"}, "enumerate-failed");
        } else if (devices.empty()) {
            line = early({"unknown"}, "no-devices");
        } else {
            struct DeviceProps {
                VkPhysicalDevice device;
                VkPhysicalDeviceProperties props;
            };
            std::vector<DeviceProps> all;
            for (VkPhysicalDevice device : devices) {
                if (!device) continue;
                DeviceProps entry{device, VkPhysicalDeviceProperties{}};
                fn.getProperties(device, &entry.props);
                all.push_back(entry);
            }
            // A software CPU device must not rescue (or sink) a real
            // GPU: judge non-CPU devices when there are any.
            std::vector<DeviceProps> candidates;
            for (const auto& entry : all)
                if (entry.props.deviceType != VK_PHYSICAL_DEVICE_TYPE_CPU)
                    candidates.push_back(entry);
            if (candidates.empty()) candidates = all;

            bool haveBest = false;
            Candidate best;
            for (const auto& entry : candidates) {
                Candidate candidate = evaluateDevice(fn, entry.device, entry.props);
                if (candidate.missing.empty()) {
                    best = candidate;
                    haveBest = true;
                    pass = true;
                    break;  // any fully passing candidate is enough
                }
                if (!haveBest || candidate.missing.size() < best.missing.size()) {
                    best = candidate;
                    haveBest = true;
                }
            }
            if (!haveBest) {
                line = early({"unknown"}, "no-devices");
            } else {
                line = makeLine(pass, best.loadStore, best.apiVersion, best.device,
                                best.missing, pass ? "ok" : "missing-required", start);
            }
        }
    }

    // Only the probe instance goes away; the driver handle stays open
    // for the game library that loads next.
    if (fn.destroyInstance) fn.destroyInstance(instance, nullptr);
    return line;
}

}  // namespace

// Borrowed vkGetInstanceProcAddr for the exact driver the probe opened
// (trailing slashes on the directory ignored), else nullptr. The
// handle behind it is owned by this library and never closed.
extern "C" __attribute__((visibility("default")))
void* sottr_vk_preflight_gipa(const char* dir, const char* lib) {
    if (!dir || !*dir || !lib || !*lib) return nullptr;
    std::lock_guard<std::mutex> lock(g_mutex);
    const std::string normalized = normalizeDir(dir);
    for (const auto& d : g_drivers)
        if (d.dir == normalized && d.lib == lib) return d.gipa;
    return nullptr;
}

// Returns "1\t<line>" to use modern DXVK 3.2.1, "0\t<line>" to fall
// back to DXVK-Native 1.9.2b. Never throws a failure at Java: every
// error path is a fallback line.
extern "C" __attribute__((visibility("default")))
jstring Java_com_sottr_android_SottrActivity_nativeDxvkPreflight(
        JNIEnv* env, jobject /*thiz*/, jstring tempDir, jstring mesaCacheDir,
        jstring driverDir, jstring driverLib) {
    const Clock::time_point start = Clock::now();
    bool pass = false;
    std::string line;
    {
        std::lock_guard<std::mutex> lock(g_mutex);
        line = runPreflight(jstringToString(env, tempDir), jstringToString(env, mesaCacheDir),
                            jstringToString(env, driverDir), jstringToString(env, driverLib),
                            pass, start);
    }
    __android_log_print(ANDROID_LOG_INFO, "SOTTRRecomp", "%s", line.c_str());
    std::string result = (pass ? "1\t" : "0\t") + line;
    return env->NewStringUTF(result.c_str());
}
